package com.xiaozhi.speaker.service;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.util.Logs;

import java.util.Locale;

/**
 * 技能回话用的系统 TTS（进程内单例）。
 *
 * <p>为什么不用 {@link TtsPlayer}：那个是「云端 TTS 编排 + 回声门」的一部分，
 * 由 Rust 事件驱动；技能确认语（「好的，10 分钟后提醒你」）是 Java 自己触发的一句话，
 * 不需要通知 Rust，也不需要占着播报状态机，所以单独一个轻量播报器，互不干扰。
 *
 * <p>声音固定走媒体流（{@link AudioManager#STREAM_MUSIC}）：音量键调媒体音量时
 * 确认语跟着变，符合「我说小了它就小」的直觉。
 *
 * <p>引擎不可用（精简 ROM 删掉语音包）时静默：技能本身（计时、音量、闹钟）照样生效，
 * 且若调用方传入了 {@code onDone} 回调，会立即回调以免业务（如音乐起播）永久卡住。
 */
final class SkillTts {

    private static final String TAG = "XZSkillTts";
    private static final String UTTERANCE_PREFIX = "xz-skill-";

    private static volatile SkillTts INSTANCE;

    /** 进程内单例（服务、广播接收器、音乐播放器共用一个引擎实例）。 */
    static SkillTts get(Context c) {
        SkillTts s = INSTANCE;
        if (s != null) {
            return s;
        }
        synchronized (SkillTts.class) {
            if (INSTANCE == null) {
                INSTANCE = new SkillTts(c.getApplicationContext());
            }
            return INSTANCE;
        }
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();

    private TextToSpeech tts;
    private boolean ready;
    private boolean failed;

    private int gen;
    private String pending;
    private int pendingGen;
    private Runnable pendingOnDone;

    private int activeGen;
    private Runnable activeOnDone;
    private Runnable activeTimeout;

    private SkillTts(Context app) {
        this.app = app;
    }

    /** 服务启动时预探测系统 TTS 引擎是否可用（精简 ROM 无语音引擎时尽早标记 failed）。 */
    void prewarm() {
        ensure();
    }

    /** 系统 TTS 是否已确认不可用（如精简 ROM 返回 status=-1）。 */
    boolean isUnavailable() {
        synchronized (lock) {
            return failed;
        }
    }

    /** 播一句话（引擎还在初始化时先记下，初始化完再播）。 */
    void speak(String text) {
        speak(text, null);
    }

    /**
     * 播一句话，并在真正播完（或引擎不可用/超时兜底）后于主线程回调 {@code onDone} 一次。
     * 若在播完前被新的 {@link #speak} 或 {@link #stop} 打断，旧的 {@code onDone} 不会再触发。
     */
    void speak(String text, Runnable onDone) {
        String t = text == null ? "" : text.trim();
        if (t.length() == 0) {
            postCallback(onDone);
            return;
        }
        final int myGen;
        boolean speakNowFlag = false;
        boolean failFlag = false;
        synchronized (lock) {
            cancelActiveLocked();
            myGen = ++gen;
            if (failed) {
                failFlag = true;
            } else if (ready && tts != null) {
                speakNowFlag = true;
            } else {
                pending = t;
                pendingGen = myGen;
                pendingOnDone = onDone;
            }
        }
        if (failFlag) {
            // 没有可用语音引擎：立刻回调，不卡住后续播放
            postCallback(onDone);
            return;
        }
        if (speakNowFlag) {
            speakNow(t, myGen, onDone);
            return;
        }
        ensure();
    }

    /** 立刻打断当前播报。 */
    void stop() {
        TextToSpeech p;
        synchronized (lock) {
            gen++;
            cancelActiveLocked();
            p = tts;
        }
        if (p != null) {
            try {
                p.stop();
            } catch (Throwable t) {
                // 引擎已被系统回收
                Logs.w(TAG, "tts stop failed", t);
            }
        }
    }

    /** 释放引擎（服务销毁时调用，之后可再次惰性重建）。 */
    void release() {
        stop();
        TextToSpeech p;
        synchronized (lock) {
            p = tts;
            tts = null;
            ready = false;
        }
        if (p != null) {
            try {
                p.shutdown();
            } catch (Throwable t) {
                // 未初始化成功时 shutdown 会抛
                Logs.w(TAG, "tts shutdown failed", t);
            }
        }
        synchronized (SkillTts.class) {
            if (INSTANCE == this) {
                INSTANCE = null;
            }
        }
    }

    private void cancelActiveLocked() {
        pending = null;
        pendingOnDone = null;
        activeOnDone = null;
        if (activeTimeout != null) {
            main.removeCallbacks(activeTimeout);
            activeTimeout = null;
        }
    }

    private void ensure() {
        synchronized (lock) {
            if (tts != null || failed) {
                return;
            }
        }
        try {
            TextToSpeech p = new TextToSpeech(app, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    handleInit(status);
                }
            });
            try {
                p.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        completeUtterance(utteranceId);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        completeUtterance(utteranceId);
                    }
                });
            } catch (Throwable t) {
                Logs.w(TAG, "setOnUtteranceProgressListener failed", t);
            }
            synchronized (lock) {
                if (tts == null && !failed) {
                    tts = p;
                } else {
                    try {
                        p.shutdown();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            // 设备没有 TTS 引擎（精简系统）：静默并放行等待中的回调
            Logs.w(TAG, "TextToSpeech create failed", t);
            Runnable cb;
            synchronized (lock) {
                failed = true;
                cb = pendingOnDone;
                cancelActiveLocked();
            }
            postCallback(cb);
        }
    }

    private void handleInit(int status) {
        if (status != TextToSpeech.SUCCESS) {
            Logs.w(TAG, "tts init status=" + status);
            TextToSpeech p;
            Runnable cb;
            synchronized (lock) {
                failed = true;
                ready = false;
                p = tts;
                tts = null;
                cb = pendingOnDone;
                cancelActiveLocked();
            }
            if (p != null) {
                try {
                    p.shutdown();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
            postCallback(cb);
            return;
        }
        TextToSpeech p;
        synchronized (lock) {
            p = tts;
        }
        if (p == null) {
            return;
        }
        try {
            // 中文优先；缺中文语音包时退回系统语言（部分设备只装了 en-US）
            int r = p.setLanguage(Locale.CHINA);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                p.setLanguage(Locale.getDefault());
            }
        } catch (Throwable t) {
            Logs.w(TAG, "setLanguage failed", t);
        }
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                Api21.mediaStream(p);
            }
        } catch (Throwable t) {
            // 少数 ROM 不支持 setAudioAttributes，退回默认流
            Logs.w(TAG, "setAudioAttributes failed", t);
        }
        String t;
        int g;
        Runnable cb;
        synchronized (lock) {
            ready = true;
            t = pending;
            g = pendingGen;
            cb = pendingOnDone;
            pending = null;
            pendingOnDone = null;
        }
        if (t != null) {
            speakNow(t, g, cb);
        }
    }

    private void speakNow(String text, final int myGen, Runnable onDone) {
        TextToSpeech p;
        synchronized (lock) {
            if (myGen != gen) {
                return;
            }
            p = tts;
            if (p == null || !ready) {
                postCallback(onDone);
                return;
            }
            if (onDone != null) {
                activeGen = myGen;
                activeOnDone = onDone;
                long timeoutMs = Math.max(2500L, text.length() * 350L + 1500L);
                Runnable timeoutTask = new Runnable() {
                    @Override
                    public void run() {
                        completeGen(myGen);
                    }
                };
                activeTimeout = timeoutTask;
                main.postDelayed(timeoutTask, timeoutMs);
            }
        }
        String uid = UTTERANCE_PREFIX + myGen;
        try {
            // 与 TtsPlayer 保持同一套语速映射（tts.rate 0..1 → 0.6..1.4）
            float rate = Prefs.getFloat(app, "tts.rate", 0.5f);
            rate = rate < 0f ? 0f : (rate > 1f ? 1f : rate);
            p.setSpeechRate(0.6f + 0.8f * rate);
            int ret;
            if (Build.VERSION.SDK_INT >= 21) {
                ret = Api21.speak(p, text, uid);
            } else {
                // API 19 的 speak 只认 HashMap 参数；KEY_PARAM_STREAM 指定走媒体流
                java.util.HashMap<String, String> params = new java.util.HashMap<>();
                params.put(TextToSpeech.Engine.KEY_PARAM_STREAM,
                        String.valueOf(AudioManager.STREAM_MUSIC));
                params.put(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, uid);
                ret = p.speak(text, TextToSpeech.QUEUE_FLUSH, params);
            }
            if (ret != TextToSpeech.SUCCESS) {
                Logs.w(TAG, "tts speak returned " + ret);
                completeGen(myGen);
            }
        } catch (Throwable t) {
            // 引擎崩溃/繁忙：丢这一句，放行回调
            Logs.w(TAG, "tts speak failed", t);
            completeGen(myGen);
        }
    }

    private void completeUtterance(String utteranceId) {
        if (utteranceId == null || !utteranceId.startsWith(UTTERANCE_PREFIX)) {
            return;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(utteranceId.substring(UTTERANCE_PREFIX.length()));
        } catch (Throwable ignored) {
            return;
        }
        completeGen(parsed);
    }

    private void completeGen(int targetGen) {
        Runnable cb;
        synchronized (lock) {
            if (activeOnDone == null || activeGen != targetGen || gen != targetGen) {
                return;
            }
            cb = activeOnDone;
            activeOnDone = null;
            if (activeTimeout != null) {
                main.removeCallbacks(activeTimeout);
                activeTimeout = null;
            }
        }
        postCallback(cb);
    }

    private void postCallback(final Runnable cb) {
        if (cb == null) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    cb.run();
                } catch (Throwable t) {
                    Logs.w(TAG, "skill tts onDone crashed", t);
                }
            }
        });
    }

    /** API 21+：把合成音走媒体流（受媒体音量键控制）。 */
    private static final class Api21 {
        static void mediaStream(TextToSpeech p) {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            p.setAudioAttributes(attrs);
        }

        static int speak(TextToSpeech p, String text, String utteranceId) {
            Bundle b = new Bundle();
            b.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
            return p.speak(text, TextToSpeech.QUEUE_FLUSH, b, utteranceId);
        }
    }
}
