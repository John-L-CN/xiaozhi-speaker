package com.tangbao.speaker.service;

import android.content.Context;
import android.os.Build;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.util.Logs;

import org.json.JSONObject;

import java.io.File;

/**
 * 端侧（离线）中文语音识别引擎：sherpa-onnx 的单例门面。
 *
 * <p>定位：麦克风录完一句话 → {@link #recognize(short[], int)} 在本机转成文字 →
 * 文字交给端侧直连模型（云端只负责 LLM + TTS）。音频不出设备。
 *
 * <p>线程模型：
 * <ul>
 *   <li>{@link #init(Context)} 自己起一条 {@code xz-asr-init} 线程加载模型（100~300 ms），
 *       调用方可以是主线程；</li>
 *   <li>{@link #recognize} 只允许在识别线程（{@code SpeakerService} 的 {@code xz-asr}）
 *       串行调用，内部再加一把锁兜底。</li>
 * </ul>
 *
 * <p>降级：API &lt; 21、JNI 库加载失败（{@link UnsatisfiedLinkError}）、模型文件缺失时
 * 一律静默返回 {@code isReady()==false}，并只把状态变化上报给核心一次
 * {@code {"cmd":"asr_ready","ready":false,"reason":"…"}}，由 Rust 决定回落云端识别。
 */
public final class LocalAsr {

    private static final String TAG = "XZLocalAsr";

    /** sherpa-onnx 的 JNI 只在这套 SDK 上验证过（.so 由 NDK r2x 构建）。 */
    private static final int MIN_SDK = 21;

    /** 单次识别的音频上限：30 s @16 kHz。超过就截断，避免低端机卡死。 */
    private static final int MAX_SAMPLES = 60 * 16000;

    private static final LocalAsr INSTANCE = new LocalAsr();

    public static LocalAsr get() {
        return INSTANCE;
    }

    private final Object lock = new Object();

    private volatile Context app;
    private volatile boolean initing;
    private volatile boolean inited;
    private volatile boolean ready;
    private volatile String reason = "尚未初始化";
    private volatile OfflineRecognizer recognizer;

    /** 上一次上报给核心的就绪值（-1 = 还没报过），用于「只上报状态变化」。 */
    private volatile int reported = -1;
    /** 上一次上报的原因（原因变了才重报，避免同一失败刷屏）。 */
    private volatile String reportedReason = "";

    private LocalAsr() {
    }

    /** 引擎是否可用（模型已加载 + native 库在）。 */
    public boolean isReady() {
        return ready && recognizer != null;
    }

    /** 不可用原因（可用时为空串）；UI 直接展示。 */
    public String reason() {
        return reason == null ? "" : reason;
    }

    /** 当前使用的模型目录名（UI/日志用）。 */
    public String modelName() {
        return AsrModelManager.MODEL_NAME;
    }

    /**
     * 在后台线程加载端侧引擎（幂等）。
     *
     * <p>加载完会调 {@link CoreBridge#request(String)} 上报
     * {@code asr_ready}（可用 = true，不可用 = false + reason）。
     */
    public void init(Context ctx) {
        if (ctx == null) {
            return;
        }
        app = ctx.getApplicationContext();
        synchronized (lock) {
            if (initing || inited) {
                return;
            }
            initing = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                load();
            }
        }, "xz-asr-init");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 丢掉当前引擎（模型被删/被换、或服务销毁时调用），下次 {@link #init} 重新加载。
     */
    public void release() {
        synchronized (lock) {
            inited = false;
            initing = false;
            ready = false;
            reason = "尚未初始化";
        }
        OfflineRecognizer r = recognizer;
        recognizer = null;
        if (r != null) {
            try {
                r.release();
            } catch (Throwable t) {
                Logs.w(TAG, "recognizer release failed", t);
            }
        }
    }

    /** 模型刚下载完 / 刚被删除：释放引擎并（可选）立即重新加载。 */
    public void invalidate(boolean reinit) {
        release();
        Context c = app;
        if (reinit && c != null) {
            init(c);
        } else {
            // 引擎没了也要让核心知道：之后一句话应当走云端
            report(false, "端侧模型已删除");
        }
    }

    /**
     * 把一整段 16 kHz 单声道 PCM 转成文字。
     *
     * @param pcm        16-bit 定点采样（麦克风原始数据）
     * @param sampleRate 实际采样率（sherpa 内部会重采样到模型要求的 16 kHz）
     * @return 识别文本（可能为空串）；引擎不可用时返回 {@code null}
     */
    public String recognize(short[] pcm, int sampleRate) {
        if (pcm == null || pcm.length == 0) {
            return "";
        }
        OfflineRecognizer rec = recognizer;
        if (rec == null || !ready) {
            return null;
        }
        int n = Math.min(pcm.length, MAX_SAMPLES);
        int rate = sampleRate > 0 ? sampleRate : 16000;
        // short → float，sherpa 的 acceptWaveform 要 [-1, 1] 的浮点
        float[] samples = new float[n];
        for (int i = 0; i < n; i++) {
            samples[i] = pcm[i] / 32768f;
        }
        OfflineStream stream = null;
        synchronized (lock) {
            try {
                stream = rec.createStream();
                stream.acceptWaveform(samples, rate);
                rec.decode(stream);
                OfflineRecognizerResult r = rec.getResult(stream);
                String text = r == null || r.text == null ? "" : r.text;
                return text.trim();
            } catch (Throwable t) {
                // 识别期异常（内存不足/模型被删/指针失效）→ 标记不可用，由调用方回落云端
                Logs.e(TAG, "recognize failed", t);
                setUnavailable("识别失败：" + t.getClass().getSimpleName());
                return null;
            } finally {
                if (stream != null) {
                    try {
                        stream.release();
                    } catch (Throwable ignored) {
                        // native 已卸载
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 加载

    private void load() {
        boolean ok;
        String why;
        OfflineRecognizer built = null;
        try {
            if (Build.VERSION.SDK_INT < MIN_SDK) {
                throw new IllegalStateException("sdk");
            }
            Context c = app;
            File dir = AsrModelManager.get(c).dir();
            File encoder = new File(dir, AsrModelManager.FILE_ENCODER);
            File decoder = new File(dir, AsrModelManager.FILE_DECODER);
            File joiner = new File(dir, AsrModelManager.FILE_JOINER);
            File tokens = new File(dir, AsrModelManager.FILE_TOKENS);
            if (!encoder.isFile() || !decoder.isFile() || !joiner.isFile() || !tokens.isFile()) {
                throw new IllegalStateException("nomodel");
            }
            // JNI 库在 OfflineRecognizer/OfflineStream 的静态块里 loadLibrary：
            // 类初始化失败会抛 ExceptionInInitializerError，一并当「引擎不可用」处理
            OfflineRecognizerConfig config = buildConfig(encoder, decoder, joiner, tokens);
            built = new OfflineRecognizer(config);
            ok = true;
            why = "";
        } catch (Throwable t) {
            ok = false;
            why = describe(t);
            Logs.w(TAG, "local asr unavailable: " + why, t);
        }

        synchronized (lock) {
            initing = false;
            inited = true;
            if (ok) {
                recognizer = built;
                ready = true;
                reason = "";
                Logs.i(TAG, "local asr ready, model=" + AsrModelManager.MODEL_NAME);
            } else {
                if (built != null) {
                    try {
                        built.release();
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
                recognizer = null;
                ready = false;
                reason = why;
            }
        }
        report(ready, reason);
    }

    private static OfflineRecognizerConfig buildConfig(File encoder, File decoder, File joiner,
                                                       File tokens) {
        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.featConfig = new FeatureConfig(16000, 80);
        config.modelConfig = new OfflineModelConfig();
        config.modelConfig.transducer = new OfflineTransducerModelConfig(
                encoder.getAbsolutePath(), decoder.getAbsolutePath(), joiner.getAbsolutePath());
        config.modelConfig.tokens = tokens.getAbsolutePath();
        config.modelConfig.numThreads = threads();
        config.modelConfig.provider = "cpu";
        config.modelConfig.debug = false;
        // 贪心解码：低端机最快，中文短句够用；要更准可换 modified_beam_search
        config.decodingMethod = "greedy_search";
        config.maxActivePaths = 4;
        return config;
    }

    /** 两个线程：一颗大核 + 一颗小核，兼顾速度与发热（老机器 JNI 内部会自己 clamp）。 */
    private static int threads() {
        int cores = Runtime.getRuntime().availableProcessors();
        if (cores >= 8) {
            return 2;
        }
        return cores >= 4 ? 2 : 1;
    }

    private void setUnavailable(String why) {
        synchronized (lock) {
            ready = false;
            reason = why;
        }
        report(false, why);
    }

    /** 把「端侧引擎是否可用」告诉核心（只在状态变化时发一次）。 */
    private void report(boolean isReady, String why) {
        String r = why == null ? "" : why;
        // 同一状态（可用 / 同一原因的不可用）只上报一次，别刷屏
        if (reported == (isReady ? 1 : 0) && r.equals(reportedReason)) {
            return;
        }
        reported = isReady ? 1 : 0;
        reportedReason = r;
        try {
            JSONObject j = new JSONObject();
            j.put("cmd", "asr_ready");
            j.put("ready", isReady);
            j.put("reason", r);
            CoreBridge.request(j.toString());
        } catch (Throwable t) {
            Logs.w(TAG, "report asr_ready failed", t);
            reported = -1;
        }
    }

    /** 把异常翻译成给用户看的一句话（不抛栈，别把 UI 搞崩）。 */
    private static String describe(Throwable t) {
        if (t instanceof IllegalStateException) {
            String m = t.getMessage();
            if ("sdk".equals(m)) {
                return "系统版本过低（端侧识别需要 Android 5.0 及以上）";
            }
            if ("nomodel".equals(m)) {
                return "端侧模型未安装";
            }
            if ("jni".equals(m)) {
                return "端侧引擎不可用（sherpa-onnx JNI 库加载失败）";
            }
        }
        if (t instanceof UnsatisfiedLinkError || t instanceof ExceptionInInitializerError
                || t instanceof NoClassDefFoundError) {
            return "端侧引擎不可用（sherpa-onnx JNI 库加载失败）";
        }
        if (t instanceof OutOfMemoryError) {
            return "内存不足，无法加载端侧模型";
        }
        String m = t.getMessage();
        return "端侧引擎加载失败" + (m == null || m.length() == 0 ? "" : "：" + m);
    }
}
