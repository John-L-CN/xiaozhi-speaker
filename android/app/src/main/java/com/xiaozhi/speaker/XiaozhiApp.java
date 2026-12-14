package com.xiaozhi.speaker;

import android.app.Application;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.web.WebAdminServer;
import com.xiaozhi.speaker.web.WebStateHub;

/**
 * 应用入口：初始化事件汇总中心并在启用时拉起内置 Web 后台监听，
 * 确保无屏/不可触摸设备上电打开 App 即具备局域网可管理能力。
 */
public class XiaozhiApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        WebStateHub.get(this).ensureStarted();
        if (Prefs.getBool(this, "web.enabled", true)) {
            WebAdminServer.get(this).syncFromPrefs();
        }
    }
}
