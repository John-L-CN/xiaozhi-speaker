package com.xiaozhi.speaker.ui.alarm;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.data.Alarm;
import com.xiaozhi.speaker.data.AlarmStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.AlarmSoundService;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

import org.json.JSONObject;

import java.util.Locale;

/** 全屏响铃页：超大时间 + 贪睡 / 停止两个大圆钮，可选天气播报。 */
public class RingActivity extends Activity {

    /** 用字符串类名排贪睡一次性闹钟，避免与 service 包编译期耦合。 */
    private static final String RECEIVER_CLASS = "com.xiaozhi.speaker.service.AlarmReceiver";
    private static final String ACTION_RING = "com.xiaozhi.speaker.ALARM";

    private String alarmId = "";
    private Alarm alarm;

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private String pendingSpeak;

    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Theme.apply(this);
        Theme.applySystemBars(this);
        Ui.fullscreen(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        // 音量键只调闹钟音量，不拦截按键、不因此停声
        setVolumeControlStream(AudioManager.STREAM_ALARM);

        alarmId = getIntent() == null ? "" : getIntent().getStringExtra("alarm_id");
        if (alarmId == null) {
            alarmId = "";
        }
        alarm = AlarmStore.get(this, alarmId);

        setContentView(buildRoot());

        // 铃声与渐强由服务负责；本页不重复震动/播放
        AlarmSoundService.start(this, alarmId);

        if (alarm != null && alarm.speakWeather) {
            speakWeather();
        }
    }

    // ---------------- 界面 ----------------

    private View buildRoot() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Theme.BG);

        LinearLayout col = Ui.column(this);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(Ui.dp(32), Ui.dp(24), Ui.dp(32), Ui.dp(24));
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        boolean h24 = Prefs.getBool(this, "ui.clock24h", true);
        String time = alarm != null ? alarm.timeText(h24) : nowText(h24);
        TextView clock = Ui.text(this, time, 110f, Theme.TEXT, Theme.thin());
        clock.setGravity(Gravity.CENTER);
        clock.setSingleLine(true);
        col.addView(clock, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        String label = alarm != null && alarm.label != null && alarm.label.length() > 0
                ? alarm.label : "闹钟";
        TextView sub = Ui.text(this, label, Theme.T_TITLE, Theme.TEXT_DIM, Theme.light());
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(2);
        col.addView(sub, slp);

        // 中部弹性留白
        View spacer = new View(this);
        col.addView(spacer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        int snooze = alarm != null && alarm.snoozeMin > 0 ? alarm.snoozeMin : 9;

        LinearLayout btns = Ui.row(this);
        btns.setGravity(Gravity.CENTER);
        RingButton snoozeBtn = new RingButton(this, "贪睡", snooze + " 分钟", Theme.CARD_HI);
        snoozeBtn.setClickable(true);
        snoozeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                snooze();
            }
        });
        LinearLayout.LayoutParams blp = Ui.llp(Ui.dp(108), Ui.dp(108));
        blp.rightMargin = Ui.dp(24);
        btns.addView(snoozeBtn, blp);

        RingButton stopBtn = new RingButton(this, "停止", null, Theme.RED);
        stopBtn.setClickable(true);
        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopRing();
            }
        });
        btns.addView(stopBtn, Ui.llp(Ui.dp(108), Ui.dp(108)));

        col.addView(btns, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        View bottomSpace = new View(this);
        col.addView(bottomSpace, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(24)));
        return root;
    }

    private String nowText(boolean h24) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        if (h24) {
            return String.format(Locale.US, "%02d:%02d",
                    c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
        }
        int h = c.get(java.util.Calendar.HOUR);
        if (h == 0) {
            h = 12;
        }
        return String.format(Locale.US, "%d:%02d %s", h, c.get(java.util.Calendar.MINUTE),
                c.get(java.util.Calendar.AM_PM) == java.util.Calendar.AM ? "AM" : "PM");
    }

    // ---------------- 动作 ----------------

    private void stopRing() {
        AlarmSoundService.stop(this);
        finish();
    }

    private void snooze() {
        int min = alarm != null && alarm.snoozeMin > 0 ? alarm.snoozeMin : 9;
        long at = System.currentTimeMillis() + min * 60000L;

        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            PendingIntent pi = snoozeIntent();
            try {
                if (Build.VERSION.SDK_INT >= 23) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
                }
            } catch (Throwable t) {
                // 部分 ROM 限制精确闹钟，退化为非精确
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            }
        }
        AlarmSoundService.stop(this);
        finish();
    }

    /**
     * 排一次贪睡触发：requestCode 与常规闹钟不同，不覆盖原排期。
     *
     * <p>重复闹钟走 {@link #RECEIVER_CLASS}（它响铃后会自动重排下一次）；
     * 「仅一次」闹钟在首次响铃时已被接收器置 enabled=false，再投递接收器会被直接丢弃，
     * 所以这里直接拉起本页——同样只响一次、同样带 alarm_id，且不改动用户数据。
     */
    private PendingIntent snoozeIntent() {
        boolean repeating = alarm != null && alarm.repeat != null && alarm.repeat.length > 0;
        int rc = ("snooze:" + alarmId).hashCode();
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        Intent i = new Intent();
        if (repeating) {
            i.setClassName(this, RECEIVER_CLASS);
            i.setAction(ACTION_RING);
            i.putExtra("alarm_id", alarmId);
            return PendingIntent.getBroadcast(this, rc, i, flags);
        }
        i.setClassName(this, "com.xiaozhi.speaker.ui.alarm.RingActivity");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra("alarm_id", alarmId);
        return PendingIntent.getActivity(this, rc, i, flags);
    }

    @Override
    public void onBackPressed() {
        // 返回键等价于停止，避免熄屏后铃声继续
        stopRing();
    }

    // ---------------- 天气播报 ----------------

    private void speakWeather() {
        JSONObject cfg = Prefs.config(this);
        JSONObject w = cfg.optJSONObject("weather");
        String city = w != null ? w.optString("city", "北京") : "北京";
        if (city.length() == 0) {
            city = "北京";
        }
        String desc = w != null ? w.optString("desc", "") : "";
        double high = w != null ? w.optDouble("high", Double.NaN) : Double.NaN;
        double low = w != null ? w.optDouble("low", Double.NaN) : Double.NaN;
        double temp = w != null ? w.optDouble("temp", Double.NaN) : Double.NaN;

        String text;
        if (!Double.isNaN(low) && !Double.isNaN(high)) {
            text = "早上好，今天" + city + desc + "，最低 " + Math.round(low)
                    + " 度，最高 " + Math.round(high) + " 度。";
        } else if (!Double.isNaN(temp)) {
            text = "早上好，今天" + city + desc + "，" + Math.round(temp) + " 度。";
        } else {
            text = "早上好，今天" + city + "，出门前记得看看天气。";
        }
        speak(text);
    }

    private void speak(final String text) {
        if (tts != null) {
            if (ttsReady) {
                try {
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null);
                } catch (Throwable ignored) {
                }
            }
            return;
        }
        pendingSpeak = text;
        try {
            tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    if (status != TextToSpeech.SUCCESS || tts == null) {
                        // 引擎不可用：静默跳过，不影响响铃
                        pendingSpeak = null;
                        return;
                    }
                    try {
                        tts.setLanguage(Locale.CHINA);
                    } catch (Throwable ignored) {
                    }
                    try {
                        tts.setSpeechRate(0.95f);
                    } catch (Throwable ignored) {
                    }
                    ttsReady = true;
                    if (pendingSpeak != null) {
                        try {
                            tts.speak(pendingSpeak, TextToSpeech.QUEUE_FLUSH, null);
                        } catch (Throwable ignored) {
                        }
                        pendingSpeak = null;
                    }
                }
            });
        } catch (Throwable t) {
            tts = null;
            pendingSpeak = null;
        }
    }

    @Override
    protected void onDestroy() {
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Throwable ignored) {
            }
            tts = null;
        }
        ttsReady = false;
        super.onDestroy();
    }

    /** 圆形大按钮：标题 + 可选副标题，按下时整体变暗。 */
    private static class RingButton extends View {

        private final String title;
        private final String sub;
        private final int fill;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        RingButton(Context c, String title, String sub, int fill) {
            super(c);
            this.title = title;
            this.sub = sub;
            this.fill = fill;
            setClickable(true);
            setFocusable(true);
        }

        @Override
        protected void onMeasure(int w, int h) {
            int size = Math.min(MeasureSpec.getSize(w), MeasureSpec.getSize(h));
            if (size <= 0) {
                size = Ui.dp(108);
            }
            setMeasuredDimension(size, size);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = Math.min(getWidth(), getHeight()) / 2f - Ui.dp(2);

            // 轻阴影（21+ 由 elevation 负责，这里补一层内圈高光）
            p.setStyle(Paint.Style.FILL);
            p.setColor(Theme.HAIRLINE);
            canvas.drawCircle(cx, cy, r, p);

            p.setColor(isPressed() ? Theme.mix(fill, 0xFF000000, 0.22f) : fill);
            canvas.drawCircle(cx, cy, r - Ui.dp(1), p);

            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Theme.medium());
            p.setTextSize(Theme.sp(21));
            p.setColor(0xFFFFFFFF);
            Paint.FontMetrics fm = p.getFontMetrics();
            float ty = cy + (sub == null ? -(fm.ascent + fm.descent) / 2f
                    : -Ui.dp(7) - (fm.ascent + fm.descent) / 2f);
            canvas.drawText(title, cx, ty, p);

            if (sub != null) {
                p.setTypeface(Theme.regular());
                p.setTextSize(Theme.sp(12));
                p.setColor(Theme.alpha(0xFFFFFFFF, 0.82f));
                Paint.FontMetrics fm2 = p.getFontMetrics();
                canvas.drawText(sub, cx, cy + Ui.dp(14) - (fm2.ascent + fm2.descent) / 2f, p);
            }
            p.setTextAlign(Paint.Align.LEFT);
        }
    }
}
