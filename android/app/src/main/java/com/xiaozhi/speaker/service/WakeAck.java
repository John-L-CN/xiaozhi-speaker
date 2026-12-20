package com.xiaozhi.speaker.service;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.xiaozhi.speaker.util.Logs;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 唤醒应答音：豆包 TTS 生成的语音「我在」（assets/audio/wake_ack.pcm，16 kHz 单声道 PCM16LE）。
 *
 * <p>相比纯蜂鸣更清晰直观；整段 PCM 预加载到内存，零合成延迟、离线可用，
 * 且能精确按采样数算出音频时长（6240 采样 / 16 kHz = 390 ms）。
 *
 * <p>播放时优先选音量更充足的音频流（媒体流与通知流之间自适应），
 * 并通过 {@link AudioTrack#getPlaybackHeadPosition()} 精确等待硬件把「我在」真正播完
 * 后再回调 {@code onDone}，通知核心从 {@code waked} 切换到 {@code listening}。
 */
public final class WakeAck {

    private static final String TAG = "XZWakeAck";
    private static final String ASSET_PATH = "audio/wake_ack.pcm";
    private static final int SAMPLE_RATE = 16000;
    /** 个别设备不支持 16k 输出时，线性插值到 44.1k 再试一次。 */
    private static final int FALLBACK_RATE = 44100;
    /** 资源缺失时的蜂鸣兜底时长（ToneGenerator 220ms + 余量）。 */
    private static final int FALLBACK_MS = 260;
    /** 播放头追平后额外等待 DAC 硬件尾音排空（ms）。 */
    private static final long TAIL_PAD_MS = 40L;
    /** 播放头卡死时的额外超时上限（clipMs + 600ms）。 */
    private static final long DRAIN_TIMEOUT_EXTRA_MS = 600L;

    private static final WakeAck INSTANCE = new WakeAck();

    public static WakeAck get() {
        return INSTANCE;
    }

    private WakeAck() {
    }

    private final Object lock = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    /**
     * 流式写入与排空检测线程：MODE_STREAM 的 write 和播放头轮询不能放在主线程。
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

    /** 服务启动时预加载 assets/audio/wake_ack.pcm。 */
    public void preload(Context c) {
        if (c == null) {
            return;
        }
        synchronized (lock) {
            if (loadTried) {
                return;
            }
            loadTried = true;
            AssetManager am = c.getApplicationContext().getAssets();
            InputStream in = null;
            try {
                in = am.open(ASSET_PATH);
                ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                byte[] raw = bos.toByteArray();
                if (raw.length < 2 || (raw.length & 1) != 0) {
                    throw new IllegalStateException("bad pcm size " + raw.length);
                }
                short[] p = new short[raw.length / 2];
                for (int i = 0; i < p.length; i++) {
                    int lo = raw[i * 2] & 0xff;
                    int hi = raw[i * 2 + 1];
                    p[i] = (short) ((hi << 8) | lo);
                }
                pcm = p;
                Logs.i(TAG, "loaded " + ASSET_PATH + " sr=" + SAMPLE_RATE
                        + " samples=" + p.length
                        + " durationMs=" + (p.length * 1000L / SAMPLE_RATE));
            } catch (Throwable t) {
                Logs.w(TAG, "preload wake ack failed", t);
                pcm = null;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /** 这段应答音的精确时长（毫秒）。 */
    public int durationMs() {
        synchronized (lock) {
            return pcm != null ? (int) (pcm.length * 1000L / SAMPLE_RATE) : FALLBACK_MS;
        }
    }

    /** 播放唤醒应答音「我在」（异步，无完成回调）。 */
    public void play(Context c) {
        play(c, null);
    }

    /**
     * 播放唤醒应答音「我在」（异步，不阻塞调用线程）。
     *
     * <p>通过 AudioTrack 播放头确认全部采样真实播完（含 {@link #TAIL_PAD_MS} 硬件尾音余量）
     * 后，在主线程调用 {@code onDone} 一次；若播放被新的 {@link #play} 或 {@link #stop}
     * 取消，则不会再触发旧回调。
     */
    public void play(Context c, final Runnable onDone) {
        if (c != null) {
            preload(c);
        }
        final int stream = chooseStream(c);
        final short[] data;
        synchronized (lock) {
            data = pcm;
        }
        if (data == null) {
            beep(stream, onDone);
            return;
        }
        final int myGen;
        final AudioTrack t;
        final short[] out;
        final int sr;
        final long baseFrames;
        synchronized (lock) {
            releaseLocked();
            myGen = ++gen;
            int useSr = SAMPLE_RATE;
            AudioTrack built = buildStreamTrack(stream, useSr);
            short[] samples = data;
            if (built == null) {
                useSr = FALLBACK_RATE;
                samples = resample(data, SAMPLE_RATE, FALLBACK_RATE);
                built = buildStreamTrack(stream, useSr);
            }
            if (built == null) {
                Logs.w(TAG, "play wake ack failed",
                        new IllegalStateException("AudioTrack not initialized"));
                beep(stream, onDone);
                return;
            }
            t = built;
            out = samples;
            sr = useSr;
            track = t;
            try {
                t.play();
                baseFrames = t.getPlaybackHeadPosition() & 0xffffffffL;
            } catch (Throwable e) {
                Logs.w(TAG, "play wake ack failed", e);
                releaseTrackLocked();
                beep(stream, onDone);
                return;
            }
        }
        final int clipMs = Math.max(1, (int) (out.length * 1000L / sr));
        final long playStartMs = SystemClock.elapsedRealtime();
        Logs.i(TAG, "wake ack start sr=" + sr + " stream=" + streamName(stream)
                + " samples=" + out.length + " clipMs=" + clipMs);
        try {
            writer.execute(new Runnable() {
                @Override
                public void run() {
                    int off = 0;
                    long framesWritten = 0;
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
                            framesWritten += wrote;
                        }
                    } catch (Throwable e) {
                        Logs.w(TAG, "wake ack write failed", e);
                    }
                    long lastPlayed = 0;
                    if (framesWritten > 0) {
                        lastPlayed = waitDrained(t, myGen, baseFrames, framesWritten,
                                playStartMs + clipMs + DRAIN_TIMEOUT_EXTRA_MS);
                        synchronized (lock) {
                            if (gen != myGen) {
                                return;
                            }
                        }
                        sleepQuiet(TAIL_PAD_MS);
                    }
                    boolean stillMine;
                    synchronized (lock) {
                        stillMine = (gen == myGen);
                        if (stillMine) {
                            releaseIfLocked(t);
                        }
                    }
                    if (!stillMine) {
                        return;
                    }
                    long elapsed = SystemClock.elapsedRealtime() - playStartMs;
                    Logs.i(TAG, "wake ack done sr=" + sr + " stream=" + streamName(stream)
                            + " clipMs=" + clipMs + " elapsedMs=" + elapsed
                            + " played=" + lastPlayed + "/" + framesWritten);
                    postDone(myGen, onDone);
                }
            });
        } catch (Throwable e) {
            Logs.w(TAG, "play wake ack failed", e);
            synchronized (lock) {
                releaseIfLocked(t);
            }
            beep(stream, onDone);
        }
    }

    /**
     * 等 AudioTrack 播放头真正追平已写入采样数（或到达硬超时），避免固定延迟导致
     * 早切聆听把「我在」录进去，或晚切聆听吞掉用户第一个字。
     */
    private long waitDrained(AudioTrack t, int myGen, long baseFrames, long framesWritten,
                             long hardDeadlineMs) {
        long played = 0;
        while (SystemClock.elapsedRealtime() < hardDeadlineMs) {
            synchronized (lock) {
                if (gen != myGen) {
                    return played;
                }
            }
            long head;
            try {
                head = t.getPlaybackHeadPosition() & 0xffffffffL;
            } catch (Throwable ignored) {
                return played;
            }
            played = head - baseFrames;
            if (played < 0) {
                played += (1L << 32);
            }
            if (played >= framesWritten) {
                return played;
            }
            sleepQuiet(15L);
        }
        return played;
    }

    /**
     * 在媒体流与通知流之间挑一个音量更可靠的流：
     * - 媒体音量正常（>=15%）且不显著低于通知流时走媒体流（与 TTS/小智同流同音量）；
     * - 媒体音量被调到极低（如 0~1/15）而通知流有声音时自动切通知流兜底。
     */
    private static int chooseStream(Context c) {
        if (c == null) {
            return AudioManager.STREAM_MUSIC;
        }
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return AudioManager.STREAM_MUSIC;
            }
            int musicVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int musicMax = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            int notifVol = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION);
            int notifMax = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION));
            float musicRatio = musicVol / (float) musicMax;
            float notifRatio = notifVol / (float) notifMax;
            int chosen;
            if (musicRatio >= 0.15f && musicRatio >= notifRatio - 0.10f) {
                chosen = AudioManager.STREAM_MUSIC;
            } else if (notifVol > 0) {
                chosen = AudioManager.STREAM_NOTIFICATION;
            } else {
                chosen = AudioManager.STREAM_MUSIC;
            }
            if (musicVol <= 0 && notifVol <= 0) {
                Logs.w(TAG, "wake ack volume is 0 on both MUSIC and NOTIFICATION");
            } else {
                Logs.i(TAG, "wake ack stream=" + streamName(chosen)
                        + " music=" + musicVol + "/" + musicMax
                        + " notif=" + notifVol + "/" + notifMax);
            }
            return chosen;
        } catch (Throwable t) {
            Logs.w(TAG, "choose wake ack stream failed", t);
            return AudioManager.STREAM_MUSIC;
        }
    }

    private static String streamName(int stream) {
        if (stream == AudioManager.STREAM_MUSIC) {
            return "MUSIC";
        }
        if (stream == AudioManager.STREAM_NOTIFICATION) {
            return "NOTIFICATION";
        }
        return String.valueOf(stream);
    }

    /**
     * 用 MODE_STREAM 建轨：MODE_STATIC 在本机（Android 8.1 AWPlayer）上 getState() 直接是
     * STATE_UNINITIALIZED，导致「我在」每次都失败退回蜂鸣。MODE_STREAM 与 TTS/小智播放同一条
     * 已验证可用的路径。
     */
    private static AudioTrack buildStreamTrack(int stream, int sr) {
        AudioTrack t = null;
        try {
            int min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) {
                return null;
            }
            int bytes = Math.max(min * 2, 8192);
            t = new AudioTrack(stream, sr, AudioFormat.CHANNEL_OUT_MONO,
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
            Logs.w(TAG, "new AudioTrack(" + stream + "," + sr + ") failed", e);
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

    private void postDone(final int myGen, final Runnable onDone) {
        if (onDone == null) {
            return;
        }
        handler.post(new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    if (gen != myGen) {
                        return;
                    }
                }
                try {
                    onDone.run();
                } catch (Throwable t) {
                    Logs.w(TAG, "wake ack onDone failed", t);
                }
            }
        });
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

    /** 兜底：资源缺失或音轨建不起来时用 220ms 确认音，并按时回调 {@code onDone}。 */
    private void beep(int stream, final Runnable onDone) {
        final int myGen;
        synchronized (lock) {
            releaseLocked();
            myGen = ++gen;
        }
        try {
            final ToneGenerator tg = new ToneGenerator(stream, 90);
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
        if (onDone != null) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    synchronized (lock) {
                        if (gen != myGen) {
                            return;
                        }
                    }
                    try {
                        onDone.run();
                    } catch (Throwable t) {
                        Logs.w(TAG, "fallback onDone failed", t);
                    }
                }
            }, FALLBACK_MS);
        }
    }

    private static void sleepQuiet(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
