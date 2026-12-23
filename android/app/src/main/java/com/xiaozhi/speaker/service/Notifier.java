package com.xiaozhi.speaker.service;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.xiaozhi.speaker.R;
import com.xiaozhi.speaker.util.Logs;

/**
 * 前台服务通知构件：常驻聆听通知与闹钟通知共用。
 *
 * <p>分层约定：本类只依赖 Android framework，**不引用 {@code ui.kit}**，
 * 跳转用 {@code setClassName} 字符串形式，避免 service 包反向依赖 UI 包。
 */
public final class Notifier {

    private static final String TAG = "XZNotify";

    /** 常驻聆听通道（低优先级，不打扰）。 */
    public static final String CHANNEL = "xiaozhi";
    /** 闹钟通道（铃声由 MediaPlayer 自己放，通道保持静音）。 */
    public static final String CHANNEL_ALARM = "xiaozhi_alarm";

    /** 常驻聆听通知 id。 */
    public static final int ID_LISTEN = 1001;
    /** 闹钟通知 id。 */
    public static final int ID_ALARM = 1002;
    /** Web 后台服务通知 id。 */
    public static final int ID_WEB = 1003;

    /** 通知强调色（系统 accent 蓝，避免 service 层依赖 Theme）。 */
    private static final int ACCENT = 0xFF0A84FF;

    private Notifier() {
    }

    /** 创建通知通道（26+ 才真正建，重复调用安全）。 */
    public static void createChannel(Context c) {
        if (c == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Api26.createChannels(c);
            }
        } catch (Throwable t) {
            // 极少数 ROM 的 NotificationManager 被裁剪/被系统禁用通知时抛异常，忽略即可
            Logs.w(TAG, "createChannel failed", t);
        }
    }

    /** 构建常驻聆听通知，标题固定「糖包音箱 · 正在聆听」，text 为可选第二行说明。 */
    public static Notification build(Context c, String text) {
        return buildListening(c, "糖包音箱 · 正在聆听", text);
    }

    /** 麦克风静音时的常驻通知：服务仍在运行（音乐/闹钟不受影响），只是不采集麦克风。 */
    public static Notification buildMuted(Context c, String text) {
        return buildListening(c, "糖包音箱 · 麦克风已静音", text);
    }

    /** 更新常驻聆听通知正文（不重建通道）。 */
    @SuppressWarnings("deprecation")
    public static void update(Context c, String text) {
        if (c == null) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(ID_LISTEN, build(c, text));
            }
        } catch (Throwable t) {
            Logs.w(TAG, "update failed", t);
        }
    }

    /** 更新静音态常驻通知正文（不重建通道）。 */
    @SuppressWarnings("deprecation")
    public static void updateMuted(Context c, String text) {
        if (c == null) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(ID_LISTEN, buildMuted(c, text));
            }
        } catch (Throwable t) {
            Logs.w(TAG, "update muted failed", t);
        }
    }

    /** 构建闹钟通知（停止按钮停闹钟服务，点击进全屏响铃页）。 */
    public static Notification buildAlarm(Context c, String alarmId, String text) {
        Notification.Builder b = builder(c, true);
        try {
            b.setSmallIcon(R.mipmap.ic_launcher);
            b.setContentTitle("糖包音箱 · 闹钟");
            String body = text == null || text.length() == 0 ? "闹钟响铃中" : text;
            b.setContentText(body);
            b.setOngoing(true);
            b.setOnlyAlertOnce(true);
            b.setAutoCancel(false);
            b.setShowWhen(false);

            Intent open = new Intent();
            open.setClassName(c.getPackageName(), "com.xiaozhi.speaker.ui.alarm.RingActivity");
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.putExtra("alarm_id", alarmId);
            PendingIntent pi = PendingIntent.getActivity(c,
                    alarmId == null ? 0 : alarmId.hashCode(), open, immu());
            b.setContentIntent(pi);

            Intent stop = new Intent(c, AlarmSoundService.class);
            stop.setAction(AlarmSoundService.ACTION_STOP);
            stop.putExtra("alarm_id", alarmId);
            PendingIntent sp = PendingIntent.getService(c,
                    0x2000 + (alarmId == null ? 0 : alarmId.hashCode()), stop, immu());
            // 通知按钮文案必须由系统渲染，API 19 不支持 addAction 图标列时也没问题
            b.addAction(0, "停止", sp);
        } catch (Throwable t) {
            // 个别 ROM 在无通知权限时会拒绝包 notification 内容，退化为最简通知
            Logs.w(TAG, "buildAlarm detail failed", t);
        }
        return finish(b);
    }

    /** 构建 Web 后台常驻通知（副标题显示局域网访问地址，点击进入 Web 设置页）。 */
    public static Notification buildWebAdmin(Context c, String subtitle) {
        Notification.Builder b = builder(c, false);
        try {
            b.setSmallIcon(R.mipmap.ic_launcher);
            b.setContentTitle("糖包音箱 · Web 后台");
            String body = subtitle == null || subtitle.length() == 0
                    ? "局域网浏览器可远程管理全部设置" : subtitle;
            b.setContentText(body);
            b.setOngoing(true);
            b.setOnlyAlertOnce(true);
            b.setAutoCancel(false);
            b.setShowWhen(false);

            Intent open = new Intent();
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.setClassName(c.getPackageName(), "com.xiaozhi.speaker.ui.settings.WebSettingsActivity");
            b.setContentIntent(PendingIntent.getActivity(c, 2, open, immu()));
        } catch (Throwable t) {
            Logs.w(TAG, "buildWebAdmin detail failed", t);
        }
        return finish(b);
    }

    // ---- 内部 ----

    private static Notification buildListening(Context c, String title, String text) {
        Notification.Builder b = builder(c, false);
        try {
            b.setSmallIcon(R.mipmap.ic_launcher);
            b.setContentTitle(title);
            if (text != null && text.length() > 0) {
                b.setContentText(text);
            }
            b.setOngoing(true);
            b.setOnlyAlertOnce(true);
            b.setAutoCancel(false);
            b.setShowWhen(false);

            // 点通知回主页（字符串跳转，不引入 UI 包编译期依赖）
            Intent open = new Intent();
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.setClassName(c.getPackageName(), "com.xiaozhi.speaker.ui.HomeActivity");
            b.setContentIntent(PendingIntent.getActivity(c, 0, open, immu()));

            // 「停止」按钮 → 服务自停
            Intent stop = new Intent(c, SpeakerService.class);
            stop.setAction(SpeakerService.ACTION_STOP);
            b.addAction(0, "停止", PendingIntent.getService(c, 1, stop, immu()));
        } catch (Throwable t) {
            Logs.w(TAG, "buildListening detail failed", t);
        }
        return finish(b);
    }

    /** 统一收尾：低优先级、静音、加色。 */
    @SuppressWarnings("deprecation")
    private static Notification finish(Notification.Builder b) {
        try {
            b.setPriority(Notification.PRIORITY_LOW);
            b.setSound(null);
            b.setVibrate(null);
        } catch (Throwable ignored) {
            // 26+ 的通道已接管声音/震动，老的 setter 个别 ROM 会拒绝
        }
        if (Build.VERSION.SDK_INT >= 21) {
            Api21.color(b);
        }
        return b.build();
    }

    private static Notification.Builder builder(Context c, boolean alarm) {
        if (Build.VERSION.SDK_INT >= 26) {
            return Api26.builder(c, alarm);
        }
        return new Notification.Builder(c);
    }

    private static int immu() {
        int f = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            f |= PendingIntent.FLAG_IMMUTABLE;
        }
        return f;
    }

    /** API 26+：通道与带通道的 Builder（隔离在内部类，避免 Dalvik 在 19/20 上校验失败）。 */
    private static final class Api26 {
        static void createChannels(Context c) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    CHANNEL, "常驻聆听", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("糖包音箱后台聆听状态");
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(ch);

            android.app.NotificationChannel al = new android.app.NotificationChannel(
                    CHANNEL_ALARM, "闹钟", NotificationManager.IMPORTANCE_LOW);
            al.setDescription("闹钟响铃（铃声由应用自行播放）");
            al.setShowBadge(false);
            al.setSound(null, null);
            al.enableVibration(false);
            nm.createNotificationChannel(al);
        }

        static Notification.Builder builder(Context c, boolean alarm) {
            return new Notification.Builder(c, alarm ? CHANNEL_ALARM : CHANNEL);
        }
    }

    /** API 21+：通知强调色。 */
    private static final class Api21 {
        static void color(Notification.Builder b) {
            b.setColor(ACCENT);
        }
    }
}
