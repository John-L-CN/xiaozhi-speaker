package com.xiaozhi.speaker.web;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.Notifier;
import com.xiaozhi.speaker.util.Logs;

/**
 * 独立轻量前台服务：保持内置 Web 后台在息屏/未开启语音聆听时仍可稳定响应局域网请求。
 */
public class WebAdminService extends Service {

    private static final String TAG = "XZWebSvc";
    private static final String ACTION_SYNC = "com.xiaozhi.speaker.web.SYNC";
    private static volatile boolean RUNNING;

    private final WebAdminServer.StatusListener listener = new WebAdminServer.StatusListener() {
        @Override
        public void onWebStatusChanged() {
            updateNotification();
        }
    };

    public static void sync(Context c) {
        if (c == null) {
            return;
        }
        Context app = c.getApplicationContext();
        boolean enabled = Prefs.getBool(app, "web.enabled", true);
        if (!enabled) {
            WebAdminServer.get(app).stop();
            try {
                app.stopService(new Intent(app, WebAdminService.class));
            } catch (Throwable ignored) {
            }
            return;
        }
        WebAdminServer.get(app).syncFromPrefs();
        Intent i = new Intent(app, WebAdminService.class).setAction(ACTION_SYNC);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Api26.startForegroundService(app, i);
            } else {
                app.startService(i);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "start WebAdminService rejected (http server still runs in app process)", t);
        }
    }

    public static boolean isRunning() {
        return RUNNING;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        RUNNING = true;
        Notifier.createChannel(this);
        WebAdminServer.get(this).addListener(listener);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Prefs.getBool(this, "web.enabled", true)) {
            WebAdminServer.get(this).stop();
            stopSelf();
            return START_NOT_STICKY;
        }
        WebAdminServer.get(this).syncFromPrefs();
        enterForeground();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        WebAdminServer.get(this).removeListener(listener);
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private void enterForeground() {
        try {
            Notification n = buildCurrentNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                Api34.startWithType(this, n);
            } else {
                startForeground(Notifier.ID_WEB, n);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "enterForeground failed", t);
        }
    }

    private void updateNotification() {
        if (!RUNNING) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(Notifier.ID_WEB, buildCurrentNotification());
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildCurrentNotification() {
        WebAdminServer srv = WebAdminServer.get(this);
        String sub = srv.isRunning()
                ? ("请用浏览器访问 " + srv.primaryUrl())
                : (srv.lastError().length() > 0 ? ("启动失败：" + srv.lastError()) : "正在启动…");
        return Notifier.buildWebAdmin(this, sub);
    }

    private static final class Api26 {
        static void startForegroundService(Context c, Intent i) {
            c.startForegroundService(i);
        }
    }

    private static final class Api34 {
        static void startWithType(WebAdminService s, Notification n) {
            s.startForeground(Notifier.ID_WEB, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        }
    }
}
