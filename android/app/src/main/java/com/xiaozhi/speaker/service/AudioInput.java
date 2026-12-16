package com.xiaozhi.speaker.service;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Process;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.util.Logs;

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

    /** 采集彻底失败（重试耗尽）时回调，服务据此广播 error 事件。 */
    public interface Callback {
        /** 采集链路不可用。 */
        void onError(String msg);
    }

    private final Context app;
    private final Callback cb;
    private final CoreBridge bridge = CoreBridge.get();
    private final short[] frame = new short[FRAME];

    private volatile boolean want;          // 目标状态
    private volatile boolean active;        // 当前是否真的在读
    private volatile AudioRecord rec;       // 当前实例（供 stop 打断阻塞读）
    private volatile float gain = 1f;
    private volatile boolean autoGainOn = true;
    private final AutoGain autoGain = new AutoGain();
    private volatile boolean aecWanted = true;
    private volatile boolean voiceSession;
    private volatile boolean kwsMuted;
    private volatile boolean reopenRequested;
    private int previousAudioMode = AudioManager.MODE_INVALID;
    private boolean audioModeOwned;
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
        autoGain.setFrozen(speaking);
    }

    /** 设置是否启用硬件回声消除（正在通话链路时立即重开切换）。 */
    public void setAec(boolean on) {
        if (this.aecWanted == on) {
            return;
        }
        this.aecWanted = on;
        if (want) {
            reopenRequested = true;
        }
    }

    /** 对话会话态（listening/thinking/speaking/followup）：开启通话降噪链路以启用 HAL AEC/NS。 */
    public void setVoiceSession(boolean active) {
        if (this.voiceSession == active) {
            return;
        }
        this.voiceSession = active;
        if (aecWanted && want) {
            reopenRequested = true;
        }
    }

    /** 聆听上行期间静音本地 KWS，避免不必要的识别。 */
    public void setKwsMuted(boolean muted) {
        this.kwsMuted = muted;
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
                boolean useVoiceComm = aecWanted && voiceSession;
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
                    aec = attachAec(r, openedSource[0]);
                    Logs.i(TAG, "AudioRecord opened source=" + sourceName(openedSource[0])
                            + " voiceComm=" + useVoiceComm + " aecEffect=" + (aec != null));
                    // startRecording 在状态不符时抛 IllegalStateException（getRecordingState 是 API 24+，不用）
                    r.startRecording();
                    active = true;
                    int streak = 0;
                    // 攒满 320 采样再喂：Rust 的 VAD/KWS 严格按 20 ms 帧切分，半帧会打乱节拍
                    int filled = 0;
                    while (want && !reopenRequested) {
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
                        applyGain(FRAME);
                        if (autoGainOn) {
                            autoGain.process(frame, FRAME);
                        }
                        if (paused) {
                            continue;
                        }
                        if (muteUntilMs > 0
                                && android.os.SystemClock.elapsedRealtime() < muteUntilMs) {
                            // 唤醒应答音期间：帧照常读（保持节拍），但不投递
                            continue;
                        }
                        bridge.pushPcm(frame, FRAME);
                        // 小智云端 ASR：同一帧（已应用增益）也走 Opus 上行；未开 uplink 时内部直接返回
                        XiaozhiAudio z = xz;
                        if (z != null) {
                            z.feedMic(frame, FRAME);
                        }
                        // 端侧唤醒词：同一帧喂 sherpa KWS；命中后由核心决定唤醒还是唤醒词打断
                        if (kwsOn && !kwsMuted) {
                            LocalKws.get().feedAndDispatch(frame, FRAME);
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
        }
    }

    /** 打开 AudioRecord：通话会话时优先 VOICE_COMMUNICATION（HAL AEC/NS/AGC），待机优先 MIC 避免 VOICE_RECOGNITION 过度衰减远场拾音。 */
    private AudioRecord openRecord(boolean useVoiceComm, int[] outSource) {
        int minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        // 至少容纳两帧，避免 HAL 供给抖动导致 read 结果不足
        int bufBytes = Math.max(minBuf > 0 ? minBuf : FRAME * 2, FRAME * 2 * 2);
        int[] candidates = useVoiceComm
                ? new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT, MediaRecorder.AudioSource.VOICE_RECOGNITION}
                : new int[]{MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT, MediaRecorder.AudioSource.VOICE_RECOGNITION};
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
        audioModeOwned = false;
        int target = previousAudioMode;
        previousAudioMode = AudioManager.MODE_INVALID;
        if (target == AudioManager.MODE_INVALID) {
            target = AudioManager.MODE_NORMAL;
        }
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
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

    /** 非 VOICE_COMMUNICATION 回退链路且硬件支持时挂 AcousticEchoCanceler 兜底。 */
    private AcousticEchoCanceler attachAec(AudioRecord r, int openedSource) {
        if (!aecWanted || openedSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            return null;
        }
        try {
            if (!AcousticEchoCanceler.isAvailable()) {
                return null;
            }
            AcousticEchoCanceler a = AcousticEchoCanceler.create(r.getAudioSessionId());
            if (a != null) {
                a.setEnabled(true);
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
        float g = gain;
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
