package com.tangbao.speaker.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.tangbao.speaker.service.LxScriptEngine;
import com.tangbao.speaker.service.SpeakerCamera;
import com.tangbao.speaker.util.Logs;

import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Rust 核心（libtangbao_core.so）的 Java 门面。
 *
 * <p>职责边界：Java 只负责「采集 / 播放 / UI / 调度」，所有语音判断
 * （唤醒、VAD、打断仲裁、对话状态机、ASR/LLM/TTS 编排）都在 Rust 里。
 *
 * <p>线程模型：
 * <ul>
 *   <li>采集线程调用 {@link #pushPcm(short[], int)}（高频，无锁路径）；</li>
 *   <li>{@link #startEventPump()} 起一条轮询线程，把 Rust 事件派发到主线程；</li>
 *   <li>播放线程调用 {@link #readTtsPcm(byte[])} 拉取云端 TTS 的 PCM。</li>
 * </ul>
 */
public final class CoreBridge {

    private static final String TAG = "XZCore";
    private static final CoreBridge INSTANCE = new CoreBridge();

    public static CoreBridge get() {
        return INSTANCE;
    }

    static {
        try {
            System.loadLibrary("tangbao_core");
        } catch (Throwable t) {
            Logs.e(TAG, "loadLibrary failed", t);
        }
    }

    /** 事件回调（主线程）。 */
    public interface Listener {
        /** 任意事件；type 为事件类型（state/wake/asr_final/…），json 为完整对象。 */
        void onEvent(String type, JSONObject json);
    }

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean pumping = new AtomicBoolean(false);
    private volatile boolean inited = false;
    private volatile Context appCtx;
    private Thread pumpThread;

    private CoreBridge() {
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public int listenerCount() {
        return listeners.size();
    }

    /** 供 Rust 核心在工具线程同步调用本机高级能力（Shizuku 门控在 Java 侧复核）。 */
    public String privilegedBridge(String op, String value) {
        Context c = appCtx;
        if (c == null) {
            return "{\"ok\":false,\"error\":\"应用上下文未就绪\"}";
        }
        return com.tangbao.speaker.shizuku.ShizukuOps.get(c).bridge(op, value);
    }

    /** 初始化（幂等）。filesDir 用于存放唤醒词模板。 */
    public synchronized boolean init(Context ctx, String configJson) {
        if (ctx != null && appCtx == null) {
            appCtx = ctx.getApplicationContext();
        }
        if (inited) {
            setConfig(configJson);
            return true;
        }
        boolean ok = false;
        try {
            // 核心读节假日缓存前，先把 APK 内置的近三年数据播种到 files/holidays，
            // 这样「法定工作日」闹钟断网也能跳过春节/国庆。
            com.tangbao.speaker.data.HolidaySeed.ensure(ctx);
            com.tangbao.speaker.util.BootTrace.mark(ctx, "core:nativeInit.before");
            ok = nativeInit(ctx.getFilesDir().getAbsolutePath(), configJson);
            com.tangbao.speaker.util.BootTrace.mark(ctx, "core:nativeInit.after");
        } catch (Throwable t) {
            Logs.e(TAG, "nativeInit failed", t);
        }
        inited = ok;
        return ok;
    }

    /** 应用内任意位置拿到「已初始化」的核心（幂等，代价只有一次 JNI 调用）。 */
    public boolean ensureInit(Context ctx) {
        if (inited) {
            return true;
        }
        return init(ctx, com.tangbao.speaker.data.Prefs.configJson(ctx));
    }

    public boolean isInited() {
        return inited;
    }

    public void startEventPump() {
        if (!pumping.compareAndSet(false, true)) {
            return;
        }
        pumpThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (pumping.get()) {
                    String raw = null;
                    try {
                        raw = pollEvent();
                    } catch (Throwable t) {
                        Logs.e(TAG, "pollEvent failed", t);
                    }
                    if (raw == null || raw.length() == 0) {
                        try {
                            Thread.sleep(16);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        continue;
                    }
                    final JSONObject json;
                    try {
                        json = new JSONObject(raw);
                    } catch (Exception e) {
                        continue;
                    }
                    final String type = json.optString("type", "");
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            for (Listener l : listeners) {
                                try {
                                    l.onEvent(type, json);
                                } catch (Throwable t) {
                                    Logs.e(TAG, "listener crash", t);
                                }
                            }
                        }
                    });
                }
            }
        }, "xz-event-pump");
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    public void stopEventPump() {
        pumping.set(false);
        Thread t = pumpThread;
        if (t != null) {
            t.interrupt();
            pumpThread = null;
        }
    }

    public static String configPath(Context ctx) {
        return new File(ctx.getFilesDir(), "config.json").getAbsolutePath();
    }

    // ---- native ----
    public native boolean nativeInit(String filesDir, String configJson);

    public native boolean nativeStart();

    public native void nativeStop();

    public native void nativePushPcm(short[] buf, int len);

    /** 原地动态增益处理并立即送入 Rust 语音流水线。 */
    public native void nativeProcessAndPushPcm(short[] buf, int len);

    /** 同步动态增益开关 / 冻结 / 清零增益请求。 */
    public native void nativeSetMicGainState(boolean dynamicsOn, boolean frozen, boolean resetGain);

    public native void nativeSetConfig(String json);

    public native String nativeRequest(String json);

    public native String nativePollEvent();

    /** 端侧 ASR：把这一轮录音取走（16k 单声道 i16），返回实际采样数。 */
    public static int takeUtterance(short[] dst) {
        try {
            return INSTANCE.nativeTakeUtterance(dst);
        } catch (Throwable t) {
            return 0;
        }
    }

    public native int nativeTakeUtterance(short[] dst);

    public native int nativeTtsPcmRead(byte[] dst);

    public native int nativeTtsPcmAvailable();

    public native void nativeTtsPcmClear();

    public native void nativeNotifyPlayback(boolean playing);

    // ---- 便捷包装 ----

    public boolean start() {
        if (!inited) {
            return false;
        }
        try {
            return nativeStart();
        } catch (Throwable t) {
            Logs.e(TAG, "start failed", t);
            return false;
        }
    }

    public void stop() {
        try {
            nativeStop();
        } catch (Throwable ignored) {
        }
    }

    public void pushPcm(short[] buf, int len) {
        if (!inited) {
            return;
        }
        try {
            nativePushPcm(buf, len);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 采集线程专用：Rust 原地应用动态增益并写回 buf，随后同一调用把处理后的帧送入
     * VAD/EchoGate/KWS/录音缓冲；返回后 Java 的 KWS 直接吃同一份处理结果。
     */
    public void processAndPushPcm(short[] buf, int len) {
        if (!inited) {
            return;
        }
        try {
            nativeProcessAndPushPcm(buf, len);
        } catch (Throwable ignored) {
        }
    }

    /** 播报/音乐播放状态变化时同步动态增益的开关、冻结与清零。 */
    public void setMicGainState(boolean dynamicsOn, boolean frozen, boolean resetGain) {
        if (!inited) {
            return;
        }
        try {
            nativeSetMicGainState(dynamicsOn, frozen, resetGain);
        } catch (Throwable ignored) {
        }
    }

    public void setConfig(String json) {
        if (!inited) {
            return;
        }
        try {
            nativeSetConfig(json);
        } catch (Throwable ignored) {
        }
    }

    /** 静态便捷入口（UI 层常用）：等价于 {@code get().requestSync(json)}。 */
    public static String request(String json) {
        return INSTANCE.requestSync(json);
    }

    /** 同步命令：入参出参都是 JSON 字符串。 */
    public String requestSync(String json) {
        if (!inited) {
            return "{\"ok\":false,\"msg\":\"core not inited\"}";
        }
        try {
            String r = nativeRequest(json);
            return r == null ? "{}" : r;
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"native error\"}";
        }
    }

    private String pollEvent() {
        return nativePollEvent();
    }

    public int readTtsPcm(byte[] dst) {
        try {
            return nativeTtsPcmRead(dst);
        } catch (Throwable t) {
            return 0;
        }
    }

    public int ttsAvailable() {
        try {
            return nativeTtsPcmAvailable();
        } catch (Throwable t) {
            return 0;
        }
    }

    public void clearTtsPcm() {
        try {
            nativeTtsPcmClear();
        } catch (Throwable ignored) {
        }
    }

    public void notifyPlayback(boolean playing) {
        try {
            nativeNotifyPlayback(playing);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Rust JNI 回调：通过内置 WebView JS 引擎执行洛雪自定义 `.js` 音源脚本获取播放直链。
     * 方法签名与 {@code jni_api.rs} 中的 JNI 调用严格一致，不可更名。
     */
    /**
     * 供 Rust 通过缓存的 **实例**（GlobalRef）调用的取流入口。
     *
     * <p>为什么不用静态方法：Rust 取流跑在自己 attach 的原生线程上，那里 JNI 的
     * `FindClass` 用的是 boot classloader，找不到 APK 里的类（真机日志：
     * `ClassNotFoundException: com.tangbao.speaker.core.CoreBridge`）。
     * 实例方法走 `GetObjectClass + GetMethodID`，不需要类加载器查找，永远可用。
     */
    /**
     * Rust JNI 回调：拍一张照片，返回 {@code {"ok":true,"jpeg":"<base64>"}} 或错误 JSON。
     * 方法签名与 {@code jni_api.rs} 的 {@code jni_capture_photo} 严格一致，不可更名。
     */
    public String captureCameraPhoto(int cameraIndex) {
        Context ctx = INSTANCE.appCtx;
        if (ctx == null) {
            return "{\"ok\":false,\"error\":\"应用尚未初始化\"}";
        }
        return SpeakerCamera.capture(ctx, cameraIndex);
    }

    public String resolveLxScriptFromCore(
            String scriptFile,
            String source,
            String trackJson,
            String quality,
            int timeoutMs) {
        return resolveLxScript(scriptFile, source, trackJson, quality, timeoutMs);
    }

    public static String resolveLxScript(
            String scriptFile,
            String source,
            String trackJson,
            String quality,
            int timeoutMs) {
        Context ctx = INSTANCE.appCtx;
        if (ctx == null) {
            return "{\"ok\":false,\"msg\":\"CoreBridge 尚未初始化\"}";
        }
        return LxScriptEngine.get(ctx).resolveSync(scriptFile, source, trackJson, quality, timeoutMs);
    }
}
