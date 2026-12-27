package com.tangbao.speaker.service;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.util.Logs;

import java.util.HashMap;
import java.util.Locale;

/**
 * 播报器：云端 TTS 走 AudioTrack 拉流，系统 TTS 走 {@link TextToSpeech}。
 *
 * <p>「代次」机制（{@link #gen}）：每次开播 +1，播完回调只在该代次仍然有效时生效，
 * 避免「上一条播完的回调把新一条掐掉」。所有 AudioTrack 操作都在 {@link #lock} 下，
 * 与播放线程的 write 串行化。
 */
public final class TtsPlayer {

    private static final String TAG = "XZTts";

    /** 系统 TTS 播完（或必然播不出）时回调，引擎名 "system"/"cloud"。 */
    public interface OnSpoken {
        /** 一条播报自然结束。 */
        void onSpoken(String engine);
    }

    private final Context app;
    private final CoreBridge bridge = CoreBridge.get();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final byte[] pcm = new byte[4096];

    private AudioTrack track;
    private int trackRate;
    private Thread playThread;
    private boolean playRun;
    private int gen;

    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean ttsFailed;
    private String pendingText;
    private float pendingRate = 0.5f;
    private String pendingId;

    private volatile OnSpoken onSpoken;

    public TtsPlayer(Context c) {
        this.app = c.getApplicationContext();
    }

    /** 设置播完回调（服务据此 notifyPlayback(false) 并广播 speak_end）。 */
    public void setOnSpoken(OnSpoken cb) {
        this.onSpoken = cb;
    }

    /** 云端模式：按事件给的采样率建 AudioTrack，起线程循环拉 PCM。 */
    public void playCloud(int sampleRate) {
        playCloud(sampleRate, "cloud");
    }

    /** 云端模式（指定引擎）：按事件给的采样率建 AudioTrack，起线程循环拉 PCM。 */
    public void playCloud(int sampleRate, String engine) {
        synchronized (lock) {
            haltLocked();
            final int g = gen;
            int sr = sampleRate > 0 ? sampleRate : 24000;
            if (!ensureTrackLocked(sr) && sr != 16000) {
                // 少数设备不支持 24k 直接输出，退到 16k（音调略低但能出声）
                ensureTrackLocked(16000);
            }
            if (track == null) {
                Logs.w(TAG, "no usable AudioTrack at " + sr + "Hz");
                postDone("cloud", g);
                return;
            }
            try {
                float gain = NightPolicy.gain(NightPolicy.quiet(app));
                track.setStereoVolume(gain, gain);
                track.play();
            } catch (Throwable t) {
                // AudioTrack 状态异常（上一次 flush 后未 play / 被系统回收）
                Logs.w(TAG, "track.play failed", t);
                postDone("cloud", g);
                return;
            }
            playRun = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    pump(g);
                }
            }, "xz-tts-play");
            t.setDaemon(true);
            playThread = t;
            t.start();
        }
    }

    /** 系统模式：用系统 TTS 播一段文本，语速 0.6 + 0.8*rate。 */
    public void speakSystem(String text, float rate) {
        synchronized (lock) {
            haltLocked();
            final int g = gen;
            String t = text == null ? "" : text.trim();
            if (t.length() == 0) {
                // 空文本系统 TTS 不会回调 onDone，直接当播完处理，否则回声门会一直开着
                postDone("system", g);
                return;
            }
            if (ttsReady && tts != null) {
                speakNowLocked(t, rate, g);
                return;
            }
            if (ttsFailed) {
                postDone("system", g);
                return;
            }
            pendingText = t;
            pendingRate = rate;
            pendingId = "xz" + g;
            ensureTtsLocked();
        }
    }

    /** 停掉一切发声（speak_end / 打断 / 服务销毁）。 */
    public void stop() {
        Thread t;
        synchronized (lock) {
            gen++;
            playRun = false;
            stopTrackLocked();
            if (tts != null) {
                try {
                    tts.stop();
                } catch (Throwable ignored) {
                    // TTS 引擎已崩溃或被系统回收
                }
            }
            pendingText = null;
            pendingId = null;
            t = playThread;
            playThread = null;
        }
        // 清掉 Rust 侧还没被拉走的 PCM，避免下一次播报先放旧内容
        bridge.clearTtsPcm();
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 释放 AudioTrack 与系统 TTS（服务 onDestroy 调用，之后不可再用）。 */
    public void release() {
        stop();
        TextToSpeech sp;
        synchronized (lock) {
            gen++;
            releaseTrackLocked();
            sp = tts;
            tts = null;
            ttsReady = false;
            pendingText = null;
        }
        onSpoken = null;
        if (sp != null) {
            try {
                sp.stop();
            } catch (Throwable ignored) {
                // 引擎已退出
            }
            try {
                sp.shutdown();
            } catch (Throwable ignored) {
                // shutdown 在部分 ROM 上会抛 IllegalStateException
            }
        }
    }

    // ---- 云端拉流 ----

    private void pump(int g) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {
            // 优先级设置失败只影响定时精度
        }
        int idle = 0;
        boolean got = false;
        try {
            while (true) {
                synchronized (lock) {
                    if (!playRun || gen != g) {
                        break;
                    }
                }
                int n = bridge.readTtsPcm(pcm);
                if (n < 0) {
                    // 负值 = Rust 报告 TTS 流已结束
                    break;
                }
                if (n == 0) {
                    idle++;
                    // Rust 侧支持按句流式推流：n == 0 表示下一句正在合成中，等待期间不提前掐断；
                    // 仅当 Rust 置位 tts_eos 后返回 n < 0 才正常收口。这里保留 15s 兜底超时防死锁。
                    if (idle > 750) {
                        break;
                    }
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                idle = 0;
                got = true;
                synchronized (lock) {
                    if (!playRun || gen != g || track == null) {
                        break;
                    }
                    try {
                        track.write(pcm, 0, n);
                    } catch (Throwable t) {
                        // track 被 pause/flush 或系统抢占，本段音频放弃
                        Logs.w(TAG, "track.write failed", t);
                        break;
                    }
                }
            }
        } finally {
            synchronized (lock) {
                if (gen == g) {
                    playRun = false;
                    stopTrackLocked();
                }
            }
            // 无论拉空、报错还是超时，都要回调一次「播完了」，让服务关掉回声门；
            // 被 stop()/新播报取代时 gen 已变，postDone 内部会丢弃
            postDone("cloud", g);
        }
    }

    // ---- AudioTrack ----

    private boolean ensureTrackLocked(int sr) {
        if (track != null && trackRate == sr) {
            return true;
        }
        releaseTrackLocked();
        int min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            // 采样率不被该设备支持（ENCODING 组合不可用）
            return false;
        }
        int bytes = Math.max(min * 2, 8192);
        try {
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bytes, AudioTrack.MODE_STREAM);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                try {
                    t.release();
                } catch (Throwable ignored) {
                    // 未初始化实例 release 一般安全
                }
                return false;
            }
            track = t;
            trackRate = sr;
            return true;
        } catch (Throwable t) {
            // AudioTrack 数量耗尽 / 参数非法
            Logs.w(TAG, "new AudioTrack(" + sr + ") failed", t);
            return false;
        }
    }

    private void stopTrackLocked() {
        AudioTrack t = track;
        if (t == null) {
            return;
        }
        try {
            t.pause();
        } catch (Throwable ignored) {
            // 未 play 的实例 pause 会抛异常
        }
        try {
            t.flush();
        } catch (Throwable ignored) {
            // flush 在已 stop 的实例上会抛异常
        }
    }

    private void releaseTrackLocked() {
        AudioTrack t = track;
        track = null;
        trackRate = 0;
        if (t == null) {
            return;
        }
        try {
            t.pause();
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            t.flush();
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            t.release();
        } catch (Throwable ignored) {
            // 忽略
        }
    }

    /** 停旧播报但保留 AudioTrack 与 TTS 实例（代次 +1 使旧线程的回调失效）。 */
    private void haltLocked() {
        gen++;
        playRun = false;
        stopTrackLocked();
        pendingText = null;
        pendingId = null;
    }

    // ---- 系统 TTS ----

    private void ensureTtsLocked() {
        if (tts != null || ttsFailed) {
            return;
        }
        try {
            tts = new TextToSpeech(app, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    handleInit(status);
                }
            });
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                    // 开播瞬间已由服务 notifyPlayback(true)，这里不需要额外动作
                }

                @Override
                public void onDone(String utteranceId) {
                    postDone("system", parseGen(utteranceId));
                }

                @Override
                public void onError(String utteranceId) {
                    // 引擎内部错误（数据缺失/音色不支持）也必须关掉回声门
                    Logs.w(TAG, "tts onError " + utteranceId);
                    postDone("system", parseGen(utteranceId));
                }
            });
        } catch (Throwable t) {
            // 设备没有可用的 TTS 引擎（精简 ROM 删掉 Pico/SVOX），构造即抛
            Logs.w(TAG, "TextToSpeech create failed", t);
            ttsFailed = true;
            tts = null;
            failPendingLocked();
        }
    }

    private void handleInit(int status) {
        synchronized (lock) {
            if (status != TextToSpeech.SUCCESS) {
                // 引擎存在但初始化失败（数据包未装/被禁用）
                Logs.w(TAG, "tts init status=" + status);
                ttsFailed = true;
                ttsReady = false;
                if (tts != null) {
                    try {
                        tts.shutdown();
                    } catch (Throwable ignored) {
                        // 未初始化成功时 shutdown 可能抛异常
                    }
                }
                tts = null;
                failPendingLocked();
                return;
            }
            try {
                // 中文优先，缺中文语音包时退回系统语言（部分设备只装了 en-US）
                int r = tts.setLanguage(Locale.CHINA);
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.getDefault());
                }
            } catch (Throwable ignored) {
                // setLanguage 在引擎忙时会抛异常，沿用系统默认音色
            }
            ttsReady = true;
            String text = pendingText;
            float rate = pendingRate;
            String id = pendingId;
            pendingText = null;
            pendingId = null;
            if (text != null) {
                speakNowLocked(text, rate, parseGen(id));
            }
        }
    }

    private void speakNowLocked(String text, float rate, int g) {
        try {
            float r = rate < 0f ? 0f : (rate > 1f ? 1f : rate);
            tts.setSpeechRate(0.6f + 0.8f * r);
            HashMap<String, String> params = new HashMap<>();
            params.put(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "xz" + g);
            params.put(TextToSpeech.Engine.KEY_PARAM_VOLUME, String.valueOf(NightPolicy.gain(NightPolicy.quiet(app))));
            int ret = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params);
            if (ret != TextToSpeech.SUCCESS) {
                // 引擎繁忙或文本不可合成，直接当播完
                postDone("system", g);
            }
        } catch (Throwable t) {
            // speak 在引擎崩溃后会抛异常
            Logs.w(TAG, "tts speak failed", t);
            postDone("system", g);
        }
    }

    private void failPendingLocked() {
        if (pendingText != null) {
            int g = parseGen(pendingId);
            pendingText = null;
            pendingId = null;
            postDone("system", g);
        }
    }

    private static int parseGen(String utteranceId) {
        if (utteranceId == null || utteranceId.length() <= 2) {
            return -1;
        }
        try {
            return Integer.parseInt(utteranceId.substring(2));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 播完回调：代次不匹配（已被新一条或 stop 取代）时丢弃。 */
    private void postDone(final String engine, final int g) {
        main.post(new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    if (g >= 0 && g != gen) {
                        return;
                    }
                }
                OnSpoken cb = onSpoken;
                if (cb != null) {
                    try {
                        cb.onSpoken(engine);
                    } catch (Throwable t) {
                        Logs.w(TAG, "onSpoken callback crash", t);
                    }
                }
            }
        });
    }
}
