package com.tangbao.speaker.service;

import android.content.Context;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.util.Logs;
import com.tangbao.speaker.util.Perms;

/** 封装麦克风启动、热配置及对话状态切源。 */
final class ServiceCapture {
    private static final String TAG = "XZSpeaker";

    static void configure(Context context, AudioInput a) {
        if (a != null) {
            a.setGain(Prefs.getFloat(context, "audio.inputGain", 2.2f));
            a.setDynamics(Prefs.getBool(context, "audio.dynamicsOn", true));
            a.setAec(Prefs.getBool(context, "audio.aec", true));
            boolean wakeOn = Prefs.getBool(context, "wake.enabled", true);
            a.setKws(wakeOn);
            String words = LocalKws.wordsInput(context);
            String level = WakeWords.normalizeLevel(
                    Prefs.getString(context, "wake.level", ""));
            float sens = Prefs.getFloat(context, "wake.sensitivity", 0.62f);
            float kwsThr = Prefs.getFloat(context, "wake.kwsThreshold",
                    WakeWords.DEFAULT_KWS_THRESHOLD);
            float kwsBoost = Prefs.getFloat(context, "wake.kwsScore",
                    WakeWords.DEFAULT_KWS_BOOST);
            // 比较「实际生效值」而不是原始字段：档位模式下改门限/加权不再触发重载。
            float wantThr = WakeWords.effectiveKwsThreshold(level, sens, kwsThr);
            float wantBoost = WakeWords.effectiveKwsBoost(level, kwsBoost);
            boolean thrChanged = Math.abs(wantThr - LocalKws.get().inputThreshold()) > 1e-4f;
            boolean boostChanged = Math.abs(wantBoost - LocalKws.get().inputBoost()) > 1e-4f;
            boolean levelChanged = !level.equals(LocalKws.get().inputLevel());
            if (!words.equals(LocalKws.get().inputWords())
                    || levelChanged || thrChanged || boostChanged) {
                // 唤醒词/灵敏度档位/门限/加权改过：重载关键词（模型不重下），不用重启服务
                LocalKws.get().reload(context);
            }
        }
    }

    static void onState(AudioInput a, String curState, boolean speaking) {
        if (a != null) {
            // sleep / waked 保持待机采集（VOICE_RECOGNITION），避免切 IN_COMMUNICATION 掐断「我在」；
            // thinking / speaking / followup 开启通话 AEC 链路（为播报打断提前就绪）；
            // listening 沿用当前采集链路：唤醒后保持 VOICE_RECOGNITION 零重开（消除 150~350ms
            // 重开断流 + 200ms 切源重标定丢字），追问/打断后保持 VOICE_COMMUNICATION 同样零重开。
            if ("sleep".equals(curState) || "waked".equals(curState) || curState.length() == 0) {
                a.setVoiceSession(false);
            } else if ("thinking".equals(curState) || "speaking".equals(curState)
                    || "followup".equals(curState)) {
                a.setVoiceSession(true);
            }
            a.setAcceptingCommands("listening".equals(curState) || "waked".equals(curState));
            a.setSpeaking(speaking || "speaking".equals(curState));
        }
    }

    static void start(Context context, AudioInput a, ServiceEvents events) {
        if (a == null) {
            return;
        }
        if (!Perms.hasMic(context)) {
            events.broadcastError("mic", "缺少录音权限，无法聆听");
            return;
        }
        try {
            a.setGain(Prefs.getFloat(context, "audio.inputGain", 2.2f));
            a.setDynamics(Prefs.getBool(context, "audio.dynamicsOn", true));
            a.setAec(Prefs.getBool(context, "audio.aec", true));
            a.setKws(Prefs.getBool(context, "wake.enabled", true));
            a.start();
        } catch (Throwable t) {
            // AudioRecord 构造/线程创建失败（设备无麦克风、被占用）
            Logs.e(TAG, "start audio failed", t);
            events.broadcastError("mic", "麦克风启动失败");
        }
    }
}
