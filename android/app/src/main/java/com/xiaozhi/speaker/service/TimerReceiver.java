package com.xiaozhi.speaker.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.xiaozhi.speaker.util.Logs;

/**
 * 倒计时到点接收器：响铃 → 拉全屏界面 → 用系统 TTS 念一句「时间到」。
 *
 * <p>为什么不复用 {@link AlarmReceiver}：那个接收器的一切判断都以
 * {@link com.xiaozhi.speaker.data.AlarmStore} 为准（读 id → 查闹钟 → 检查 enabled），
 * 而倒计时是临时事件，不该写进用户的闹钟列表。这里的 label 直接从 Intent extra 里取，
 * 响铃本身仍然复用 {@link AlarmSoundService}（系统铃声 + 渐强 + 震动一条龙）。
 */
public class TimerReceiver extends BroadcastReceiver {

    private static final String TAG = "XZTimer";

    /** 与 {@link SkillRouter} 排 PendingIntent 时用的 action 一致。 */
    public static final String ACTION_TIMER = "com.xiaozhi.speaker.TIMER";

    private static final String EXTRA_ID = "alarm_id";
    private static final String EXTRA_LABEL = "timer_label";
    /** 全屏响铃页（字符串类名，避免编译期依赖 ui 包）。 */
    private static final String RING_ACTIVITY = "com.xiaozhi.speaker.ui.alarm.RingActivity";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String id = intent.getStringExtra(EXTRA_ID);
        if (id == null || id.length() == 0) {
            // 没有 id 也要响：拿一个固定值，AlarmSoundService 会按默认参数响铃
            id = "timer";
        }
        String label = intent.getStringExtra(EXTRA_LABEL);
        if (label == null) {
            label = "";
        }

        // 1) 铃声（timer 不在闹钟仓库里 → 走系统闹钟铃声 + 默认渐强/震动）
        try {
            AlarmSoundService.start(context, id);
        } catch (Throwable t) {
            // 后台启动受限/系统禁止；界面仍会拉起，用户可从界面点停止
            Logs.w(TAG, "start sound service failed", t);
        }

        // 2) 全屏界面（带 timer_label 的 extra；RingActivity 读不到就显示「闹钟」）
        try {
            Intent ring = new Intent();
            ring.setClassName(context.getPackageName(), RING_ACTIVITY);
            ring.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ring.putExtra(EXTRA_ID, id);
            ring.putExtra(EXTRA_LABEL, label);
            context.startActivity(ring);
        } catch (Throwable t) {
            // Android 10+ 禁止后台启动 Activity，或 RingActivity 未打进包
            Logs.w(TAG, "launch RingActivity failed", t);
        }

        // 3) 念一句（系统 TTS，媒体流；引擎不可用则静默）
        try {
            String say = label.length() > 0 ? "时间到，" + label : "时间到";
            SkillTts.get(context).speak(say);
        } catch (Throwable t) {
            Logs.w(TAG, "tts announce failed", t);
        }

        // 4) 清掉登记簿里这一条，免得「取消计时」还去取消一个已经响过的
        try {
            SkillRouter.onTimerFired(context, id);
        } catch (Throwable t) {
            Logs.w(TAG, "timer bookkeeping failed", t);
        }
    }
}
