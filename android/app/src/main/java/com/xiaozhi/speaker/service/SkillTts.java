package com.xiaozhi.speaker.service;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;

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
 * <p>引擎不可用（精简 ROM 删掉语音包）时静默：技能本身（计时、音量、闹钟）照样生效。
 */
final class SkillTts {

    private static final String TAG = "XZSkillTts";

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
    private TextToSpeech tts;
    private boolean ready;
    private boolean failed;
    private String pending;

    private SkillTts(Context app) {
        this.app = app;
    }

    /** 播一句话（引擎还在初始化时先记下，初始化完再播）。 */
    void speak(String text) {
        if (text == null) {
            return;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return;
        }
        if (ready && tts != null) {
            speakNow(t);
            return;
        }
        if (failed) {
            // 没有可用语音引擎：静默，不影响技能执行
            return;
        }
        pending = t;
        ensure();
    }

    /** 立刻打断当前播报。 */
    void stop() {
        pending = null;
        if (tts != null) {
            try {
                tts.stop();
            } catch (Throwable t) {
                // 引擎已被系统回收
                Logs.w(TAG, "tts stop failed", t);
            }
        }
    }

    /** 释放引擎（服务销毁时调用，之后可再次惰性重建）。 */
    void release() {
        stop();
        TextToSpeech p = tts;
        tts = null;
        ready = false;
        pending = null;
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

    private void ensure() {
        if (tts != null || failed) {
            return;
        }
        try {
            TextToSpeech p = new TextToSpeech(app, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    handleInit(status);
                }
            });
            tts = p;
        } catch (Throwable t) {
            // 设备没有 TTS 引擎（精简系统）：静默
            Logs.w(TAG, "TextToSpeech create failed", t);
            failed = true;
            pending = null;
        }
    }

    private void handleInit(int status) {
        if (status != TextToSpeech.SUCCESS) {
            Logs.w(TAG, "tts init status=" + status);
            failed = true;
            ready = false;
            TextToSpeech p = tts;
            tts = null;
            pending = null;
            if (p != null) {
                try {
                    p.shutdown();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
            return;
        }
        try {
            // 中文优先；缺中文语音包时退回系统语言（部分设备只装了 en-US）
            int r = tts.setLanguage(Locale.CHINA);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault());
            }
        } catch (Throwable t) {
            Logs.w(TAG, "setLanguage failed", t);
        }
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                Api21.mediaStream(tts);
            }
        } catch (Throwable t) {
            // 少数 ROM 不支持 setAudioAttributes，退回默认流
            Logs.w(TAG, "setAudioAttributes failed", t);
        }
        ready = true;
        String t = pending;
        pending = null;
        if (t != null) {
            speakNow(t);
        }
    }

    private void speakNow(String text) {
        try {
            // 与 TtsPlayer 保持同一套语速映射（tts.rate 0..1 → 0.6..1.4）
            float rate = Prefs.getFloat(app, "tts.rate", 0.5f);
            rate = rate < 0f ? 0f : (rate > 1f ? 1f : rate);
            tts.setSpeechRate(0.6f + 0.8f * rate);
            int ret;
            if (Build.VERSION.SDK_INT >= 21) {
                // 21+ 用 Bundle 参数（顺手能带 utteranceId）
                ret = Api21.speak(tts, text);
            } else {
                // API 19 的 speak 只认 HashMap 参数；KEY_PARAM_STREAM 指定走媒体流
                java.util.HashMap<String, String> params = new java.util.HashMap<>();
                params.put(TextToSpeech.Engine.KEY_PARAM_STREAM,
                        String.valueOf(AudioManager.STREAM_MUSIC));
                ret = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params);
            }
            if (ret != TextToSpeech.SUCCESS) {
                Logs.w(TAG, "tts speak returned " + ret);
            }
        } catch (Throwable t) {
            // 引擎崩溃/繁忙：丢这一句，技能本身已经执行完了
            Logs.w(TAG, "tts speak failed", t);
        }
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

        static int speak(TextToSpeech p, String text) {
            Bundle b = new Bundle();
            b.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
            return p.speak(text, TextToSpeech.QUEUE_FLUSH, b, "xz-skill");
        }
    }
}
