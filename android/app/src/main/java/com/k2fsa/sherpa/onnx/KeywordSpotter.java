package com.k2fsa.sherpa.onnx;

import android.content.res.AssetManager;

/**
 * Kotlin: {@code class KeywordSpotter}（sherpa-onnx 离线唤醒词检测）。
 *
 * <p>用法：加载一次 → {@link #createStream(String)} 得到一条常驻流 →
 * 每 20 ms 喂一帧 16 kHz PCM → {@link #isReady} 为真时 {@link #decode} →
 * {@link #getResult} 拿到命中的唤醒词，然后 {@link #reset} 继续听。
 */
public class KeywordSpotter {

    private long ptr;
    public final KeywordSpotterConfig config;

    public KeywordSpotter(KeywordSpotterConfig config) {
        this(null, config);
    }

    public KeywordSpotter(AssetManager assetManager, KeywordSpotterConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config is null");
        }
        if (!SherpaNative.load()) {
            throw new IllegalStateException("sherpa-onnx 原生库不可用：" + SherpaNative.lastError());
        }
        this.config = config;
        long p = assetManager != null ? newFromAsset(assetManager, config) : newFromFile(config);
        if (p == 0L) {
            throw new IllegalStateException("Invalid KeywordSpotterConfig：native 创建失败");
        }
        this.ptr = p;
    }

    public OnlineStream createStream() {
        return createStream("");
    }

    public OnlineStream createStream(String keywords) {
        return new OnlineStream(createStream(ptr, keywords == null ? "" : keywords));
    }

    public boolean isReady(OnlineStream stream) {
        return ptr != 0L && stream != null && stream.ptr != 0L && isReady(ptr, stream.ptr);
    }

    public void decode(OnlineStream stream) {
        if (ptr != 0L && stream != null && stream.ptr != 0L) {
            decode(ptr, stream.ptr);
        }
    }

    public void reset(OnlineStream stream) {
        if (ptr != 0L && stream != null && stream.ptr != 0L) {
            reset(ptr, stream.ptr);
        }
    }

    public KeywordSpotterResult getResult(OnlineStream stream) {
        if (ptr == 0L || stream == null || stream.ptr == 0L) {
            return new KeywordSpotterResult("", new String[0], new float[0]);
        }
        return getResult(ptr, stream.ptr);
    }

    public synchronized void release() {
        long p = ptr;
        ptr = 0L;
        if (p != 0L) {
            delete(p);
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

    private native long newFromAsset(AssetManager assetManager, KeywordSpotterConfig config);

    private native long newFromFile(KeywordSpotterConfig config);

    private native long createStream(long ptr, String keywords);

    private native boolean isReady(long ptr, long streamPtr);

    private native void decode(long ptr, long streamPtr);

    private native void reset(long ptr, long streamPtr);

    private native KeywordSpotterResult getResult(long ptr, long streamPtr);

    private native void delete(long ptr);
}
