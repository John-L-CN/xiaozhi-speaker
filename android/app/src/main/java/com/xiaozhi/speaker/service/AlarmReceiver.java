package com.xiaozhi.speaker.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.xiaozhi.speaker.data.Alarm;
import com.xiaozhi.speaker.data.AlarmStore;
import com.xiaozhi.speaker.util.Logs;

/**
 * 闹钟触发接收器：响铃 → 拉全屏界面 → 立刻排下一次。
 *
 * <p>AlarmManager 只在这里进一次，所有状态判断以 {@link AlarmStore} 为准
 * （用户可能在响铃前排定/关闭）。
 */
public class AlarmReceiver extends BroadcastReceiver {

    private static final String TAG = "XZAlarm";

    /** 与 {@code AlarmStore} 里 PendingIntent 的 action 一致。 */
    public static final String ACTION_ALARM = "com.xiaozhi.speaker.ALARM";
    private static final String EXTRA_ID = "alarm_id";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String id = intent.getStringExtra(EXTRA_ID);
        if (id == null || id.length() == 0) {
            return;
        }
        Alarm a;
        try {
            a = AlarmStore.get(context, id);
        } catch (Throwable t) {
            // alarms.json 读取失败（IO/文件损坏），没法判断是否启用，直接放弃本次
            Logs.w(TAG, "read alarm failed", t);
            return;
        }
        if (a == null) {
            return;
        }
        if (!a.enabled) {
            // 已被用户关闭（或上次响完的一次性闹钟）→ 不再响
            return;
        }

        // 1) 铃声 + 通知
        try {
            AlarmSoundService.start(context, id);
        } catch (Throwable t) {
            // 后台启动受限/系统禁止；界面仍会拉起，用户可从界面点停止
            Logs.w(TAG, "start sound service failed", t);
        }

        // 2) 全屏响铃界面（字符串切类，避免编译期依赖 ui 包）
        try {
            Intent ring = new Intent();
            ring.setClassName(context.getPackageName(), "com.xiaozhi.speaker.ui.alarm.RingActivity");
            ring.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ring.putExtra(EXTRA_ID, id);
            context.startActivity(ring);
        } catch (Throwable t) {
            // Android 10+ 禁止后台启动 Activity，或 RingActivity 未打进包
            Logs.w(TAG, "launch RingActivity failed", t);
        }

        // 3) 排下一次：规则由 Rust 重算；算不出下一次（仅一次且日期已过）就关掉
        try {
            if (a.skipNext) {
                // 「跳过下一次」是一次性的，已经跳过并响过，清标记再排期
                a.skipNext = false;
            }
            org.json.JSONObject info = AlarmStore.nextInfo(context, a, System.currentTimeMillis());
            if (info.optLong("nextAtMs", 0L) <= 0L) {
                a.enabled = false;
                AlarmStore.setEnabled(context, id, false);
            } else {
                AlarmStore.save(context, a);
            }
        } catch (Throwable t) {
            // AlarmManager 精确闹钟被 ROM 限制 / IO 失败
            Logs.w(TAG, "reschedule failed", t);
        }
    }
}
