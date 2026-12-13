package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code class OnlineStream}（流式解码的一条流）。 */
public class OnlineStream {

    public long ptr;

    public OnlineStream(long ptr) {
        if (ptr == 0L) {
            throw new IllegalArgumentException("Failed to create native OnlineStream");
        }
        this.ptr = ptr;
    }

    public void acceptWaveform(float[] samples, int sampleRate) {
        if (ptr != 0L) {
            acceptWaveform(ptr, samples, sampleRate);
        }
    }

    public void inputFinished() {
        if (ptr != 0L) {
            inputFinished(ptr);
        }
    }

    public void setOption(String key, String value) {
        if (ptr != 0L) {
            setOption(ptr, key, value);
        }
    }

    public String getOption(String key) {
        return ptr != 0L ? getOption(ptr, key) : "";
    }

    public void release() {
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

    private native void acceptWaveform(long ptr, float[] samples, int sampleRate);

    private native void inputFinished(long ptr);

    private native void setOption(long ptr, String key, String value);

    private native String getOption(long ptr, String key);

    private native void delete(long ptr);
}
