package com.xiaozhi.speaker.service;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;

import com.xiaozhi.speaker.util.Logs;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 唤醒应答音（「我在」）。
 *
 * <p>以前是主页 {@code ding()} 的 110ms 蜂鸣（ToneGenerator 音量 45），只在 HomeActivity 存活时能响，
 * 又短又轻。现在改由常驻服务直接播放一段预置的 16kPCM 语音：整段按峰值归一化（约 +3dB），
 * 走媒体流，任何界面状态/息屏都能响，也不再依赖主页广播接收者。
 *
 * <p>播放期间调用方通过 {@link AudioInput#muteFor(long)} 把麦克风帧静音，避免应答音被自己的 VAD/ASR
 * 当成用户说话（应答期间用户同时开口的话，那几个字会被应答音盖住，静音后从应答结束处开始聆听）。
 */
public final class WakeAck {

    private static final String TAG = "XZWakeAck";
    private static final String ASSET = "audio/wake_ack.pcm";
    private static final int SAMPLE_RATE = 16000;
    /** 资源缺失时的蜂鸣兜底时长（ToneGenerator 220ms + 余量）。 */
    private static final int FALLBACK_MS = 260;

    private static final WakeAck INSTANCE = new WakeAck();

    public static WakeAck get() {
        return INSTANCE;
    }

    private WakeAck() {
    }

    private final Object lock = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private short[] pcm;
    private boolean loadTried;
    private AudioTrack track;
    private Runnable releaseTask;

    /** 服务启动时预加载（14KB，首次从 assets 读一次）。 */
    public void preload(Context c) {
        if (c == null) {
            return;
        }
        synchronized (lock) {
            if (loadTried) {
                return;
            }
            loadTried = true;
            try {
                AssetManager am = c.getApplicationContext().getAssets();
                InputStream in = am.open(ASSET);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                    }
                } finally {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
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
            } catch (Throwable t) {
                Logs.w(TAG, "preload wake ack failed", t);
                pcm = null;
            }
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
        AudioTrack t = null;
        try {
            synchronized (lock) {
                releaseLocked();
                t = new AudioTrack(AudioManager.STREAM_MUSIC, SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        data.length * 2, AudioTrack.MODE_STATIC);
                if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                    throw new IllegalStateException("AudioTrack not initialized");
                }
                int wrote = t.write(data, 0, data.length);
                if (wrote < 0) {
                    throw new IllegalStateException("AudioTrack write=" + wrote);
                }
                t.play();
                track = t;
                final AudioTrack me = t;
                releaseTask = new Runnable() {
                    @Override
                    public void run() {
                        releaseIf(me);
                    }
                };
                int ms = (int) (data.length * 1000L / SAMPLE_RATE) + 120;
                handler.postDelayed(releaseTask, Math.max(200, ms));
            }
        } catch (Throwable e) {
            Logs.w(TAG, "play wake ack failed", e);
            if (t != null) {
                try {
                    t.release();
                } catch (Throwable ignored) {
                }
            }
            beep();
        }
    }

    private void releaseIf(AudioTrack t) {
        synchronized (lock) {
            if (track == t) {
                try {
                    t.stop();
                } catch (Throwable ignored) {
                }
                try {
                    t.release();
                } catch (Throwable ignored) {
                }
                track = null;
                releaseTask = null;
            }
        }
    }

    /** 取消当前播放并释放音频轨（服务销毁时调用；已加载的 PCM 保留）。 */
    public void stop() {
        synchronized (lock) {
            releaseLocked();
        }
    }

    private void releaseLocked() {
        if (releaseTask != null) {
            handler.removeCallbacks(releaseTask);
            releaseTask = null;
        }
        if (track != null) {
            try {
                track.stop();
            } catch (Throwable ignored) {
            }
            try {
                track.release();
            } catch (Throwable ignored) {
            }
            track = null;
        }
    }

    /** 兜底：比旧提示音更响的 220ms 确认音（ToneGenerator 音量 90）。 */
    private void beep() {
        try {
            final ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 90);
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
