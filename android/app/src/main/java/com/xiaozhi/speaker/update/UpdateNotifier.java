package com.xiaozhi.speaker.update;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.xiaozhi.speaker.R;
import com.xiaozhi.speaker.util.Logs;

/**
 * 自动更新下载完成通知：点击直接打开「关于与自检」里的更新入口。
 */
final class UpdateNotifier {

    private static final String TAG = "XZUpdateNotify";
    private static final String CHANNEL = "xiaozhi_update";
    private static final int ID_UPDATE = 1004;

    private UpdateNotifier() {
    }

    static void notifyReady(Context c, String version) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                Api26.ensureChannel(nm);
                b = Api26.builder(c);
            } else {
                b = new Notification.Builder(c);
            }
            b.setSmallIcon(R.mipmap.ic_launcher);
            b.setContentTitle("糖包音箱 · 发现新版本 v" + version);
            b.setContentText("已通过国内镜像下载，点击打开安装");
            b.setAutoCancel(true);
            b.setOnlyAlertOnce(true);
            b.setShowWhen(true);

            Intent open = new Intent();
            open.setClassName(c.getPackageName(), "com.xiaozhi.speaker.ui.settings.AboutActivity");
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.putExtra("from_update", true);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            b.setContentIntent(PendingIntent.getActivity(c, ID_UPDATE, open, flags));
            try {
                b.setPriority(Notification.PRIORITY_DEFAULT);
            } catch (Throwable ignored) {
            }
            nm.notify(ID_UPDATE, b.build());
            Logs.i(TAG, "下载完成通知已发出: v" + version);
        } catch (Throwable t) {
            // Android 13+ 未授予通知权限时静默失败，更新仍可从关于页安装
            Logs.w(TAG, "更新通知发送失败", t);
        }
    }

    @TargetApi(26)
    private static final class Api26 {
        static void ensureChannel(NotificationManager nm) {
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    CHANNEL, "应用更新", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("新版安装包下载完成后提醒安装");
            nm.createNotificationChannel(ch);
        }

        static Notification.Builder builder(Context c) {
            return new Notification.Builder(c, CHANNEL);
        }
    }
}
