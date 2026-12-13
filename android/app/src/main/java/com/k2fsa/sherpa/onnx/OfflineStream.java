package com.k2fsa.sherpa.onnx;

import android.util.Log;

/**
 * Kotlin: {@code class OfflineStream(var ptr: Long)}。
 *
 * <p>一条待识别音频流：喂完 PCM 交给 {@link OfflineRecognizer#decode}，再取结果。
 * native 方法名（acceptWaveform/setOption/getOption/hasOption/delete）与
 * {@code Java_com_k2fsa_sherpa_onnx_OfflineStream_*} 一一对应。
 */
public class OfflineStream {

    private static final String TAG = "SherpaStream";

    public long ptr;

    public OfflineStream(long ptr) {
        if (ptr == 0L) {
            throw new IllegalArgumentException("Failed to create native OfflineStream");
        }
        this.ptr = ptr;
    }

    public void acceptWaveform(float[] samples, int sampleRate) {
        if (ptr == 0L) {
            return;
        }
        acceptWaveform(ptr, samples, sampleRate);
    }

    public void setOption(String key, String value) {
        if (ptr == 0L) {
            return;
        }
        setOption(ptr, key, value);
    }

    public String getOption(String key) {
        if (ptr == 0L) {
            return "";
        }
        String v = getOption(ptr, key);
        return v == null ? "" : v;
    }

    public boolean hasOption(String key) {
        if (ptr == 0L) {
            return false;
        }
        return hasOption(ptr, key);
    }

    /** 释放 native 内存（幂等）。 */
    public void release() {
        long p = ptr;
        ptr = 0L;
        if (p != 0L) {
            try {
                delete(p);
            } catch (Throwable t) {
                // native 库已卸载 / 进程退出中：忽略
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

    private native void acceptWaveform(long ptr, float[] samples, int sampleRate);

    private native void setOption(long ptr, String key, String value);

    private native String getOption(long ptr, String key);

    private native boolean hasOption(long ptr, String key);

    private native void delete(long ptr);

    static {
        // Kotlin 里是 companion object 的 init。这里 try/catch：类初始化抛异常会连累调用方，
        // 而端侧引擎「加载不了」属于预期情况（API<21 / 缺本 ABI 的 .so），要静默降级
        try {
            System.loadLibrary("sherpa-onnx-jni");
        } catch (Throwable t) {
            Log.e(TAG, "loadLibrary(sherpa-onnx-jni) failed", t);
        }
    }
}
