package com.xiaozhi.speaker.service;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Process;
import android.os.SystemClock;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.util.Logs;

import org.json.JSONObject;

/**
 * 麦克风采集线程：16 kHz / 单声道 / 16 bit，一帧 320 采样（20 ms）直接喂 Rust 核心。
 *
 * <p>实时性要求：线程里绝不做 IO、绝不打日志刷屏——一帧只有 20 ms 预算。
 * 增益等配置在 {@link #start()} 时从 {@link Prefs} 取一次，之后靠 setter 更新。
 */
public final class AudioInput {

    private static final String TAG = "XZAudio";

    /** 采样率（Rust 侧固定 16k）。 */
    private static final int SR = 16000;
    /** 一帧采样数 = 20 ms。 */
    private static final int FRAME = 320;
    /** 重连退避上限（次数）。 */
    private static final int MAX_RETRY = 5;
    /** 本地媒体（音乐/TTS/小智下行）停播后的通话链路保持时间，避免起播/收尾抖动反复重开。 */
    private static final long MEDIA_HOLD_MS = 900L;
    private static final long MEDIA_POLL_MS = 150L;

    /** 采集彻底失败（重试耗尽）时回调，服务据此广播 error 事件。 */
    public interface Callback {
        /** 采集链路不可用。 */
        void onError(String msg);
    }

    private final Context app;
    private final Callback cb;
    private final CoreBridge bridge = CoreBridge.get();
    private final AudioManager audioManager;
    private final short[] frame = new short[FRAME];

    private volatile boolean want;          // 目标状态
    private volatile boolean active;        // 当前是否真的在读
    private volatile AudioRecord rec;       // 当前实例（供 stop 打断阻塞读）
    private volatile float gain = 1f;
    private volatile boolean autoGainOn = true;
    private final AutoGain autoGain = new AutoGain();
    private volatile boolean aecWanted = true;
    private volatile boolean voiceSession;
    private volatile boolean reopenRequested;
    /** 本地正在播放媒体：同样走通话采集链路，让 HAL AEC 拿到外放参考信号。 */
    private volatile boolean mediaActive;
    private volatile boolean speaking;
    private volatile boolean aecPathAvailable;
    private long mediaHoldUntilMs;
    private long lastMediaPollMs;
    private volatile String pathSummary = "麦克风未启动";
    private int previousAudioMode = AudioManager.MODE_INVALID;
    private volatile boolean audioModeOwned;
    private final Object audioModeLock = new Object();
    private volatile float levelDb = -120f; // 最近一帧 dBFS，UI 自检用
    private volatile XiaozhiAudio xz;      // 小智上行（uplink 关闭时它自己立刻返回）
    /** 端侧唤醒词引擎（sherpa KWS）：开着才喂帧，模型没就绪时内部直接返回。 */
    private volatile boolean kwsOn = true;
    /** 唤醒应答音播放期间静默投递（麦克风帧照常读，不送核心/KWS/云端上行）。 */
    private volatile long muteUntilMs;
    /** 调试用：暂停投递（不暂停读取，节拍不变）。 */
    private volatile boolean paused;
    private Thread thread;

    public AudioInput(Context c, Callback cb) {
        this.app = c.getApplicationContext();
        this.cb = cb;
        this.audioManager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
    }

    /** 启动采集线程（幂等）。 */
    public synchronized void start() {
        if (want) {
            return;
        }
        want = true;
        gain = clampGain(Prefs.getFloat(app, "audio.inputGain", 2.2f));
        autoGainOn = Prefs.getBool(app, "audio.autoGain", true);
        autoGain.reset();
        aecWanted = Prefs.getBool(app, "audio.aec", true);
        kwsOn = Prefs.getBool(app, "wake.enabled", true);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "xz-audio");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    /** 停止采集并释放 AudioRecord。 */
    public synchronized void stop() {
        want = false;
        AudioRecord r = rec;
        if (r != null) {
            try {
                // 先 stop() 打断阻塞中的 read()，否则要等满一帧才退出
                r.stop();
            } catch (Throwable ignored) {
                // 已释放/未初始化时 stop 会抛 IllegalStateException，忽略
            }
        }
        Thread t = thread;
        thread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        active = false;
        aecPathAvailable = false;
        pathSummary = "麦克风未启动";
    }

    /** 采集线程是否在运行。 */
    public boolean isRunning() {
        return active;
    }

    /** 最近一帧的输入电平（dBFS，-120..0），不阻塞。 */
    public float levelDb() {
        return levelDb;
    }

    /** 设置输入增益（0.5~4.0），下一帧生效。 */
    public void setGain(float g) {
        gain = clampGain(g);
    }

    /** 是否启用远场自适应自动增益（AGC）。 */
    public void setAutoGain(boolean on) {
        if (autoGainOn != on) {
            autoGainOn = on;
            if (!on) {
                autoGain.reset();
            }
        }
    }

    /** TTS 播报期间冻结 AGC 步进，防止外放回声破坏回声门比例。 */
    public void setSpeaking(boolean speaking) {
        this.speaking = speaking;
        autoGain.setFrozen(speaking || mediaActive);
    }

    /** 设置是否启用硬件回声消除（正在通话链路时立即重开切换）。 */
    public void setAec(boolean on) {
        if (this.aecWanted == on) {
            return;
        }
        boolean before = desiredVoiceComm();
        this.aecWanted = on;
        if (want && before != desiredVoiceComm()) {
            reopenRequested = true;
        }
    }

    /** 对话会话态（listening/thinking/speaking/followup）：开启通话降噪链路以启用 HAL AEC/NS。 */
    public void setVoiceSession(boolean active) {
        if (this.voiceSession == active) {
            return;
        }
        boolean before = desiredVoiceComm();
        this.voiceSession = active;
        if (want && before != desiredVoiceComm()) {
            reopenRequested = true;
        }
    }

    /**
     * 等待采集线程完成退出 {@code MODE_IN_COMMUNICATION}（仅在唤醒词打断等通话态切待机时生效）。
     * 待机唤醒时 {@code audioModeOwned} 本身就是 false，0ms 立即返回；
     * 避免 {@link WakeAck} 刚起播时被后台异步 {@code setMode(MODE_NORMAL)} 重置音频路由掐断。
     */
    public void waitVoiceAudioModeReleased(long timeoutMs) {
        if (!audioModeOwned || timeoutMs <= 0) {
            return;
        }
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (audioModeLock) {
            while (audioModeOwned) {
                long remain = deadline - SystemClock.elapsedRealtime();
                if (remain <= 0) {
                    break;
                }
                try {
                    audioModeLock.wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /** 当前采集链路/回声消除状态（设置页、日志诊断用）。 */
    public String pathSummary() {
        return pathSummary;
    }

    /** 运行中是否已启用 AEC（HAL 通话链路或 AcousticEchoCanceler 效果）。 */
    public boolean hasAecPath() {
        return aecPathAvailable;
    }

    private boolean desiredVoiceComm() {
        // 仅在对话会话（voiceSession）切入 VOICE_COMMUNICATION / MODE_IN_COMMUNICATION。
        // 背景音乐（STREAM_MUSIC / USAGE_MEDIA）强切通话模式在多数 ROM 上拿不到音乐参考信号，
        // 反而触发半双工回声抑制把人声压闷，导致放歌时更难唤醒；待机放歌改走干净的 VOICE_RECOGNITION
        // 并归零残留增益防削波。
        return aecWanted && voiceSession;
    }

    /**
     * 唤醒应答音期间的投递静默窗口：把这期间采集到的帧丢掉，不送 Rust 核心、KWS 与云端上行，
     * 避免「我在」被自己的 VAD/ASR 当成用户开口。窗口结束后照常聆听。
     */
    public void muteFor(long ms) {
        if (ms <= 0) {
            return;
        }
        long until = android.os.SystemClock.elapsedRealtime() + ms;
        if (until > muteUntilMs) {
            muteUntilMs = until;
        }
    }

    /**
     * 精确覆写静默截止时间：「我在」真正播完时把兜底静默窗口收紧到尾音余量（如 60ms），
     * 避免提前开麦录进自己，也避免硬等超时吞掉用户首字。
     */
    public void overrideMuteFor(long ms) {
        muteUntilMs = android.os.SystemClock.elapsedRealtime() + Math.max(0L, ms);
    }

    /** 挂上小智上行通路：同一帧 PCM 在 uplink 打开时也会被编码成 Opus 推给核心。 */
    public void setXiaozhi(XiaozhiAudio z) {
        xz = z;
    }

    /** 是否喂端侧唤醒词引擎（「语音唤醒」开关）。 */
    public void setKws(boolean on) {
        kwsOn = on;
    }

    /**
     * 调试用：暂停「把麦克风帧喂给核心 / KWS」（采集线程照常读，只是不投递）。
     * 用于无麦克风环境下用一段 WAV 替换麦克风做端到端验证。
     */
    public void setPaused(boolean p) {
        paused = p;
    }

    /**
     * 每 150ms 查一次媒体播放状态；停播后保持 900ms，避免 TTS/音轨收尾抖动导致反复重开。
     * 只要本机在放音乐/小智 TTS，就把采集切到 VOICE_COMMUNICATION + IN_COMMUNICATION，
     * 这样 HAL AEC 才能拿到播放参考信号，待机喊唤醒词/打断时才不会被外放淹没。
     */
    private void pollMediaPlayback() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastMediaPollMs < MEDIA_POLL_MS) {
            return;
        }
        lastMediaPollMs = now;
        boolean playing = false;
        try {
            playing = audioManager != null && audioManager.isMusicActive();
        } catch (Throwable ignored) {
            // 某些精简 ROM 的 AudioManager 会抛异常，退回只看对话状态
        }
        if (playing) {
            mediaHoldUntilMs = now + MEDIA_HOLD_MS;
        }
        boolean active = playing || now < mediaHoldUntilMs;
        if (active == mediaActive) {
            return;
        }
        boolean before = desiredVoiceComm();
        mediaActive = active;
        if (active && !voiceSession) {
            // 进入背景音乐播放时清掉此前说话残留的高增益，避免音乐漏音被放大削波淹没唤醒词
            autoGain.resetGain();
        }
        autoGain.setFrozen(speaking || active);
        if (want && before != desiredVoiceComm()) {
            reopenRequested = true;
        }
    }

    // ---- 线程主体 ----

    private void loop() {
        try {
            // 音频线程优先级（-16），保证 20 ms 节拍不被普通线程抢占
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
            // 极少数 ROM 限制 setpriority，失败只影响调度及时性
        }
        int fails = 0;
        try {
            while (want) {
                reopenRequested = false;
                pollMediaPlayback();
                boolean useVoiceComm = desiredVoiceComm();
                if (useVoiceComm) {
                    enterVoiceAudioMode();
                } else {
                    restoreAudioMode();
                }

                AudioRecord r = null;
                AcousticEchoCanceler aec = null;
                boolean cleanExit = false;
                boolean switchExit = false;
                int[] openedSource = new int[]{-1};
                try {
                    r = openRecord(useVoiceComm, openedSource);
                    if (r == null) {
                        throw new IllegalStateException("openRecord returned null");
                    }
                    rec = r;
                    // 待机只做唤醒，不挂 AEC 效果（部分 ROM 的软件 AEC 会削弱远场语音）；
                    // 仅对话会话（voiceSession）需要压 TTS 回声时才挂。
                    aec = attachAec(r, openedSource[0], voiceSession);
                    boolean halAec = useVoiceComm
                            && openedSource[0] == MediaRecorder.AudioSource.VOICE_COMMUNICATION;
                    boolean effectAec = aecEnabled(aec);
                    aecPathAvailable = halAec || effectAec;
                    pathSummary = describePath(openedSource[0], halAec, effectAec);
                    Logs.i(TAG, "AudioRecord opened " + pathSummary
                            + " voiceComm=" + useVoiceComm + " aecEffect=" + effectAec);
                    // 重开采集后重置 KWS 流，避免不同音源/增益曲线的帧硬拼接
                    LocalKws.get().resetStream();
                    // startRecording 在状态不符时抛 IllegalStateException（getRecordingState 是 API 24+，不用）
                    r.startRecording();
                    active = true;
                    reportAudioPath(aecPathAvailable, openedSource[0]);
                    int streak = 0;
                    // 攒满 320 采样再喂：Rust 的 VAD/KWS 严格按 20 ms 帧切分，半帧会打乱节拍
                    int filled = 0;
                    while (want && !reopenRequested) {
                        pollMediaPlayback();
                        int n;
                        try {
                            n = r.read(frame, filled, FRAME - filled);
                        } catch (Throwable t) {
                            // 设备被抢占/拔耳机等导致 read 抛异常 → 走重连
                            throw new IllegalStateException("read threw", t);
                        }
                        if (n < 0) {
                            // 返回负数 = 采集链路断开（USB 麦拔出、HAL 重启），必须重连
                            throw new IllegalStateException("read=" + n);
                        }
                        if (n == 0) {
                            continue;
                        }
                        filled += n;
                        if (filled < FRAME) {
                            continue;
                        }
                        filled = 0;
                        if (paused) {
                            continue;
                        }
                        if (muteUntilMs > 0
                                && android.os.SystemClock.elapsedRealtime() < muteUntilMs) {
                            // 唤醒应答音期间：帧照常读（保持节拍），不投递也不喂 AGC，
                            // 避免外放「我在」的高电平回声把 AGC 增益压回 0 dB 导致用户首字过轻被吞。
                            continue;
                        }
                        applyGain(FRAME);
                        if (autoGainOn) {
                            autoGain.process(frame, FRAME);
                        }
                        // 先喂唤醒引擎，避免 Rust/VAD/Opus 处理占用采集线程时把关键词帧挤掉。
                        // 唤醒引擎全状态常开：聆听中命中虽不重复唤醒，但流不断档，
                        // 播报/思考时才能立即识别「唤醒词打断」。
                        if (kwsOn) {
                            LocalKws.get().feedAndDispatch(frame, FRAME);
                        }
                        bridge.pushPcm(frame, FRAME);
                        // 小智云端 ASR：同一帧（已应用增益）也走 Opus 上行；未开 uplink 时内部直接返回
                        XiaozhiAudio z = xz;
                        if (z != null) {
                            z.feedMic(frame, FRAME);
                        }
                        updateLevel(FRAME);
                        // 连续读满 ~1 秒视为链路稳定，清零重试计数
                        if (++streak >= 50) {
                            fails = 0;
                        }
                    }
                    if (want && reopenRequested) {
                        switchExit = true;
                    } else {
                        cleanExit = true;
                    }
                } catch (Throwable t) {
                    Logs.w(TAG, "capture retry #" + (fails + 1), t);
                } finally {
                    active = false;
                    rec = null;
                    if (aec != null) {
                        try {
                            aec.setEnabled(false);
                        } catch (Throwable ignored) {
                            // audiofx 在某些设备上已失效，release 前禁用失败不影响释放
                        }
                        try {
                            aec.release();
                        } catch (Throwable ignored) {
                            // 重复 release 或 effect 已被系统回收
                        }
                    }
                    if (r != null) {
                        try {
                            r.stop();
                        } catch (Throwable ignored) {
                            // 未进入 RECORDING 状态时 stop 会抛异常
                        }
                        try {
                            r.release();
                        } catch (Throwable ignored) {
                            // 已释放
                        }
                    }
                }
                if (!want) {
                    break;
                }
                if (switchExit) {
                    fails = 0;
                    continue;
                }
                if (cleanExit) {
                    break;
                }
                fails++;
                if (fails > MAX_RETRY) {
                    if (cb != null) {
                        cb.onError("麦克风采集连续失败，请检查录音权限或麦克风是否被占用");
                    }
                    break;
                }
                // 退避：1s / 2s / 5s / 5s / 5s
                long delayMs = fails == 1 ? 1000L : (fails == 2 ? 2000L : 5000L);
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            restoreAudioMode();
            active = false;
            aecPathAvailable = false;
            pathSummary = "麦克风未启动";
        }
    }

    /** 打开 AudioRecord：播放/对话会话优先 VOICE_COMMUNICATION（HAL AEC/NS），待机优先 VOICE_RECOGNITION 提升远场拾音。 */
    private AudioRecord openRecord(boolean useVoiceComm, int[] outSource) {
        int minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        // 至少容纳两帧，避免 HAL 供给抖动导致 read 结果不足
        int bufBytes = Math.max(minBuf > 0 ? minBuf : FRAME * 2, FRAME * 2 * 2);
        // 待机优先 VOICE_RECOGNITION：多数机型会加语音前置增益/降噪，远场小音量比裸 MIC 更容易
        // 触发 KWS（纯 MIC 在部分手机上行电平很低，表现为必须贴近大声喊）。不支持时再逐级回退。
        int[] candidates = useVoiceComm
                ? new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT, MediaRecorder.AudioSource.VOICE_RECOGNITION}
                : new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT};
        for (int src : candidates) {
            AudioRecord r = tryOpen(src, bufBytes);
            if (r != null) {
                if (outSource != null && outSource.length > 0) {
                    outSource[0] = src;
                }
                return r;
            }
        }
        return null;
    }

    private static String sourceName(int src) {
        if (src == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            return "VOICE_COMMUNICATION";
        }
        if (src == MediaRecorder.AudioSource.VOICE_RECOGNITION) {
            return "VOICE_RECOGNITION";
        }
        if (src == MediaRecorder.AudioSource.MIC) {
            return "MIC";
        }
        return String.valueOf(src);
    }

    private void enterVoiceAudioMode() {
        if (audioModeOwned) {
            return;
        }
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        try {
            int cur = am.getMode();
            if (cur == AudioManager.MODE_IN_COMMUNICATION || cur == AudioManager.MODE_IN_CALL) {
                return;
            }
            previousAudioMode = cur;
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audioModeOwned = true;
            @SuppressWarnings("deprecation")
            boolean hasExternal = am.isWiredHeadsetOn() || am.isBluetoothA2dpOn() || am.isBluetoothScoOn();
            if (!hasExternal) {
                am.setSpeakerphoneOn(true);
            }
            Logs.i(TAG, "音频模式 -> IN_COMMUNICATION（原 " + cur + "）");
        } catch (Throwable t) {
            audioModeOwned = false;
            previousAudioMode = AudioManager.MODE_INVALID;
            Logs.w(TAG, "切通话音频模式失败", t);
        }
    }

    private void restoreAudioMode() {
        if (!audioModeOwned) {
            return;
        }
        int target = previousAudioMode;
        previousAudioMode = AudioManager.MODE_INVALID;
        if (target == AudioManager.MODE_INVALID) {
            target = AudioManager.MODE_NORMAL;
        }
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            try {
                am.setSpeakerphoneOn(false);
            } catch (Throwable ignored) {
            }
            try {
                am.setMode(target);
                Logs.i(TAG, "音频模式还原 -> " + target);
            } catch (Throwable t) {
                Logs.w(TAG, "还原音频模式失败", t);
            }
        }
        synchronized (audioModeLock) {
            audioModeOwned = false;
            audioModeLock.notifyAll();
        }
    }

    private AudioRecord tryOpen(int source, int bufBytes) {
        AudioRecord r = null;
        try {
            r = new AudioRecord(source, SR, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufBytes);
            if (r.getState() == AudioRecord.STATE_INITIALIZED) {
                return r;
            }
        } catch (Throwable t) {
            // 无录音权限 / 设备被占用 / 该 source 不被 HAL 支持
            Logs.w(TAG, "open source " + source + " failed", t);
        }
        if (r != null) {
            try {
                r.release();
            } catch (Throwable ignored) {
                // 已释放
            }
        }
        return null;
    }

    private static boolean aecEnabled(AcousticEchoCanceler aec) {
        if (aec == null) {
            return false;
        }
        try {
            return aec.getEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String describePath(int source, boolean halAec, boolean effectAec) {
        String aec;
        if (halAec) {
            aec = "系统通话链路 AEC/NS（HAL，由 VOICE_COMMUNICATION 启用）";
        } else if (effectAec) {
            aec = "AcousticEchoCanceler 效果已启用";
        } else {
            aec = "待机只做唤醒；播放/对话时自动切到 AEC 链路";
        }
        return "source=" + sourceName(source) + " · " + aec;
    }

    private void reportAudioPath(boolean aec, int source) {
        try {
            JSONObject j = new JSONObject();
            j.put("cmd", "audio_path");
            j.put("aec", aec);
            j.put("source", sourceName(source));
            CoreBridge.request(j.toString());
        } catch (Throwable t) {
            Logs.w(TAG, "audio_path report failed", t);
        }
    }

    /** 设置页探测：AcousticEchoCanceler 效果接口是否暴露（HAL 通话 AEC 不通过该接口报告）。 */
    public static boolean effectAecApiAvailable() {
        try {
            return AcousticEchoCanceler.isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 播放/对话期间、非 VOICE_COMMUNICATION 回退链路且效果接口可用时挂 AcousticEchoCanceler。 */
    private AcousticEchoCanceler attachAec(AudioRecord r, int openedSource, boolean needAec) {
        if (!aecWanted || !needAec
                || openedSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            return null;
        }
        try {
            if (!AcousticEchoCanceler.isAvailable()) {
                return null;
            }
            AcousticEchoCanceler a = AcousticEchoCanceler.create(r.getAudioSessionId());
            if (a == null) {
                return null;
            }
            a.setEnabled(true);
            if (!aecEnabled(a)) {
                // 某些设备 create 成功但 enable 被 HAL 拒绝，不能当作已启用
                try {
                    a.release();
                } catch (Throwable ignored) {
                }
                return null;
            }
            return a;
        } catch (Throwable t) {
            // 部分 ROM 的 audiofx 实现不支持录音会话 AEC，create/setEnabled 会抛异常
            Logs.w(TAG, "AEC attach failed", t);
            return null;
        }
    }

    /** 原地应用增益，short 乘法 + 饱和裁剪（不引入浮点分配）。 */
    private void applyGain(int n) {
        // 自动增益（AutoGain）启用时统一交由 AGC 把人声收敛至 -22 dBFS，避免叠加固定 ×2.2 预放大导致
        // 底噪抬升与削波；仅旧配置显式关闭 autoGain 时才使用手动 inputGain。
        if (autoGainOn) {
            return;
        }
        // 放音乐等待唤醒期间限制手动增益 <= 1.0，防止外放音乐被放大顶到限幅膝部
        float g = (mediaActive && !voiceSession) ? Math.min(gain, 1.0f) : gain;
        if (g <= 1.0001f && g >= 0.9999f) {
            return;
        }
        for (int i = 0; i < n; i++) {
            float v = frame[i] * g;
            // C1 连续软限幅膝部（>28000），避免高增益下强突发音硬削波
            if (v > 28000f) {
                float excess = v - 28000f;
                v = 28000f + 4767f * (excess / (excess + 4767f));
            } else if (v < -28000f) {
                float excess = -28000f - v;
                v = -(28000f + 4767f * (excess / (excess + 4767f)));
            }
            int iv = Math.round(v);
            if (iv > 32767) {
                iv = 32767;
            } else if (iv < -32768) {
                iv = -32768;
            }
            frame[i] = (short) iv;
        }
    }

    /** 计算本帧 RMS → dBFS（满刻度 0 dB，静音 -120 dB）。 */
    private void updateLevel(int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            int v = frame[i];
            sum += (long) v * v;
        }
        double rms = Math.sqrt(sum / (double) n) / 32768.0;
        float db = rms <= 1e-6 ? -120f : (float) (20.0 * Math.log10(rms));
        if (db < -120f) {
            db = -120f;
        }
        if (db > 0f) {
            db = 0f;
        }
        levelDb = db;
    }

    private static float clampGain(float g) {
        if (Float.isNaN(g)) {
            return 2.2f;
        }
        if (g < 0.5f) {
            return 0.5f;
        }
        return g > 4.0f ? 4.0f : g;
    }
}
