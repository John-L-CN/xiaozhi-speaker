package com.k2fsa.sherpa.onnx;

import android.content.res.AssetManager;
import android.util.Log;

/**
 * Kotlin: {@code class OfflineRecognizer} 的 Java 转写（sherpa-onnx v2.0.4）。
 *
 * <p>类名 / 包名 / 方法名是硬契约：随包发布的 {@code libsherpa-onnx-jni.so} 里的符号是
 * {@code Java_com_k2fsa_sherpa_onnx_OfflineRecognizer_*}，改一个字母就链接不上。
 *
 * <p>用法（端侧离线识别整段话）：
 * <pre>
 *   OfflineRecognizer r = new OfflineRecognizer(config);
 *   OfflineStream s = r.createStream();
 *   s.acceptWaveform(pcmFloat, 16000);   // 一次性喂完整段
 *   r.decode(s);
 *   String text = r.getResult(s).text;
 *   s.release();
 * </pre>
 *
 * <p>线程：native 侧不是线程安全的，同一个实例的 decode 必须串行（调用方加锁）。
 */
public class OfflineRecognizer {

    private static final String TAG = "SherpaRec";

    private long ptr;
    /** 与 Kotlin 的 {@code val config} 对齐（setConfig 后应自行替换引用）。 */
    public OfflineRecognizerConfig config;

    public OfflineRecognizer(OfflineRecognizerConfig config) {
        this(null, config);
    }

    public OfflineRecognizer(AssetManager assetManager, OfflineRecognizerConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config is null");
        }
        if (!LIB_LOADED) {
            // JNI 库没起来（API 太低 / 缺本 ABI 的 .so / 解压失败）→ 交给调用方静默降级
            throw new IllegalStateException("jni");
        }
        this.config = config;
        long p = assetManager != null ? newFromAsset(assetManager, config) : newFromFile(config);
        if (p == 0L) {
            throw new IllegalStateException(
                    "Invalid OfflineRecognizerConfig: failed to create native OfflineRecognizer");
        }
        this.ptr = p;
    }

    public synchronized boolean isReleased() {
        return ptr == 0L;
    }

    public OfflineStream createStream() {
        return new OfflineStream(createStream(ptr));
    }

    public OfflineStream createStream(String hotwords) {
        return new OfflineStream(createStreamWithHotwords(ptr, hotwords));
    }

    public void decode(OfflineStream stream) {
        if (stream == null) {
            return;
        }
        decode(ptr, stream.ptr);
    }

    public void decodeStreams(OfflineStream[] streams) {
        if (streams == null || streams.length == 0) {
            return;
        }
        long[] ptrs = new long[streams.length];
        for (int i = 0; i < streams.length; i++) {
            ptrs[i] = streams[i] == null ? 0L : streams[i].ptr;
        }
        decodeStreams(ptr, ptrs);
    }

    public OfflineRecognizerResult getResult(OfflineStream stream) {
        if (stream == null || stream.ptr == 0L) {
            return null;
        }
        return getResult(stream.ptr);
    }

    public void setConfig(OfflineRecognizerConfig config) {
        if (config == null || ptr == 0L) {
            return;
        }
        this.config = config;
        setConfig(ptr, config);
    }

    /** 释放 native 内存（幂等；进程被系统杀掉时 finalize 也会兜一次）。 */
    public synchronized void release() {
        long p = ptr;
        ptr = 0L;
        if (p != 0L) {
            try {
                delete(p);
            } catch (Throwable t) {
                Log.w(TAG, "delete failed", t);
            }
        }
    }

    @Override
    protected void finalize() throws Throwable {
        try {
            release();
        } finally {
            super.finalize();
        }
    }

    // ---- native（签名与 Kotlin 的 external fun 一一对应）----

    private native long newFromAsset(AssetManager assetManager, OfflineRecognizerConfig config);

    private native long newFromFile(OfflineRecognizerConfig config);

    private native void delete(long ptr);

    private native long createStream(long ptr);

    private native long createStreamWithHotwords(long ptr, String hotwords);

    private native void setConfig(long ptr, OfflineRecognizerConfig config);

    private native void decode(long ptr, long streamPtr);

    private native void decodeStreams(long ptr, long[] streamPtrs);

    private native OfflineRecognizerResult getResult(long streamPtr);

    /** 仅 QNN 后端用；CPU 推理不会调用。 */
    public static native void prependAdspLibraryPath(String newPath);

    /** JNI 库是否加载成功（API 19 兼容：loadLibrary 必须 try/catch，不能让它抛到类初始化之外）。 */
    public static final boolean LIB_LOADED;

    static {
        // Kotlin: companion object { init { System.loadLibrary("sherpa-onnx-jni") } }
        boolean ok = false;
        try {
            System.loadLibrary("sherpa-onnx-jni");
            ok = true;
        } catch (Throwable t) {
            Log.e(TAG, "loadLibrary(sherpa-onnx-jni) failed", t);
        }
        LIB_LOADED = ok;
    }
}
