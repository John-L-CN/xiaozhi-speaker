package com.tangbao.remote;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 遥控器全局会话：跨页面共享当前绑定的音箱与刚抓取的凭据。
 * 主题切换 recreate 时从 SharedPreferences 恢复绑定目标与当前标签页，不会跳回首页。
 */
public final class RemoteSession {

    public static final String PREFS = "tangbao_remote_prefs";
    public volatile String capturedCookie = "";
    public volatile String capturedToken = "";

    private static volatile RemoteSession instance;

    private RemoteSession() {
    }

    public static RemoteSession get() {
        if (instance == null) {
            synchronized (RemoteSession.class) {
                if (instance == null) instance = new RemoteSession();
            }
        }
        return instance;
    }

    public static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String targetHost(Context c) {
        return prefs(c).getString("target_host", "");
    }

    public static int targetPort(Context c) {
        return prefs(c).getInt("target_port", 8080);
    }

    public static String targetPin(Context c) {
        return prefs(c).getString("target_pin", "");
    }

    public static String targetLabel(Context c) {
        String m = prefs(c).getString("target_model", "");
        String h = targetHost(c);
        if (h.isEmpty()) return "";
        return (m.isEmpty() ? "糖包音箱" : m) + " · " + h + ":" + targetPort(c);
    }

    public static void setTarget(Context c, String host, int port, String model, String pin) {
        String oldHost = targetHost(c);
        String oldPin = targetPin(c);
        String nextPin = pin != null ? pin : (host != null && host.equals(oldHost) ? oldPin : "");
        SharedPreferences p = prefs(c);
        p.edit()
                .putString("target_host", host == null ? "" : host)
                .putInt("target_port", port)
                .putString("target_model", model == null ? "" : model)
                .putString("target_pin", nextPin == null ? "" : nextPin)
                .apply();
    }

    public static void savePin(Context c, String pin) {
        prefs(c).edit().putString("target_pin", pin == null ? "" : pin.trim()).apply();
    }

    public static boolean hasTarget(Context c) {
        String h = targetHost(c);
        return h != null && !h.trim().isEmpty();
    }

    public static LanSpeakerApi targetApi(Context c) {
        return new LanSpeakerApi(targetHost(c), targetPort(c), targetPin(c));
    }
}
