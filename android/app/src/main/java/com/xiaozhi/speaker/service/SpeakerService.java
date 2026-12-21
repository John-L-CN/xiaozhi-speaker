package com.xiaozhi.speaker.service;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.util.BootTrace;
import com.xiaozhi.speaker.util.Logs;
import com.xiaozhi.speaker.util.Perms;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 常驻聆听前台服务：把「麦克风采集 → Rust 核心 → 事件广播 / 播报」串成一条链路。
 *
 * <p>生命周期：onCreate 只做轻量登记与监听注册；耗时的核心初始化放在
 * {@code xz-core-init} 线程，onStartCommand 里只抢时间调 startForeground。
 */
public class SpeakerService extends Service {

    private static final String TAG = "XZSpeaker";

    /** 任意事件广播：extras "type"（事件类型）、"json"（完整 JSON）。 */
    public static final String ACTION_EVENT = "com.xiaozhi.speaker.EVENT";
    /** 状态事件广播：extras "state"（sleep/waked/listening/thinking/speaking/followup）。 */
    public static final String ACTION_STATE = "com.xiaozhi.speaker.STATE";
    /** 常驻服务存活状态变化（创建/销毁）广播，UI 据此刷新麦克风开关。 */
    public static final String ACTION_RUNNING = "com.xiaozhi.speaker.RUNNING";
    /** 麦克风静音状态变化广播，UI 据此刷新麦克风按钮。 */
    public static final String ACTION_MIC = "com.xiaozhi.speaker.MIC";
    /** 自检结果广播：extras "json"。 */
    public static final String ACTION_DIAG = "com.xiaozhi.speaker.DIAG";
    /** 内部命令投递：extra "cmd"。 */
    public static final String ACTION_CMD = "com.xiaozhi.speaker.CMD";
    /** 内部：开始/恢复。 */
    public static final String ACTION_START = "com.xiaozhi.speaker.START";
    /** 内部：停止服务（通知「停止」按钮）。 */
    public static final String ACTION_STOP = "com.xiaozhi.speaker.STOP";

    private static final String EXTRA_TYPE = "type";
    private static final String EXTRA_JSON = "json";
    private static final String EXTRA_STATE = "state";
    private static final String EXTRA_CMD = "cmd";

    private static volatile SpeakerService INSTANCE;
    private static volatile boolean RUNNING;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String> pendingCmds = new ArrayList<>();

    private AudioInput audio;
    private TtsPlayer tts;
    /** 小智 AI 云端音频通路（Opus 下行解码播放 + 麦克风上行编码）。 */
    private XiaozhiAudio xz;
    private PowerManager.WakeLock wake;
    private ExecutorService cmdExec;
    /** 端侧识别专用单线程：一次只跑一句话，别和命令线程抢（识别可能占几秒 CPU）。 */
    private ExecutorService asrExec;

    /** 反射缓存：CoreBridge.nativeTakeUtterance(short[]) 由 Rust 侧并行实现。 */
    private static volatile Method takeUtteranceMethod;

    private volatile boolean coreReady;
    private volatile boolean coreInitStarted;
    private volatile boolean speaking;
    /** 音乐是因本次语音唤醒临时暂停的；若本轮未触发显式切歌/暂停指令，回到 sleep 后自动续播。 */
    private volatile boolean musicPausedByVoice;
    /** 麦克风静音：采集线程/唤醒/上行全部停掉，但常驻服务与音乐继续运行。 */
    private volatile boolean micMuted;
    private volatile String curState = "sleep";
    private volatile boolean lastBookReady;
    /** 上次已知的「允许 AI 拍照」开关；变化时刷新前台服务类型（相机/麦克风）。 */
    private volatile boolean lastAllowPhoto;
    private JSONObject pendingMusicPlay;
    /** 本轮暂存的音乐播放等待期间，云端 TTS 是否已实际开播（用于决定是否由本地兜底播报歌名）。 */
    private boolean pendingMusicCloudSpoke;
    private Runnable pendingMusicFallback;
    /** 等本轮 TTS 播完再执行的本地音乐动作（切歌 / 继续播放 / 随机播放后恢复）。 */
    private final List<Runnable> pendingAfterSpeak = new ArrayList<>();
    private Runnable afterSpeakCheck;

    private final CoreBridge.Listener coreListener = new CoreBridge.Listener() {
        @Override
        public void onEvent(String type, JSONObject json) {
            handleEvent(type, json);
        }
    };

    private final Prefs.Listener prefsListener = new Prefs.Listener() {
        @Override
        public void onConfigChanged(JSONObject cfg) {
            if (cfg == null) {
                return;
            }
            CoreBridge.get().setConfig(cfg.toString());
            boolean allowPhoto = false;
            JSONObject xzCfg = cfg.optJSONObject("xiaozhi");
            if (xzCfg != null) {
                allowPhoto = xzCfg.optBoolean("allowPhoto", false);
            }
            if (allowPhoto != lastAllowPhoto) {
                lastAllowPhoto = allowPhoto;
                // 权限授权回调里 Prefs 写入会走到这里；主线程重抬一次前台，把 camera 类型加上/去掉
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (RUNNING) {
                            enterForeground();
                        }
                    }
                });
                // 拍照工具与视觉扩展只在 MCP 握手/拉工具时声明；开关变化后必须重连，
                // 网关才会重新 discover 并拿到带拍照工具的新清单，否则满血会话里模型仍看不到能力。
                if (coreReady && Prefs.getBool(SpeakerService.this, "xiaozhi.enabled", true)) {
                    enqueueCmd("{\"cmd\":\"xz_disconnect\"}");
                    main.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (coreReady && Prefs.getBool(SpeakerService.this, "xiaozhi.enabled", true)) {
                                enqueueCmd("{\"cmd\":\"xz_connect\"}");
                            }
                        }
                    }, 400L);
                }
            }
            AudioInput a = audio;
            if (a != null) {
                a.setGain(Prefs.getFloat(SpeakerService.this, "audio.inputGain", 2.2f));
                a.setAutoGain(Prefs.getBool(SpeakerService.this, "audio.autoGain", true));
                a.setAec(Prefs.getBool(SpeakerService.this, "audio.aec", true));
                boolean wakeOn = Prefs.getBool(SpeakerService.this, "wake.enabled", true);
                a.setKws(wakeOn);
                String words = LocalKws.wordsInput(SpeakerService.this);
                String level = WakeWords.normalizeLevel(
                        Prefs.getString(SpeakerService.this, "wake.level", ""));
                float sens = Prefs.getFloat(SpeakerService.this, "wake.sensitivity", 0.62f);
                float kwsThr = Prefs.getFloat(SpeakerService.this, "wake.kwsThreshold",
                        WakeWords.DEFAULT_KWS_THRESHOLD);
                float kwsBoost = Prefs.getFloat(SpeakerService.this, "wake.kwsScore",
                        WakeWords.DEFAULT_KWS_BOOST);
                // 比较「实际生效值」而不是原始字段：档位模式下改门限/加权不再触发重载。
                float wantThr = WakeWords.effectiveKwsThreshold(level, sens, kwsThr);
                float wantBoost = WakeWords.effectiveKwsBoost(level, kwsBoost);
                boolean thrChanged = Math.abs(wantThr - LocalKws.get().inputThreshold()) > 1e-4f;
                boolean boostChanged = Math.abs(wantBoost - LocalKws.get().inputBoost()) > 1e-4f;
                boolean levelChanged = !level.equals(LocalKws.get().inputLevel());
                if (!words.equals(LocalKws.get().inputWords())
                        || levelChanged || thrChanged || boostChanged) {
                    // 唤醒词/灵敏度档位/门限/加权改过：重载关键词（模型不重下），不用重启服务
                    LocalKws.get().reload(SpeakerService.this);
                }
            }
            if ("local".equals(Prefs.getString(SpeakerService.this, "xiaozhi.asrMode", "cloud"))
                    && AsrModelManager.get(SpeakerService.this).isInstalled()
                    && !LocalAsr.get().isReady()) {
                LocalAsr.get().init(SpeakerService.this);
            }
            boolean bookReady = isBookReady(cfg);
            if (bookReady != lastBookReady) {
                lastBookReady = bookReady;
                if (coreReady && Prefs.getBool(SpeakerService.this, "xiaozhi.enabled", true)) {
                    enqueueCmd("{\"cmd\":\"xz_disconnect\"}");
                    main.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (coreReady && Prefs.getBool(SpeakerService.this, "xiaozhi.enabled", true)) {
                                enqueueCmd("{\"cmd\":\"xz_connect\"}");
                            }
                        }
                    }, 400L);
                }
            }
        }
    };

    // ---- 静态入口 ----

    /** 启动常驻聆听（已启动则忽略；内部会 startForeground）。 */
    public static void start(Context c) {
        startInternal(c, true);
    }

    /**
     * @param persist 是否把「用户希望常驻」写进 Prefs（一次性 command 投递不应打开开机自启）
     */
    private static void startInternal(Context c, boolean persist) {
        if (c == null) {
            return;
        }
        Context app = c.getApplicationContext();
        if (persist) {
            Prefs.setServiceOn(app, true);
        }
        Intent i = new Intent(app, SpeakerService.class).setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Api26.startForegroundService(app, i);
            } else {
                app.startService(i);
            }
        } catch (Throwable t) {
            // Android 12+ 从后台启动前台服务会被拒（ForegroundServiceStartNotAllowedException），
            // 或 ROM 限制后台服务；此时只能等用户回到前台再启动
            Logs.w(TAG, "start rejected", t);
        }
    }

    /** 停止常驻聆听（通知栏「停止」按钮与 UI 开关都走这里）。 */
    public static void stop(Context c) {
        if (c == null) {
            return;
        }
        Context app = c.getApplicationContext();
        Prefs.setServiceOn(app, false);
        try {
            app.stopService(new Intent(app, SpeakerService.class));
        } catch (Throwable t) {
            Logs.w(TAG, "stopService failed", t);
        }
    }

    /** 当前麦克风采集链路/AEC 状态（设置页与运行日志诊断用）。 */
    public static String audioDiagnostics() {
        SpeakerService s = INSTANCE;
        if (s == null || s.audio == null) {
            return "麦克风未启动";
        }
        return s.audio.pathSummary();
    }

    /** 运行中的采集是否已有可用 AEC（HAL 通话链路或效果接口）。 */
    public static boolean audioAecActive() {
        SpeakerService s = INSTANCE;
        return s != null && s.audio != null && s.audio.hasAecPath();
    }

    /** 调试用：暂停采集投递（不停止采集线程）。 */
    public static void pauseAudioInput(boolean paused) {
        SpeakerService s = INSTANCE;
        if (s != null && s.audio != null) {
            s.audio.setPaused(paused);
        }
    }

    /** 麦克风是否处于静音状态（静音只停采集/聆听，不停止服务与音乐）。 */
    public static boolean isMicMuted(Context c) {
        return c != null && Prefs.micMuted(c.getApplicationContext());
    }

    /**
     * 切换麦克风静音：只启停麦克风采集、唤醒与云端上行；常驻服务、音乐播放、
     * 闹钟与天气刷新都保持运行。
     */
    public static void setMicMuted(Context c, boolean muted) {
        if (c == null) {
            return;
        }
        Context app = c.getApplicationContext();
        Prefs.setMicMuted(app, muted);
        final SpeakerService s = INSTANCE;
        if (s != null) {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    s.applyMicMuted(muted);
                }
            });
        }
        broadcastMic(app);
    }

    private static void broadcastMic(Context c) {
        if (c == null) {
            return;
        }
        try {
            Intent i = new Intent(ACTION_MIC).setPackage(c.getPackageName());
            c.sendBroadcast(i);
        } catch (Throwable t) {
            Logs.w(TAG, "broadcast mic state failed", t);
        }
    }

    /** 主线程执行静音/取消静音。 */
    private void applyMicMuted(boolean muted) {
        micMuted = muted;
        if (muted) {
            // 先退出当前聆听/播报并回到待机，再彻底停掉采集线程（释放 AudioRecord）。
            enqueueCmd("{\"cmd\":\"stop_speak\"}");
            AudioInput a = audio;
            if (a != null) {
                try {
                    a.stop();
                } catch (Throwable t) {
                    Logs.w(TAG, "mic stop failed", t);
                }
            }
            XiaozhiAudio z = xz;
            if (z != null) {
                z.setUplink(false);
            }
            try {
                WakeAck.get().stop();
            } catch (Throwable ignored) {
            }
            Notifier.updateMuted(this, "音乐、闹钟与天气继续运行");
        } else {
            Notifier.update(this, "正在聆听…");
            if (coreReady) {
                startAudio();
            }
        }
    }

    /** 服务是否在前台运行。 */
    public static boolean isRunning() {
        return RUNNING && INSTANCE != null;
    }

    /** 通知界面：常驻服务的存活状态已变化（创建/销毁）。 */
    private static void broadcastRunning(Context c) {
        if (c == null) {
            return;
        }
        try {
            Intent i = new Intent(ACTION_RUNNING).setPackage(c.getPackageName());
            c.sendBroadcast(i);
        } catch (Throwable t) {
            Logs.w(TAG, "broadcast running state failed", t);
        }
    }

    /** 当前语音状态（sleep / waked / listening / thinking / speaking / followup）。 */
    public static String currentState() {
        SpeakerService s = INSTANCE;
        return s == null ? "sleep" : s.curState;
    }

    /** 最近一帧麦克风输入电平（dBFS）；服务或采集未启动时返回 -120。 */
    public static float lastMicDb() {
        SpeakerService s = INSTANCE;
        AudioInput a = s == null ? null : s.audio;
        return a == null ? -120f : a.levelDb();
    }

    /** 查询当前音频/绘本播放进度（毫秒）。 */
    public static int musicPositionMs() {
        SpeakerService s = INSTANCE;
        return s == null ? 0 : MusicPlayer.get(s).currentPositionMs();
    }

    /** 查询当前音频/绘本总时长（毫秒，未知时为 0）。 */
    public static int musicDurationMs() {
        SpeakerService s = INSTANCE;
        return s == null ? 0 : MusicPlayer.get(s).durationMs();
    }

    /** 查询当前缓冲百分比（0-100）。 */
    public static int musicBufferedPercent() {
        SpeakerService s = INSTANCE;
        return s == null ? 0 : MusicPlayer.get(s).bufferedPercent();
    }

    /** 切换上一首 / 上一章。 */
    public static void musicPrev(Context c) {
        if (c != null) {
            MusicPlayer.get(c).previous();
        }
    }

    /** 切换下一首 / 下一章。 */
    public static void musicNext(Context c) {
        if (c != null) {
            MusicPlayer.get(c).next();
        }
    }

    /** 暂停或继续当前播放。 */
    public static void musicTogglePause(Context c) {
        if (c == null) {
            return;
        }
        MusicPlayer mp = MusicPlayer.get(c);
        if (mp.isPaused()) {
            mp.resume();
        } else {
            mp.pause();
        }
    }

    /** 停止播放。 */
    public static void musicStop(Context c) {
        if (c != null) {
            MusicPlayer.get(c).stop();
        }
    }

    /** 跳转到指定毫秒。 */
    public static void musicSeekTo(Context c, int positionMs) {
        if (c != null) {
            MusicPlayer.get(c).seekTo(positionMs);
        }
    }

    /** 相对当前位置快进/快退指定毫秒（如 -15000 / +15000）。 */
    public static void musicSeekBy(Context c, int deltaMs) {
        if (c != null) {
            MusicPlayer.get(c).seekBy(deltaMs);
        }
    }

    /**
     * 把一条 {@code CoreBridge.request} 命令转发给服务（服务未运行时会先自启）。
     *
     * <p>结果通过 {@link #ACTION_EVENT}（type="cmd_result"）广播回来。
     */
    public static void command(Context c, String cmdJson) {
        if (c == null || cmdJson == null || cmdJson.length() == 0) {
            return;
        }
        Context app = c.getApplicationContext();
        Intent i = new Intent(app, SpeakerService.class)
                .setAction(ACTION_CMD)
                .putExtra(EXTRA_CMD, cmdJson);
        try {
            if (!isRunning()) {
                // 先拉起前台服务；服务会把命令排队，等核心就绪后补发，不会丢。
                // 注意 persist=false：只是投递一条命令，不代表用户打开了常驻聆听
                startInternal(app, false);
            }
            app.startService(i);
        } catch (Throwable t) {
            // Android 8+ 后台 startService 会抛 IllegalStateException；静默放弃，UI 侧有超时处理
            Logs.w(TAG, "command dispatch failed", t);
        }
    }

    /**
     * 音乐/绘本等本地媒体真正开始播放：立即退出当前实时对话，回到待机（唤醒词仍可唤醒）。
     *
     * <p>否则播报结束后的连续对话追问窗口、或服务端遗留的聆听态会继续留着，
     * 外放的媒体声音会被 VAD 当成用户说话，设备反而又进入聆听。
     */
    public static void onMediaPlaybackStarted(Context c) {
        if (c == null) {
            return;
        }
        final SpeakerService svc = INSTANCE;
        if (svc == null) {
            command(c, "{\"cmd\":\"playback_started\"}");
            return;
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            svc.leaveRealtimeDialog(c);
        } else {
            svc.main.post(new Runnable() {
                @Override
                public void run() {
                    svc.leaveRealtimeDialog(c);
                }
            });
        }
    }

    private void leaveRealtimeDialog(Context c) {
        if (speaking) {
            // 兜底：媒体开始播放时若确认语还没播完，先收口播报器，避免两路声音叠在一起
            finishSpeaking(null, true);
        }
        command(c, "{\"cmd\":\"playback_started\"}");
    }

    // ---- 生命周期 ----

    @Override
    public void onCreate() {
        super.onCreate();
        BootTrace.mark(this, "svc:onCreate");
        INSTANCE = this;
        RUNNING = true;
        micMuted = Prefs.micMuted(this);
        broadcastRunning(this);
        Notifier.createChannel(this);
        BootTrace.mark(this, "svc:notifier");
        // 本地技能执行器（单例）：持有音乐播放器，并顺手缓存最近一次天气事件
        SkillRouter.get(this);
        // 预探测系统 TTS 是否可用（精简 ROM 无语音引擎时可尽早对问答技能回落小智云端）
        SkillTts.get(this).prewarm();
        BootTrace.mark(this, "svc:skillRouter");
        acquireWakeLock();
        tts = new TtsPlayer(this);
        tts.setOnSpoken(new TtsPlayer.OnSpoken() {
            @Override
            public void onSpoken(String engine) {
                // 系统 TTS 播完 / 云端 PCM 拉空：由 Java 侧收口，保证回声门一定被关掉
                finishSpeaking(null, false);
            }
        });
        BootTrace.mark(this, "svc:tts");
        xz = new XiaozhiAudio(this);
        xz.setOnFirstAudio(new XiaozhiAudio.OnFirstAudio() {
            @Override
            public void onFirstAudio() {
                if (speaking) {
                    CoreBridge.get().notifyPlayback(true);
                }
            }
        });
        xz.setOnDrained(new XiaozhiAudio.OnDrained() {
            @Override
            public void onDrained() {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        finishSpeaking(null, false);
                    }
                });
            }
        });
        audio = new AudioInput(this, new AudioInput.Callback() {
            @Override
            public void onError(String msg) {
                broadcastError("mic", msg);
            }
        });
        // 上行：同一帧 PCM 在 uplink 打开时也喂给小智编码（关闭时它自己立刻返回）
        audio.setXiaozhi(xz);
        // 唤醒提示音：预合成苹果风双音峰鸣，唤醒事件到来时零等待播放
        WakeAck.get().preload(this);
        BootTrace.mark(this, "svc:audio");
        CoreBridge.get().addListener(coreListener);
        Prefs.addListener(prefsListener);
        lastBookReady = isBookReady(Prefs.config(this));
        try {
            if (Prefs.getBool(this, "web.enabled", true)) {
                com.xiaozhi.speaker.web.WebAdminService.sync(this);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "web admin sync skipped", t);
        }
        ThreadFactory tf = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "xz-cmd");
                t.setDaemon(true);
                return t;
            }
        };
        cmdExec = Executors.newSingleThreadExecutor(tf);
        // 端侧识别线程：和命令线程分开，识别时不会卡住 cmd_result
        ThreadFactory atf = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "xz-asr");
                t.setDaemon(true);
                return t;
            }
        };
        asrExec = Executors.newSingleThreadExecutor(atf);
        BootTrace.mark(this, "svc:created");
        Logs.i(TAG, "created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            // 通知栏「停止」：先把用户意图记下来（下次开机不再自启），再自杀
            Prefs.setServiceOn(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        // 必须第一时间进前台，否则 5s 内会被系统回收
        boolean fg = enterForeground();
        if (!fg) {
            Logs.w(TAG, "foreground rejected, service will be short lived");
        }
        if (intent != null && ACTION_CMD.equals(intent.getAction())) {
            enqueueCmd(intent.getStringExtra(EXTRA_CMD));
        }
        ensureCore();
        // START_STICKY：被系统杀掉后尽量拉起（麦克风前台服务被杀通常是系统资源紧张）
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        Logs.i(TAG, "destroy");
        RUNNING = false;
        // 1) 反注册监听，避免销毁过程中还收到事件
        CoreBridge.get().removeListener(coreListener);
        Prefs.removeListener(prefsListener);
        // 2) 停采集与播报（先关麦克风，再关核心）
        main.post(new Runnable() {
            @Override
            public void run() {
                clearPendingMusicPlay();
                clearPendingAfterSpeak();
            }
        });
        AudioInput a = audio;
        audio = null;
        if (a != null) {
            try {
                a.stop();
            } catch (Throwable t) {
                Logs.w(TAG, "audio stop failed", t);
            }
        }
        try {
            WakeAck.get().stop();
        } catch (Throwable ignored) {
        }
        TtsPlayer p = tts;
        tts = null;
        if (p != null) {
            try {
                p.release();
            } catch (Throwable t) {
                Logs.w(TAG, "tts release failed", t);
            }
        }
        XiaozhiAudio z = xz;
        xz = null;
        if (z != null) {
            try {
                z.release();
            } catch (Throwable t) {
                Logs.w(TAG, "xiaozhi audio release failed", t);
            }
        }
        speaking = false;
        AudioInput spkOut = audio;
        if (spkOut != null) {
            spkOut.setSpeaking("speaking".equals(curState));
        }
        // 3) 关核心与事件泵
        try {
            CoreBridge.get().notifyPlayback(false);
        } catch (Throwable ignored) {
            // native 已卸载（只有进程退出时才可能）
        }
        CoreBridge.get().stop();
        CoreBridge.get().stopEventPump();
        // 4) 命令线程
        ExecutorService ex = cmdExec;
        cmdExec = null;
        if (ex != null) {
            ex.shutdownNow();
        }
        // 4.1) 端侧识别线程 + 释放 ASR 引擎（40 MB 级内存，别留着）
        ExecutorService ax = asrExec;
        asrExec = null;
        if (ax != null) {
            ax.shutdownNow();
        }
        try {
            LocalAsr.get().release();
        } catch (Throwable t) {
            Logs.w(TAG, "local asr release failed", t);
        }
        try {
            LocalKws.get().release();
        } catch (Throwable t) {
            Logs.w(TAG, "local kws release failed", t);
        }
        // 5) wake lock 与前台通知
        releaseWakeLock();
        // 6) 技能执行器：停音乐、放掉技能 TTS、反注册天气缓存
        try {
            SkillRouter.get(this).release();
        } catch (Throwable t) {
            Logs.w(TAG, "skill router release failed", t);
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
            // 未成功进前台时 stopForeground 会抛异常
        }
        INSTANCE = null;
        broadcastRunning(this);
        super.onDestroy();
    }

    // ---- 初始化 ----

    private void ensureCore() {
        if (coreInitStarted) {
            return;
        }
        coreInitStarted = true;
        // 唤醒引擎不依赖 Rust 核心：与核心初始化并行加载，避免核心启动后才开始
        // 15~20 秒的 ONNX 模型构建，让唤醒词更早可用。
        LocalKws.get().init(getApplicationContext());
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                initCore();
            }
        }, "xz-core-init");
        t.setDaemon(true);
        t.start();
    }

    /** 工作线程：初始化 Rust 核心、起事件泵、开采集、补发排队命令。 */
    private void initCore() {
        boolean ok;
        try {
            String json = Prefs.configJson(this);
            ok = CoreBridge.get().init(this, json);
            if (!ok) {
                broadcastError("core", "语音核心初始化失败（native 库可能未打包）");
            }
            CoreBridge.get().startEventPump();
            if (ok && !CoreBridge.get().start()) {
                broadcastError("core", "语音核心启动失败");
            }
            if (ok) {
                // 端侧唤醒词引擎（sherpa KWS，内置 4 组唤醒词 + 自定义词）：结果经 kws_ready 回报核心。
                // 初始化已在 ensureCore() 提前并行启动；这里补发一次状态（若已就绪则立即回报）。
                LocalKws.get().init(this);
                LocalKws.get().publishStatus();
                if ("local".equals(Prefs.getString(this, "xiaozhi.asrMode", "cloud"))
                        && AsrModelManager.get(this).isInstalled()
                        && !LocalAsr.get().isReady()) {
                    LocalAsr.get().init(this);
                }
                if (Prefs.getBool(this, "xiaozhi.enabled", true)) {
                    CoreBridge.request("{\"cmd\":\"xz_connect_auto\"}");
                }
            }
        } catch (Throwable t) {
            // native 库加载失败 / 内存不足 / 唤醒词模板损坏
            Logs.e(TAG, "core init crash", t);
            broadcastError("core", "语音核心初始化异常：" + t.getClass().getSimpleName());
        }
        if (INSTANCE != this) {
            // 初始化期间服务已被停止（用户快速开关）：把刚起的核心收回，不残留采集
            CoreBridge.get().stop();
            CoreBridge.get().stopEventPump();
            return;
        }
        coreReady = true;
        main.post(new Runnable() {
            @Override
            public void run() {
                startAudio();
                flushPendingCmds();
            }
        });
        // 空闲预热轻量 QuickJS 音源引擎：不创建 WebView，只提前建好上下文/宿主，首次点歌零初始化等待。
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject mc = Prefs.config(SpeakerService.this).optJSONObject("music");
                    boolean useLxScript = false;
                    if (mc != null) {
                        if ("lx_script".equals(mc.optString("mode", ""))
                                && mc.optString("scriptFile", "").trim().length() > 0) {
                            useLxScript = true;
                        } else {
                            JSONArray sources = mc.optJSONArray("sources");
                            for (int i = 0; sources != null && i < sources.length(); i++) {
                                JSONObject s = sources.optJSONObject(i);
                                if (s != null && "lx_script".equals(s.optString("mode", ""))
                                        && s.optString("scriptFile", "").trim().length() > 0) {
                                    useLxScript = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (useLxScript) {
                        LxScriptEngine.get(SpeakerService.this).prewarm();
                    }
                } catch (Throwable t) {
                    Logs.w(TAG, "music engine prewarm skipped", t);
                }
            }
        }, 3000L);
    }

    /**
     * 播放「我在」应答音并在实际播完（按 AudioTrack 播放头确认）后通知核心进入聆听。
     * 播放前先给采集线程设保守静默上限，并退出通话音频模式避免切路由吞音。
     */
    private void playWakeAckAndListen() {
        WakeAck ack = WakeAck.get();
        final AudioInput ain = audio;
        if (ain != null) {
            ain.setVoiceSession(false);
            ain.muteFor(ack.durationMs() + 1200L);
        }
        Runnable beforePlay = ain == null ? null : new Runnable() {
            @Override
            public void run() {
                ain.waitVoiceAudioModeReleased(250L);
            }
        };
        ack.play(this, beforePlay, new Runnable() {
            @Override
            public void run() {
                onWakeAckDone();
            }
        });
    }

    private void onWakeAckDone() {
        if (micMuted) {
            return;
        }
        AudioInput ain = audio;
        if (ain != null) {
            // WakeAck 已在语音主体播完后等待 READY_TAIL_MS，直接解除静默避免吞掉用户首字
            ain.overrideMuteFor(0L);
        }
        enqueueCmd("{\"cmd\":\"wake_ack_done\"}");
    }

    private void pauseMusicIfPlaying() {
        main.post(new Runnable() {
            @Override
            public void run() {
                MusicPlayer mp = MusicPlayer.get(SpeakerService.this);
                if (mp.isPlaying()) {
                    musicPausedByVoice = true;
                    mp.pause();
                }
            }
        });
    }

    private void resumeMusicIfPausedByVoice() {
        if (!musicPausedByVoice) {
            return;
        }
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!musicPausedByVoice || speaking || !"sleep".equals(curState)) {
                    return;
                }
                musicPausedByVoice = false;
                MusicPlayer mp = MusicPlayer.get(SpeakerService.this);
                if (mp.isPaused()) {
                    mp.resume();
                }
            }
        }, 260L);
    }

    private static boolean isExplicitMusicSkillIntent(String intent) {
        return "musicPlay".equals(intent)
                || "musicPause".equals(intent)
                || "musicStop".equals(intent)
                || "musicResume".equals(intent)
                || "musicNext".equals(intent)
                || "musicPrev".equals(intent)
                || "bookPlay".equals(intent)
                || "playlistPlay".equals(intent);
    }

    /** 识别到「再见/拜拜/退下/晚安」等告别语时，不再自动续播，并主动停止当前音乐。 */
    private static boolean isGoodbyeSpeech(String raw) {
        if (raw == null) {
            return false;
        }
        String t = raw.trim().replaceAll("[\\s，。！？、,.!?~～]+", "");
        if (t.isEmpty() || t.length() > 16) {
            return false;
        }
        String[] words = {
                "再见", "拜拜", "退下", "晚安", "休息吧", "回待机",
                "结束对话", "关闭对话", "退出对话", "不用了", "没事了", "闭嘴", "别放了", "停止播放", "关掉音乐"
        };
        for (String w : words) {
            if (t.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private void stopMusicOnGoodbye() {
        musicPausedByVoice = false;
        main.post(new Runnable() {
            @Override
            public void run() {
                MusicPlayer mp = MusicPlayer.get(SpeakerService.this);
                if (mp.isPlaying() || mp.isPaused()) {
                    mp.stop();
                }
            }
        });
    }

    private static boolean isBookReady(JSONObject cfg) {
        if (cfg == null) {
            return false;
        }
        JSONObject book = cfg.optJSONObject("book");
        return book != null && book.optBoolean("enabled", false)
                && Prefs.isValidHttpUrl(book.optString("baseUrl", ""));
    }

    private void persistSwitchedMusicSource(final String sourceId) {
        if (sourceId == null || sourceId.length() == 0) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject cur = Prefs.config(SpeakerService.this).optJSONObject("music");
                    if (cur == null || sourceId.equals(cur.optString("activeSourceId", ""))) {
                        return;
                    }
                    JSONArray arr = cur.optJSONArray("sources");
                    if (arr == null) {
                        return;
                    }
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject s = arr.optJSONObject(i);
                        if (s != null && sourceId.equals(s.optString("id", ""))) {
                            JSONObject patch = new JSONObject()
                                    .put("activeSourceId", sourceId)
                                    .put("mode", s.optString("mode", "lx_source"))
                                    .put("sourceName", s.optString("name", ""))
                                    .put("base", s.optString("base", ""))
                                    .put("apiKey", s.optString("apiKey", ""))
                                    .put("directUrl", s.optString("directUrl", ""))
                                    .put("scriptFile", s.optString("scriptFile", ""));
                            if (s.optString("searchPath", "").length() > 0) {
                                patch.put("searchPath", s.optString("searchPath", ""));
                            }
                            if (s.optString("urlPath", "").length() > 0) {
                                patch.put("urlPath", s.optString("urlPath", ""));
                            }
                            if (s.optString("source", "").length() > 0) {
                                patch.put("source", s.optString("source", ""));
                            }
                            if (s.optString("quality", "").length() > 0) {
                                patch.put("quality", s.optString("quality", ""));
                            }
                            Prefs.patch(SpeakerService.this, new JSONObject().put("music", patch));
                            return;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void onMusicPlayEvent(final JSONObject json) {
        if (json == null) {
            return;
        }
        String switchedId = json.optString("switched_source_id", "").trim();
        if (switchedId.length() > 0) {
            persistSwitchedMusicSource(switchedId);
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                if (speaking || "speaking".equals(curState) || "thinking".equals(curState)) {
                    clearPendingMusicPlay();
                    pendingMusicPlay = json;
                    pendingMusicCloudSpoke = speaking || "speaking".equals(curState);
                    schedulePendingMusicFallback();
                } else {
                    // 无云端播报流程（如本地歌单/绘本直出）：按 skills.announceTrack 本地播报「现在为你播放」
                    MusicPlayer.get(SpeakerService.this).playResolved(json, true);
                }
            }
        });
    }

    /**
     * 只在 TTS 真正说完后再开播音乐。不能用固定 4.5 秒强启：长回复还在播时会
     * 触发 onMediaPlaybackStarted -> leaveRealtimeDialog，反而把助手自己打断。
     * 这里持续检查，等 speaking/thinking 结束或 finishSpeaking 回调收口。
     */
    private void schedulePendingMusicFallback() {
        pendingMusicFallback = new Runnable() {
            @Override
            public void run() {
                if (pendingMusicPlay == null) {
                    return;
                }
                if (speaking || "speaking".equals(curState) || "thinking".equals(curState)) {
                    main.postDelayed(this, 1000L);
                } else {
                    flushPendingMusicPlay();
                }
            }
        };
        main.postDelayed(pendingMusicFallback, 1000L);
    }

    private void flushPendingMusicPlay() {
        JSONObject j = pendingMusicPlay;
        boolean announceLocally = !pendingMusicCloudSpoke;
        clearPendingMusicPlay();
        if (j != null) {
            MusicPlayer.get(this).playResolved(j, announceLocally);
        }
    }

    private void clearPendingMusicPlay() {
        pendingMusicPlay = null;
        pendingMusicCloudSpoke = false;
        if (pendingMusicFallback != null) {
            main.removeCallbacks(pendingMusicFallback);
            pendingMusicFallback = null;
        }
    }

    /**
     * 把“开始/继续/切歌/切换播放模式后恢复”等媒体动作排到本轮播报结束之后，
     * 避免一开播就调用 onMediaPlaybackStarted 把助手确认语打断。
     */
    public static void runAfterSpeaking(Context c, final Runnable action) {
        if (action == null) {
            return;
        }
        final SpeakerService s = INSTANCE;
        if (s == null) {
            action.run();
            return;
        }
        s.main.post(new Runnable() {
            @Override
            public void run() {
                boolean busy = s.speaking || "speaking".equals(s.curState)
                        || "thinking".equals(s.curState);
                if (!busy) {
                    action.run();
                    return;
                }
                s.pendingAfterSpeak.add(action);
                s.scheduleAfterSpeakCheck();
            }
        });
    }

    private void scheduleAfterSpeakCheck() {
        if (afterSpeakCheck != null) {
            return;
        }
        afterSpeakCheck = new Runnable() {
            @Override
            public void run() {
                afterSpeakCheck = null;
                if (pendingAfterSpeak.isEmpty()) {
                    return;
                }
                if (speaking || "speaking".equals(curState) || "thinking".equals(curState)) {
                    scheduleAfterSpeakCheck();
                    return;
                }
                runPendingAfterSpeak();
            }
        };
        main.postDelayed(afterSpeakCheck, 500L);
    }

    private void runPendingAfterSpeak() {
        if (pendingAfterSpeak.isEmpty()) {
            return;
        }
        if (afterSpeakCheck != null) {
            main.removeCallbacks(afterSpeakCheck);
            afterSpeakCheck = null;
        }
        List<Runnable> copy = new ArrayList<>(pendingAfterSpeak);
        pendingAfterSpeak.clear();
        for (Runnable r : copy) {
            try {
                r.run();
            } catch (Throwable t) {
                Logs.w(TAG, "after-speak action failed", t);
            }
        }
    }

    private void clearPendingAfterSpeak() {
        pendingAfterSpeak.clear();
        if (afterSpeakCheck != null) {
            main.removeCallbacks(afterSpeakCheck);
            afterSpeakCheck = null;
        }
    }

    private void startAudio() {
        AudioInput a = audio;
        if (a == null || micMuted) {
            return;
        }
        if (!Perms.hasMic(this)) {
            broadcastError("mic", "缺少录音权限，无法聆听");
            return;
        }
        try {
            a.setGain(Prefs.getFloat(this, "audio.inputGain", 2.2f));
            a.setAutoGain(Prefs.getBool(this, "audio.autoGain", true));
            a.setAec(Prefs.getBool(this, "audio.aec", true));
            a.setKws(Prefs.getBool(this, "wake.enabled", true));
            a.start();
        } catch (Throwable t) {
            // AudioRecord 构造/线程创建失败（设备无麦克风、被占用）
            Logs.e(TAG, "start audio failed", t);
            broadcastError("mic", "麦克风启动失败");
        }
    }

    // ---- 事件派发 ----

    private void handleEvent(String type, JSONObject json) {
        if (type == null) {
            return;
        }
        if ("utterance".equals(type)) {
            // 端侧模式：Rust 录完一句话，把采样数交过来，Java 取走 PCM 做离线识别
            onUtterance(json);
            return;
        }
        if ("state".equals(type)) {
            curState = json.optString("state", "");
            AudioInput a = audio;
            if (a != null) {
                // sleep / waked 保持待机采集（VOICE_RECOGNITION），避免切 IN_COMMUNICATION 掐断「我在」；
                // thinking / speaking / followup 开启通话 AEC 链路（为播报打断提前就绪）；
                // listening 沿用当前采集链路：唤醒后保持 VOICE_RECOGNITION 零重开（消除 150~350ms
                // 重开断流 + 200ms 切源重标定丢字），追问/打断后保持 VOICE_COMMUNICATION 同样零重开。
                if ("sleep".equals(curState) || "waked".equals(curState) || curState.length() == 0) {
                    a.setVoiceSession(false);
                } else if ("thinking".equals(curState) || "speaking".equals(curState)
                        || "followup".equals(curState)) {
                    a.setVoiceSession(true);
                }
                // 端侧 KWS 不再在 listening 时静音：聆听中命中由核心忽略，
                // 但流保持连续，进入 thinking/speaking 后能立刻用于唤醒词打断。
                a.setSpeaking(speaking || "speaking".equals(curState));
            }
            if ("listening".equals(curState) && !micMuted) {
                pauseMusicIfPlaying();
            } else if ("sleep".equals(curState)) {
                resumeMusicIfPausedByVoice();
            }
            try {
                Intent i = new Intent(ACTION_STATE).setPackage(getPackageName());
                i.putExtra(EXTRA_STATE, curState);
                i.putExtra(EXTRA_JSON, json.toString());
                sendBroadcast(i);
            } catch (Throwable t) {
                Logs.w(TAG, "broadcast state failed", t);
            }
            return;
        }
        if ("barge_in".equals(type)) {
            if (micMuted) {
                return;
            }
            // 唤醒词打断：喊唤醒词让正在播报的音箱停下时，先退出通话模式再播报「我在」，
            // 播完后由 onWakeAckDone 通知核心正式进入聆听。
            if ("keyword".equals(json.optString("mode", ""))) {
                playWakeAckAndListen();
            }
            broadcastEvent(type, json.toString(), null);
            return;
        }
        if ("wake".equals(type)) {
            if (micMuted) {
                return;
            }
            pauseMusicIfPlaying();
            playWakeAckAndListen();
        }
        if ("xiaozhi_status".equals(type)) {
            String st = json.optString("state", "");
            if ("disconnected".equals(st) || "error".equals(st)) {
                // 断了就别再编码上行：否则包只会在通道里堆积，重连后一次灌给服务端
                XiaozhiAudio a = xz;
                if (a != null) {
                    a.setUplink(false);
                }
            }
            // 状态行照常广播给设置页（含 activating 的激活码与错误文案）
            broadcastEvent(type, json.toString(), null);
            return;
        }
        if ("xiaozhi_hello".equals(type)) {
            XiaozhiAudio a = xz;
            if (a != null) {
                a.setDownRate(json.optInt("sample_rate", 24000));
            }
            broadcastEvent(type, json.toString(), null);
            return;
        }
        if ("xiaozhi_uplink".equals(type)) {
            XiaozhiAudio a = xz;
            if (a != null) {
                a.setUplink(json.optBoolean("on", false));
            }
            broadcastEvent(type, json.toString(), null);
            return;
        }
        if ("speak_start".equals(type)) {
            onSpeakStart(json);
            return;
        }
        if ("speak_stream_end".equals(type)) {
            XiaozhiAudio a = xz;
            if (a != null) {
                a.markStreamEnd();
            } else {
                finishSpeaking(null, false);
            }
            return;
        }
        if ("speak_end".equals(type)) {
            finishSpeaking(json, false);
            return;
        }
        if ("music_cue".equals(type) || "musicCue".equals(type)) {
            String cue = json.optString("text", "").trim();
            if (cue.length() > 0 && !speaking && !"speaking".equals(curState)
                    && Prefs.getBool(this, "skills.announceTrack", true)) {
                SkillTts.get(this).speak(cue);
            }
            return;
        }
        if ("music_play".equals(type) || "musicPlay".equals(type)) {
            musicPausedByVoice = false;
            onMusicPlayEvent(json);
            broadcastEvent("music_play", json.toString(), null);
            return;
        }
        if ("diag".equals(type)) {
            try {
                Intent i = new Intent(ACTION_DIAG).setPackage(getPackageName());
                i.putExtra(EXTRA_JSON, json.toString());
                sendBroadcast(i);
            } catch (Throwable t) {
                Logs.w(TAG, "broadcast diag failed", t);
            }
        }
        // 本地技能 / 音乐：交给 SkillRouter 执行（倒计时、闹钟、音量、报时、播放）。
        // 不 return：广播照旧发给 UI，设置页与主页还要看这些事件。
        if ("asr_final".equals(type)) {
            String userText = json.optString("text", "");
            SkillRouter.get(this).rememberLastUserText(userText);
            if (isGoodbyeSpeech(userText)) {
                stopMusicOnGoodbye();
            }
        } else if ("skill".equals(type) || "musicResult".equals(type) || "music_result".equals(type)
                || "musicUrl".equals(type) || "music_url".equals(type)) {
            if ("skill".equals(type) && isExplicitMusicSkillIntent(json.optString("intent", ""))) {
                musicPausedByVoice = false;
            }
            SkillRouter.get(this).onEvent(type, json);
        } else if ("cmd_result".equals(type) && json.optBoolean("ok", false)
                && "weather_locate".equals(json.optString("cmd", ""))) {
            persistLocatedWeather(json);
        }
        broadcastEvent(type, json.toString(), null);
    }

    /** weather_locate 异步完成后顺手落盘，避免用户离开天气设置页就丢失新定位。 */
    private void persistLocatedWeather(final JSONObject json) {
        final String city = json.optString("city", "").trim();
        final double lat = json.optDouble("lat", 0d);
        final double lon = json.optDouble("lon", 0d);
        if (city.length() == 0 && Math.abs(lat) < 0.01 && Math.abs(lon) < 0.01) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject cur = Prefs.config(SpeakerService.this).optJSONObject("weather");
                    String curCity = cur == null ? "" : cur.optString("city", "").trim();
                    double curLat = cur == null ? 0d : cur.optDouble("lat", 0d);
                    double curLon = cur == null ? 0d : cur.optDouble("lon", 0d);
                    String nextCity = city.length() > 0 ? city : curCity;
                    if (nextCity.equals(curCity) && Math.abs(lat - curLat) <= 1e-4
                            && Math.abs(lon - curLon) <= 1e-4) {
                        return;
                    }
                    JSONObject w = new JSONObject()
                            .put("city", nextCity)
                            .put("lat", lat)
                            .put("lon", lon);
                    Prefs.patch(SpeakerService.this, new JSONObject().put("weather", w));
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** music_import 成功后顺手落盘，保证服务/调试入口导入的音源设置也同步回 Prefs。 */
    private void persistImportedMusic(JSONObject musicObj) {
        if (musicObj == null) {
            return;
        }
        try {
            JSONObject cur = Prefs.config(this).optJSONObject("music");
            if (cur != null && cur.toString().equals(musicObj.toString())) {
                return;
            }
            Prefs.patch(this, new JSONObject().put("music", musicObj));
        } catch (Throwable ignored) {
        }
    }

    private void onSpeakStart(JSONObject json) {
        String engine = json.optString("engine", "cloud");
        int sampleRate = json.optInt("sample_rate", 24000);
        float rate = (float) json.optDouble("rate", 0.5);
        String text = json.optString("text", "");
        // 云端/核心正式开播时立刻停掉本地垫话（如「好的，现在为你搜索」），避免双声叠加
        SkillTts.get(this).stop();
        if (pendingMusicPlay != null) {
            pendingMusicCloudSpoke = true;
        }
        // 先转发给 UI（字幕要立刻出现），再做播放侧动作
        broadcastEvent("speak_start", json.toString(), null);
        speaking = true;
        AudioInput spkIn = audio;
        if (spkIn != null) {
            spkIn.setSpeaking(true);
        }
        if ("opus".equals(engine)) {
            // 小智云端 Opus 下行：TtsPlayer 不参与，由 XiaozhiAudio 真正写出第一帧 PCM 时再 notifyPlayback(true)
            XiaozhiAudio a = xz;
            if (a == null || !a.startPlayback(sampleRate)) {
                Logs.w(TAG, "opus playback unavailable");
                finishSpeaking(null, true);
            }
            return;
        }
        // 非 Opus 模式先开回声门再出声
        CoreBridge.get().notifyPlayback(true);
        TtsPlayer p = tts;
        if (p == null) {
            finishSpeaking(null, true);
            return;
        }
        try {
            if ("system".equals(engine)) {
                p.speakSystem(text, rate);
            } else {
                p.playCloud(sampleRate, engine);
            }
        } catch (Throwable t) {
            // TTS/AudioTrack 构造失败：立刻收口，别让回声门一直开着
            Logs.w(TAG, "speak start failed", t);
            finishSpeaking(null, true);
        }
    }

    /**
     * 结束一次播报（幂等）：停播 → notifyPlayback(false) → 广播 speak_end。
     *
     * @param origin Rust 发来的原始 speak_end JSON，Java 侧合成时传 null
     */
    private void finishSpeaking(JSONObject origin, boolean interrupted) {
        if (!speaking) {
            // Rust 与 TtsPlayer 都会报「播完」，只认第一次，避免重复广播
            return;
        }
        speaking = false;
        AudioInput spkOut = audio;
        if (spkOut != null) {
            spkOut.setSpeaking("speaking".equals(curState));
        }
        XiaozhiAudio a = xz;
        if (a != null) {
            // speak_end / 打断 / stop_speak：暂停并丢弃残余帧
            a.stopPlayback();
        }
        TtsPlayer p = tts;
        if (p != null) {
            try {
                p.stop();
            } catch (Throwable t) {
                Logs.w(TAG, "tts stop failed", t);
            }
        }
        // 停完才关回声门：flush 之后才没有残余声音，避免尾音被当成用户说话
        CoreBridge.get().notifyPlayback(false);
        JSONObject j;
        try {
            j = origin != null ? new JSONObject(origin.toString()) : new JSONObject();
            j.put("type", "speak_end");
            // 保留 Rust 自己的 interrupted 判定（用户打断），Java 合成的按参数填
            boolean itr = origin != null ? origin.optBoolean("interrupted", interrupted) : interrupted;
            j.put("interrupted", itr);
        } catch (Throwable t) {
            j = new JSONObject();
        }
        broadcastEvent("speak_end", j.toString(), null);
        boolean itr = j.optBoolean("interrupted", interrupted);
        if (!itr) {
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    flushPendingMusicPlay();
                    runPendingAfterSpeak();
                }
            }, 150L);
        } else {
            main.post(new Runnable() {
                @Override
                public void run() {
                    clearPendingMusicPlay();
                    clearPendingAfterSpeak();
                }
            });
        }
    }

    // ---- 命令 ----

    private void enqueueCmd(String cmd) {
        if (cmd == null || cmd.length() == 0) {
            return;
        }
        synchronized (pendingCmds) {
            if (!coreReady) {
                pendingCmds.add(cmd);
                return;
            }
        }
        runCmd(cmd);
    }

    private void flushPendingCmds() {
        List<String> copy;
        synchronized (pendingCmds) {
            copy = new ArrayList<>(pendingCmds);
            pendingCmds.clear();
        }
        for (String c : copy) {
            runCmd(c);
        }
    }

    /** 命令在单线程池里跑：request 可能阻塞几秒（LLM/TTS 测试），绝不能占主线程。 */
    private void runCmd(final String cmd) {
        if (micMuted && cmd.contains("\"start_listen\"")) {
            // 麦克风静音期间不启动聆听（避免又把正在播放的音乐暂停掉）
            return;
        }
        if (cmd.contains("\"start_listen\"")) {
            pauseMusicIfPlaying();
        }
        ExecutorService ex = cmdExec;
        if (ex == null || ex.isShutdown()) {
            return;
        }
        try {
            ex.execute(new Runnable() {
                @Override
                public void run() {
                    String result;
                    try {
                        result = CoreBridge.get().requestSync(cmd);
                    } catch (Throwable t) {
                        // native 崩溃/未初始化
                        Logs.w(TAG, "request failed", t);
                        result = "{\"ok\":false,\"msg\":\"core error\"}";
                    }
                    final String r = result;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (cmd.contains("\"music_import\"")) {
                                try {
                                    JSONObject res = new JSONObject(r);
                                    if (res.optBoolean("ok", false) && res.has("music")) {
                                        persistImportedMusic(res.optJSONObject("music"));
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                            broadcastEvent("cmd_result", r, cmd);
                            if (cmd.contains("\"diag\"")) {
                                try {
                                    Intent i = new Intent(ACTION_DIAG).setPackage(getPackageName());
                                    i.putExtra(EXTRA_JSON, r);
                                    sendBroadcast(i);
                                } catch (Throwable ignored) {
                                    // 广播被系统限制（后台广播队列满）
                                }
                            }
                        }
                    });
                }
            });
        } catch (Throwable t) {
            // 线程池已关闭（服务正在销毁）
            Logs.w(TAG, "cmd dispatch failed", t);
        }
    }

    // ---- 端侧识别（utterance → asr_result / asr_failed）----

    /**
     * 握手协议第 2 步：Rust 说「这句话有 samples 个 16 kHz 采样」，Java 取走 n 个。
     *
     * <p>事件形如 {@code {"type":"utterance","samples":24000,"sample_rate":16000,"id":7}}。
     * 识别在 {@code xz-asr} 线程串行跑，结果用 {@code asr_result}/{@code asr_failed} 回给核心。
     */
    private void onUtterance(JSONObject json) {
        if (json == null) {
            return;
        }
        final int samples = json.optInt("samples", 0);
        final int rate = json.optInt("sample_rate", 16000);
        final long id = json.optLong("id", 0L);
        if (samples <= 0) {
            sendAsrFailed(id, "这句话没有采样");
            return;
        }
        ExecutorService ex = asrExec;
        if (ex == null || ex.isShutdown()) {
            sendAsrFailed(id, "识别线程未就绪");
            return;
        }
        if (!LocalAsr.get().isReady()) {
            String why = LocalAsr.get().reason();
            sendAsrFailed(id, why.length() == 0 ? "端侧引擎不可用" : why);
            return;
        }
        try {
            ex.execute(new Runnable() {
                @Override
                public void run() {
                    runUtterance(samples, rate, id);
                }
            });
        } catch (Throwable t) {
            // 线程池已关闭（服务正在销毁）
            Logs.w(TAG, "asr dispatch failed", t);
            sendAsrFailed(id, "识别线程已关闭");
        }
    }

    /** 工作线程：取 PCM → 端侧识别 → 回报。 */
    private void runUtterance(int samples, int sampleRate, long id) {
        long t0 = System.currentTimeMillis();
        short[] buf = new short[samples];
        int n;
        try {
            n = takeUtterance(buf);
        } catch (Throwable t) {
            Logs.w(TAG, "take utterance failed", t);
            n = 0;
        }
        if (n <= 0) {
            sendAsrFailed(id, "没取到音频数据");
            return;
        }
        short[] pcm = n == samples ? buf : Arrays.copyOf(buf, n);
        String text;
        try {
            text = LocalAsr.get().recognize(pcm, sampleRate);
        } catch (Throwable t) {
            Logs.e(TAG, "local asr crashed", t);
            sendAsrFailed(id, "识别异常：" + t.getClass().getSimpleName());
            return;
        }
        long ms = System.currentTimeMillis() - t0;
        if (text == null) {
            String why = LocalAsr.get().reason();
            sendAsrFailed(id, why.length() == 0 ? "端侧引擎不可用" : why);
            return;
        }
        if (text.length() == 0) {
            sendAsrFailed(id, "没听清");
            return;
        }
        Logs.i(TAG, "asr#" + id + " ok in " + ms + "ms: " + text);
        sendAsrResult(id, text);
    }

    /**
     * 从核心取走这句话的 PCM（返回实际采样数）。
     *
     * <p>{@code CoreBridge.nativeTakeUtterance(short[])} 由 Rust/核心侧并行实现，
     * 这里用反射调用，免得两边改动互相等编译；方法不存在时返回 0（= 失败，回落云端）。
     */
    private static int takeUtterance(short[] dst) {
        // 直调优先（Rust 侧已实现 nativeTakeUtterance），失败再退回反射
        try {
            return com.xiaozhi.speaker.core.CoreBridge.takeUtterance(dst);
        } catch (Throwable ignored) {
        }
        try {
            Method m = takeUtteranceMethod;
            if (m == null) {
                Class<?> c = CoreBridge.class;
                try {
                    m = c.getMethod("nativeTakeUtterance", short[].class);
                } catch (NoSuchMethodException e) {
                    m = c.getDeclaredMethod("nativeTakeUtterance", short[].class);
                    m.setAccessible(true);
                }
                takeUtteranceMethod = m;
            }
            Object r = m.invoke(CoreBridge.get(), new Object[]{dst});
            return r instanceof Integer ? ((Integer) r).intValue() : 0;
        } catch (Throwable t) {
            Logs.w(TAG, "nativeTakeUtterance unavailable", t);
            return 0;
        }
    }

    private void sendAsrResult(long id, String text) {
        try {
            JSONObject j = new JSONObject();
            j.put("cmd", "asr_result");
            j.put("id", id);
            j.put("text", text);
            CoreBridge.request(j.toString());
        } catch (Throwable t) {
            Logs.w(TAG, "report asr_result failed", t);
        }
    }

    private void sendAsrFailed(long id, String reason) {
        try {
            JSONObject j = new JSONObject();
            j.put("cmd", "asr_failed");
            j.put("id", id);
            j.put("reason", reason == null ? "" : reason);
            CoreBridge.request(j.toString());
        } catch (Throwable t) {
            Logs.w(TAG, "report asr_failed failed", t);
        }
    }

    // ---- 广播 ----

    /** 本地技能播报确认语/问答时同步发一条 reply_final 给主页字幕框，避免无系统 TTS 时界面无反馈。 */
    static void emitReplyText(Context c, String text) {
        if (c == null || text == null || text.trim().length() == 0) {
            return;
        }
        try {
            JSONObject j = new JSONObject();
            j.put("type", "reply_final");
            j.put("text", text.trim());
            Intent i = new Intent(ACTION_EVENT).setPackage(c.getPackageName());
            i.putExtra(EXTRA_TYPE, "reply_final");
            i.putExtra(EXTRA_JSON, j.toString());
            c.getApplicationContext().sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    private void broadcastEvent(String type, String json, String cmd) {
        try {
            Intent i = new Intent(ACTION_EVENT).setPackage(getPackageName());
            i.putExtra(EXTRA_TYPE, type);
            i.putExtra(EXTRA_JSON, json == null ? "{}" : json);
            if (cmd != null) {
                i.putExtra(EXTRA_CMD, cmd);
            }
            sendBroadcast(i);
        } catch (Throwable t) {
            // 广播队列溢出或应用被冻结
            Logs.w(TAG, "broadcast event failed", t);
        }
    }

    private void broadcastError(String code, String msg) {
        try {
            JSONObject j = new JSONObject();
            j.put("type", "error");
            j.put("code", code == null ? "unknown" : code);
            j.put("msg", msg == null ? "" : msg);
            broadcastEvent("error", j.toString(), null);
        } catch (Throwable t) {
            Logs.w(TAG, "broadcast error failed", t);
        }
    }

    // ---- 前台通知 / 唤醒锁 ----

    /** 进前台；失败返回 false（Android 12+ 后台启动受限时会发生）。 */
    private boolean enterForeground() {
        try {
            Notification n = micMuted
                    ? Notifier.buildMuted(this, "音乐、闹钟与天气继续运行")
                    : Notifier.build(this, "正在聆听…");
            if (Build.VERSION.SDK_INT >= 34) {
                // Android 14 要求显式声明前台类型：基础是麦克风；用户打开 AI 拍照且有相机权限时追加 camera
                boolean withCamera = Prefs.getBool(this, "xiaozhi.allowPhoto", false)
                        && Perms.hasCamera(this);
                if (withCamera) {
                    try {
                        Api29.startWithCamera(this, n);
                    } catch (Throwable t) {
                        // 后台启动时系统可能拒绝 CAMERA 类型；退回纯麦克风前台，保证聆听服务存活
                        Logs.w(TAG, "camera foreground type rejected, fallback to microphone", t);
                        Api29.startWithType(this, n);
                    }
                } else {
                    Api29.startWithType(this, n);
                }
            } else {
                // 29~33 与更早版本用两参版本即可（类型由 manifest 声明）
                startForeground(Notifier.ID_LISTEN, n);
            }
            return true;
        } catch (Throwable t) {
            // 后台启动前台服务被拒 / 通知权限被永久关闭（部分 ROM 会抛）
            Logs.w(TAG, "startForeground failed", t);
            return false;
        }
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return;
            }
            PowerManager.WakeLock w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xiaozhi:listen");
            w.setReferenceCounted(false);
            w.acquire();
            wake = w;
        } catch (Throwable t) {
            // 没有 WAKE_LOCK 权限（ROM 裁剪）或系统拒绝
            Logs.w(TAG, "wake lock failed", t);
        }
    }

    private void releaseWakeLock() {
        PowerManager.WakeLock w = wake;
        wake = null;
        if (w == null) {
            return;
        }
        try {
            if (w.isHeld()) {
                w.release();
            }
        } catch (Throwable ignored) {
            // 已被系统自动释放
        }
    }

    /** API 26+ 的 startForegroundService（隔离在内部类，避免旧 Dalvik 校验失败）。 */
    private static final class Api26 {
        static void startForegroundService(Context c, Intent i) {
            c.startForegroundService(i);
        }
    }

    /** API 29+ 的三参 startForeground（34+ 才真正需要）。 */
    private static final class Api29 {
        static void startWithType(SpeakerService s, Notification n) {
            s.startForeground(Notifier.ID_LISTEN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        }

        /** 麦克风 + 相机：仅在用户开启 AI 拍照且已授予 CAMERA 权限时使用。 */
        static void startWithCamera(SpeakerService s, Notification n) {
            s.startForeground(Notifier.ID_LISTEN, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        }
    }
}
