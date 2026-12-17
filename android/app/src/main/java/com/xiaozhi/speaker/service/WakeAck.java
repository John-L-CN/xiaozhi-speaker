package com.xiaozhi.speaker.service;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;

import com.xiaozhi.speaker.util.Logs;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 唤醒应答音：清晰的苹果风双音上行提示音（不再播报「我在」）。
 *
 * <p>整段 PCM 由代码合成并预加载（约 0.42s，16 kHz 单声道），走通知流（独立于媒体音量）
 * 并在任意界面/息屏状态播放。唤醒后先给采集线程下静默窗口，再播提示音，
 * 避免提示音被自己的 VAD/ASR 当成用户说话。
 */
public final class WakeAck {

    private static final String TAG = "XZWakeAck";
    private static final int SAMPLE_RATE = 16000;
    /** 提示音总时长（秒）：两个清脆的上行音，短促不拖沓。 */
    private static final float CHIME_SEC = 0.42f;
    /** 个别设备不支持 16k 输出时，线性插值到 44.1k 再试一次。 */
    private static final int FALLBACK_RATE = 44100;
    /** 资源缺失时的蜂鸣兜底时长（ToneGenerator 220ms + 余量）。 */
    private static final int FALLBACK_MS = 260;
    /** 最后一块 PCM 写完后，等播放器缓冲排空再释放音轨。 */
    private static final long DRAIN_MS = 320L;

    private static final WakeAck INSTANCE = new WakeAck();

    public static WakeAck get() {
        return INSTANCE;
    }

    private WakeAck() {
    }

    private final Object lock = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    /**
     * 流式写入线程：MODE_STREAM 的 write 会阻塞到缓冲有空位（约等于播放进度），
     * 不能放在主线程，否则会卡住 UI/事件派发。
     */
    private final ExecutorService writer = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xz-wake-ack");
            t.setDaemon(true);
            return t;
        }
    });

    private short[] pcm;
    private boolean loadTried;
    private AudioTrack track;
    private Runnable releaseTask;
    private int gen;

    /** 服务启动时预加载：唤醒提示音由代码合成，不依赖 assets。 */
    public void preload(Context c) {
        synchronized (lock) {
            if (loadTried) {
                return;
            }
            loadTried = true;
            try {
                pcm = buildChime();
            } catch (Throwable t) {
                Logs.w(TAG, "build wake chime failed", t);
                pcm = null;
            }
        }
    }

    /**
     * 合成苹果风双音上行提示音：E6 (1318.5Hz) → A6 (1760Hz)。
     * 每个音带二次/三次泛音与指数衰减包络，起音加 4ms 淡入避免爆音；整体归一到约 -4dBFS。
     */
    private static short[] buildChime() {
        final int total = Math.round(SAMPLE_RATE * CHIME_SEC);
        final float[] mix = new float[total];
        // 第一个音略短，第二个音承接并自然衰减
        addNote(mix, 0.0f, 0.13f, 1318.51f, 0.55f);
        addNote(mix, 0.105f, 0.30f, 1760.0f, 0.62f);
        float peak = 0.0001f;
        for (int i = 0; i < total; i++) {
            peak = Math.max(peak, Math.abs(mix[i]));
        }
        final float gain = 0.80f / peak;
        final short[] out = new short[total];
        for (int i = 0; i < total; i++) {
            float x = mix[i] * gain;
            if (x > 1f) x = 1f;
            if (x < -1f) x = -1f;
            out[i] = (short) Math.round(x * 32767f);
        }
        return out;
    }

    private static void addNote(float[] mix, float startSec, float durSec, float freq, float amp) {
        final int start = Math.round(startSec * SAMPLE_RATE);
        final int len = Math.round(durSec * SAMPLE_RATE);
        final int fade = Math.max(1, Math.round(SAMPLE_RATE * 0.004f));
        for (int i = 0; i < len && start + i < mix.length; i++) {
            float t = i / (float) SAMPLE_RATE;
            // 钟声感：基频 + 少量泛音
            float v = (float) (Math.sin(2 * Math.PI * freq * t)
                    + 0.22 * Math.sin(2 * Math.PI * freq * 2f * t)
                    + 0.08 * Math.sin(2 * Math.PI * freq * 3f * t));
            float env = (float) Math.exp(-t / (durSec * 0.32f));
            float attack = i < fade ? i / (float) fade : 1f;
            float tail = i > len - fade ? (len - i) / (float) fade : 1f;
            mix[start + i] += v * env * attack * Math.min(1f, tail) * amp;
        }
    }

    /** 这段应答音会占用声音的时长（毫秒）；用于决定麦克风静默窗口。 */
    public int durationMs() {
        synchronized (lock) {
            return pcm != null ? (int) (pcm.length * 1000L / SAMPLE_RATE) : FALLBACK_MS;
        }
    }

    /** 播放唤醒应答音（异步，不阻塞调用线程）。资源/音频轨建不起来时退回更响的蜂鸣。 */
    public void play(Context c) {
        if (c != null) {
            preload(c);
        }
        final short[] data;
        synchronized (lock) {
            data = pcm;
        }
        if (data == null) {
            beep();
            return;
        }
        final int myGen;
        final AudioTrack t;
        final short[] out;
        final int sr;
        synchronized (lock) {
            releaseLocked();
            myGen = ++gen;
            int useSr = SAMPLE_RATE;
            AudioTrack built = buildStreamTrack(useSr);
            short[] samples = data;
            if (built == null) {
                useSr = FALLBACK_RATE;
                samples = resample(data, SAMPLE_RATE, FALLBACK_RATE);
                built = buildStreamTrack(useSr);
            }
            if (built == null) {
                Logs.w(TAG, "play wake ack failed",
                        new IllegalStateException("AudioTrack not initialized"));
                beep();
                return;
            }
            t = built;
            out = samples;
            sr = useSr;
            track = t;
            try {
                t.play();
            } catch (Throwable e) {
                Logs.w(TAG, "play wake ack failed", e);
                releaseTrackLocked();
                beep();
                return;
            }
        }
        Logs.i(TAG, "wake chime start sr=" + sr + " samples=" + out.length);
        try {
            writer.execute(new Runnable() {
                @Override
                public void run() {
                    int off = 0;
                    try {
                        while (off < out.length) {
                            synchronized (lock) {
                                if (gen != myGen) {
                                    return;
                                }
                            }
                            int n = Math.min(1024, out.length - off);
                            int wrote = t.write(out, off, n);
                            if (wrote <= 0) {
                                break;
                            }
                            off += wrote;
                        }
                    } catch (Throwable e) {
                        Logs.w(TAG, "wake ack write failed", e);
                    }
                    synchronized (lock) {
                        if (gen != myGen) {
                            return;
                        }
                        releaseTask = new Runnable() {
                            @Override
                            public void run() {
                                releaseIf(t);
                            }
                        };
                        handler.postDelayed(releaseTask, DRAIN_MS);
                    }
                }
            });
        } catch (Throwable e) {
            Logs.w(TAG, "play wake ack failed", e);
            synchronized (lock) {
                releaseIfLocked(t);
            }
            beep();
        }
    }

    /**
     * 用 MODE_STREAM 建轨：MODE_STATIC 在本机（Android 8.1 AWPlayer）上 getState() 直接是
     * STATE_UNINITIALIZED，导致「我在」每次都失败退回蜂鸣。MODE_STREAM 与 TTS/小智播放同一条
     * 已验证可用的路径。
     */
    private static AudioTrack buildStreamTrack(int sr) {
        AudioTrack t = null;
        try {
            int min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) {
                return null;
            }
            int bytes = Math.max(min * 2, 8192);
            // 用通知流：媒体流音量被用户调到 1/15 时（实测）提示音几乎听不见；
            // 通知流有独立音量（实测 12/15），作为唤醒反馈更可靠。
            t = new AudioTrack(AudioManager.STREAM_NOTIFICATION, sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bytes, AudioTrack.MODE_STREAM);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                try {
                    t.release();
                } catch (Throwable ignored) {
                }
                return null;
            }
            return t;
        } catch (Throwable e) {
            Logs.w(TAG, "new AudioTrack(" + sr + ") failed", e);
            if (t != null) {
                try {
                    t.release();
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    /** 线性插值重采样（仅用于 16k → 44.1k 兜底）。 */
    private static short[] resample(short[] src, int from, int to) {
        int n = Math.max(1, (int) ((long) src.length * to / from));
        short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            double pos = (double) i * from / to;
            int i0 = (int) pos;
            if (i0 >= src.length) {
                i0 = src.length - 1;
            }
            int i1 = Math.min(src.length - 1, i0 + 1);
            double frac = pos - i0;
            out[i] = (short) Math.round(src[i0] * (1.0 - frac) + src[i1] * frac);
        }
        return out;
    }

    private void releaseIf(AudioTrack t) {
        synchronized (lock) {
            if (track == t) {
                releaseTask = null;
                releaseTrackLocked();
            }
        }
    }

    private void releaseIfLocked(AudioTrack t) {
        if (track == t) {
            if (releaseTask != null) {
                handler.removeCallbacks(releaseTask);
                releaseTask = null;
            }
            releaseTrackLocked();
        }
    }

    /** 取消当前播放并释放音频轨（服务销毁时调用；已加载的 PCM 保留）。 */
    public void stop() {
        synchronized (lock) {
            gen++;
            releaseLocked();
        }
    }

    private void releaseLocked() {
        if (releaseTask != null) {
            handler.removeCallbacks(releaseTask);
            releaseTask = null;
        }
        releaseTrackLocked();
    }

    private void releaseTrackLocked() {
        AudioTrack t = track;
        track = null;
        if (t == null) {
            return;
        }
        try {
            t.stop();
        } catch (Throwable ignored) {
        }
        try {
            t.release();
        } catch (Throwable ignored) {
        }
    }

    /** 兜底：比旧提示音更响的 220ms 确认音（ToneGenerator 音量 90）。 */
    private void beep() {
        try {
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90);
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 220);
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        tg.release();
                    } catch (Throwable ignored) {
                    }
                }
            }, 500L);
        } catch (Throwable t) {
            Logs.w(TAG, "fallback beep failed", t);
        }
    }
}
