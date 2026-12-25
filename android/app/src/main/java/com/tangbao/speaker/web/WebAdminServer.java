package com.tangbao.speaker.web;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.util.Logs;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Web 后台管理单例管理器：负责 HTTP 监听生命周期、鉴权 PIN 同步、mDNS 广播与状态变更通知。
 */
public final class WebAdminServer {

    private static final String TAG = "XZWeb";
    private static volatile WebAdminServer INSTANCE;

    public interface StatusListener {
        void onWebStatusChanged();
    }

    public static WebAdminServer get(Context c) {
        WebAdminServer s = INSTANCE;
        if (s != null) {
            return s;
        }
        synchronized (WebAdminServer.class) {
            if (INSTANCE == null) {
                INSTANCE = new WebAdminServer(c.getApplicationContext());
            }
            return INSTANCE;
        }
    }

    private final Context app;
    private final WebAuth auth = new WebAuth();
    private final WebStateHub hub;
    private final NsdHelper nsd;
    private final HttpServer http;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<StatusListener> listeners = new CopyOnWriteArrayList<StatusListener>();

    private volatile String lastError = "";
    private final Runnable reloadTask = new Runnable() {
        @Override
        public void run() {
            reloadNow();
        }
    };

    private WebAdminServer(Context app) {
        this.app = app;
        this.hub = WebStateHub.get(app);
        this.nsd = new NsdHelper(app);
        this.http = new HttpServer(new WebApiHandler(app, this, auth, hub));
    }

    public synchronized void syncFromPrefs() {
        hub.ensureStarted();
        boolean enabled = Prefs.getBool(app, "web.enabled", true);
        int port = WebConfigHelper.clampPort(Prefs.getInt(app, "web.port", 8080));
        String pin = Prefs.getString(app, "web.pin", "");
        auth.setPin(pin);

        if (!enabled) {
            stopInternal();
            notifyListeners();
            return;
        }
        if (http.isRunning() && http.boundPort() == port) {
            notifyListeners();
            return;
        }
        if (http.isRunning()) {
            stopInternal();
        }
        try {
            int bound = http.start(port, 10);
            lastError = "";
            nsd.register(bound);
            Logs.i(TAG, "Web Admin listening on " + primaryUrl() + " (all: " + allUrls() + ")");
        } catch (Throwable t) {
            lastError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            Logs.w(TAG, "Web Admin failed to start on port " + port, t);
        }
        notifyListeners();
    }

    public synchronized void reloadNow() {
        stopInternal();
        syncFromPrefs();
        WebAdminService.sync(app);
    }

    /** 延迟重建 HTTP 服务，确保改端口/开关的响应先写回浏览器后再切换套接字。 */
    public void scheduleReload(long delayMs) {
        main.removeCallbacks(reloadTask);
        main.postDelayed(reloadTask, Math.max(100L, delayMs));
    }

    public synchronized void stop() {
        main.removeCallbacks(reloadTask);
        stopInternal();
        notifyListeners();
    }

    private void stopInternal() {
        nsd.unregister();
        http.stop();
    }

    public boolean isRunning() {
        return http.isRunning();
    }

    public int boundPort() {
        return http.boundPort();
    }

    public String lastError() {
        return lastError == null ? "" : lastError;
    }

    public String primaryUrl() {
        int p = http.boundPort();
        if (p <= 0) {
            p = WebConfigHelper.clampPort(Prefs.getInt(app, "web.port", 8080));
        }
        return NetUtil.primaryUrl(p);
    }

    public List<String> allUrls() {
        int p = http.boundPort();
        if (p <= 0) {
            p = WebConfigHelper.clampPort(Prefs.getInt(app, "web.port", 8080));
        }
        return NetUtil.urls(p);
    }

    public void addListener(StatusListener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public void removeListener(StatusListener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        for (StatusListener l : listeners) {
            try {
                l.onWebStatusChanged();
            } catch (Throwable ignored) {
            }
        }
    }
}
