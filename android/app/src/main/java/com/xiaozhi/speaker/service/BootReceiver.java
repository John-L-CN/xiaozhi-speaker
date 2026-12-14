package com.xiaozhi.speaker.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.xiaozhi.speaker.data.AlarmStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.util.Logs;

/**
 * 开机接收器：重启后把闹钟全部重排，并按用户设置恢复常驻聆听。
 *
 * <p>AlarmManager 的定时器在重启后全部丢失，不重排就等于闹钟全废；
 * 这一步必须最早做，所以放在 BOOT_COMPLETED 而不是等用户打开 App。
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "XZBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)
                && !"android.intent.action.MY_PACKAGE_REPLACED".equals(action)) {
            return;
        }
        try {
            AlarmStore.rescheduleAll(context);
        } catch (Throwable t) {
            // 精确闹钟权限被收回（Android 12+ SCHEDULE_EXACT_ALARM）/ files 目录 IO 失败
            Logs.w(TAG, "rescheduleAll failed", t);
        }
        try {
            if (Prefs.getBool(context, "web.enabled", true)) {
                com.xiaozhi.speaker.web.WebAdminService.sync(context);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "restore web admin rejected at boot", t);
        }
        boolean on;
        try {
            on = Prefs.serviceOn(context);
        } catch (Throwable t) {
            on = false;
        }
        if (!on) {
            return;
        }
        try {
            SpeakerService.start(context);
        } catch (Throwable t) {
            // Android 12+ 开机阶段不允许后台启动前台服务（ForegroundServiceStartNotAllowedException），
            // 只能记日志，等用户主动打开 App
            Logs.w(TAG, "restore service rejected at boot", t);
        }
    }
}
