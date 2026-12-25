package com.tangbao.remote;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/** 在手机上用 AudioRecord 录制 16kHz 单声道 PCM16，录完直接发给音箱识别。 */
public final class AudioRecorder {

    public interface LevelListener {
        void onLevel(long elapsedMs, double peakAmplitude);
    }

    public static final int SAMPLE_RATE = 16000;
    private static final int MAX_DURATION_MS = 45_000;

    private final LevelListener listener;
    private AudioRecord record;
    private Thread thread;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private long startedAtMs;

    public AudioRecorder(LevelListener listener) {
        this.listener = listener;
    }

    public boolean isRunning() {
        return running.get();
    }

    public long elapsedMs() {
        return running.get() ? (System.currentTimeMillis() - startedAtMs) : 0L;
    }

    /** 需要在持有 RECORD_AUDIO 权限时调用。 */
    public synchronized boolean start() {
        if (running.get()) return false;
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 2, 4096);
        try {
            AudioRecord ar = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                ar.release();
                return false;
            }
            record = ar;
            out.reset();
            startedAtMs = System.currentTimeMillis();
            ar.startRecording();
            running.set(true);
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[3200]; // 100ms 一帧
                    while (running.get()) {
                        int n = ar.read(buf, 0, buf.length);
                        if (n > 0) {
                            synchronized (out) {
                                out.write(buf, 0, n);
                            }
                            if (System.currentTimeMillis() - startedAtMs > MAX_DURATION_MS) {
                                running.set(false);
                                break;
                            }
                            double peak = 0;
                            for (int i = 0; i + 1 < n; i += 8) {
                                short s = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                                peak = Math.max(peak, Math.abs(s) / 32768.0);
                            }
                            final double p = peak;
                            if (listener != null) {
                                try { listener.onLevel(elapsedMs(), p); } catch (Throwable ignored) {}
                            }
                        }
                    }
                }
            }, "remote-audio-rec");
            thread.start();
            return true;
        } catch (Throwable t) {
            running.set(false);
            stopInternal();
            return false;
        }
    }

    /** 停止录音并返回完整 PCM 字节（不发送则由调用方丢弃）。 */
    public byte[] stopAndGetPcm() {
        running.set(false);
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            try { t.join(350); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        byte[] data;
        synchronized (out) {
            data = out.toByteArray();
        }
        stopInternal();
        return data;
    }

    public void cancel() {
        running.set(false);
        synchronized (out) {
            out.reset();
        }
        stopInternal();
    }

    private synchronized void stopInternal() {
        AudioRecord ar = record;
        record = null;
        if (ar != null) {
            try { ar.stop(); } catch (Throwable ignored) {}
            try { ar.release(); } catch (Throwable ignored) {}
        }
    }
}
