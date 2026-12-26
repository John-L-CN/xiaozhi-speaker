package com.tangbao.speaker.service;

import android.content.Context;
import com.tangbao.speaker.data.Prefs;
import java.util.Calendar;

/** 仅影响音箱窗口和对话，保留系统、闹钟和媒体设置。 */
public final class NightPolicy {
    private NightPolicy() {}

    static boolean atHour(int hour) {
        return hour >= 22 || hour < 7;
    }

    public static boolean now() {
        return atHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY));
    }

    public static float brightness(float configured, boolean dim) {
        return dim ? Math.min(configured, 0.15f) : configured;
    }

    static boolean quiet(Context context) {
        return now() && Prefs.getBool(context, "ui.nightQuiet", false);
    }

    static float gain(boolean quiet) {
        return quiet ? 0.35f : 1f;
    }
}
