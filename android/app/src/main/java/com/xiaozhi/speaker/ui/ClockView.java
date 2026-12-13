package com.xiaozhi.speaker.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.Theme;

import java.util.Calendar;
import java.util.Locale;

/**
 * 主页时钟：超细体 HH:mm + 中文日期/星期，直接 Canvas 绘制。
 *
 * <p>为什么不用 TextView：TextView 在 WRAP_CONTENT + 大字号 + 自定义字重下，
 * measure 与 draw 的字宽偶尔不一致（实测 162px 字号量出 287px、绘出却更宽），
 * 结果就是“00:33”被裁成“00:3”。自绘后宽度完全由 {@link Paint#measureText} 决定，
 * 并且能按可用宽度自动缩字，横屏窄设备也不会裁字。
 */
public class ClockView extends View {

    private static final String[] WEEK = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};

    private final Paint pTime = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDate = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean h24 = true;
    private String style = "hero";
    private String timeText = "--:--";
    private String dateText = "";
    private int lastMinuteOfDay = -1;
    private int lastDayKey = -1;
    private float timeAlpha = 1f;
    private ValueAnimator fade;

    public ClockView(Context c) {
        super(c);
        setWillNotDraw(false);
        pTime.setTypeface(Theme.clock());
        pTime.setColor(Theme.TEXT);
        pTime.setTextAlign(Paint.Align.LEFT);
        pTime.setSubpixelText(true);
        pDate.setTypeface(Theme.medium());
        pDate.setColor(Theme.TEXT_DIM);
        pDate.setTextAlign(Paint.Align.LEFT);
        pDate.setSubpixelText(true);
        applyStyle();
        tick();
    }

    public void set24h(boolean on) {
        if (h24 == on) {
            return;
        }
        h24 = on;
        lastMinuteOfDay = -1;
        tick();
    }

    public void setStyle(String s) {
        String next = "minimal".equals(s) ? "minimal" : "hero";
        style = next;
        applyStyle();
        lastMinuteOfDay = -1;
        lastDayKey = -1;
        tick();
        requestLayout();
    }

    public String style() {
        return style;
    }

    public boolean isMinimal() {
        return "minimal".equals(style);
    }

    /** 12 小时制下的中文半天标识（HomeActivity 的天气行会用到）。 */
    public String amPmLabel() {
        if (h24) {
            return "";
        }
        Calendar now = Calendar.getInstance();
        return now.get(Calendar.AM_PM) == Calendar.AM ? "上午" : "下午";
    }

    private void applyStyle() {
        if (isMinimal()) {
            pTime.setTextSize(Theme.sp(Theme.T_TITLE));
            pDate.setTextSize(Theme.sp(Theme.T_SUB));
        } else {
            // 按屏高等比缩放：1080p 横屏不压到状态球，720p 也不至于太小
            int hDp = Math.round(getResources().getDisplayMetrics().heightPixels
                    / Math.max(1f, Theme.dp(1f)));
            float scale = Math.min(1f, Math.max(0.58f, hDp / 560f));
            pTime.setTextSize(Theme.sp(Theme.T_HERO * scale));
            pDate.setTextSize(Theme.sp(Theme.T_HEAD));
        }
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int wMode = MeasureSpec.getMode(wSpec);
        int wSize = MeasureSpec.getSize(wSpec);
        String sample = h24 ? "00:00" : "12:00";
        float textW = pTime.measureText(sample);
        // 可用宽度不足时缩字，绝不裁字
        if (wMode != MeasureSpec.UNSPECIFIED && textW > wSize && textW > 0) {
            float size = pTime.getTextSize() * (wSize / textW) * 0.98f;
            pTime.setTextSize(size);
            textW = pTime.measureText(sample);
        }
        float timeH = pTime.getFontMetrics().descent - pTime.getFontMetrics().ascent;
        float dateH = pDate.getFontMetrics().descent - pDate.getFontMetrics().ascent;
        int width = (int) Math.ceil(Math.max(textW, pDate.measureText(dateText)) + 2);
        int height = (int) Math.ceil(timeH + Theme.dp(6f) + dateH);
        if (wMode == MeasureSpec.EXACTLY) {
            width = wSize;
        }
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float y = -pTime.getFontMetrics().ascent;
        pTime.setAlpha(Math.round(255 * timeAlpha));
        canvas.drawText(timeText, 0, y, pTime);
        float dy = y + pTime.getFontMetrics().descent + Theme.dp(6f) - pDate.getFontMetrics().ascent;
        canvas.drawText(dateText, 0, dy, pDate);
    }

    /** 由 Activity 的单一 Handler 驱动（约每 500ms 一次），只在文本变化时重绘/淡入。 */
    public void tick() {
        Calendar now = Calendar.getInstance();
        int minuteOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        int dayKey = now.get(Calendar.YEAR) * 1000 + now.get(Calendar.DAY_OF_YEAR);

        boolean changed = false;
        if (minuteOfDay != lastMinuteOfDay) {
            lastMinuteOfDay = minuteOfDay;
            String t = formatTime(now);
            if (!t.equals(timeText)) {
                timeText = t;
                changed = true;
                startFade();
            }
        }
        if (dayKey != lastDayKey) {
            lastDayKey = dayKey;
            String d = formatDate(now);
            if (!d.equals(dateText)) {
                dateText = d;
                changed = true;
            }
        }
        if (changed) {
            requestLayout();
            invalidate();
        }
    }

    private void startFade() {
        if (fade != null) {
            fade.cancel();
        }
        fade = ValueAnimator.ofFloat(0.55f, 1f);
        fade.setDuration(Theme.DUR + 120);
        fade.setInterpolator(new DecelerateInterpolator(1.4f));
        fade.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                timeAlpha = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        fade.start();
    }

    /** 直接读一次配置并渲染（首次进入时用，避免第一帧空白）。 */
    public void applyConfig() {
        Context c = getContext();
        h24 = Prefs.getBool(c, "ui.clock24h", true);
        style = "minimal".equals(Prefs.getString(c, "ui.clockStyle", "hero")) ? "minimal" : "hero";
        applyStyle();
        lastMinuteOfDay = -1;
        lastDayKey = -1;
        tick();
        requestLayout();
        invalidate();
    }

    private String formatTime(Calendar now) {
        int h = now.get(Calendar.HOUR_OF_DAY);
        int m = now.get(Calendar.MINUTE);
        if (h24) {
            return String.format(Locale.US, "%02d:%02d", h, m);
        }
        int h12 = h % 12;
        if (h12 == 0) {
            h12 = 12;
        }
        return String.format(Locale.US, "%d:%02d", h12, m);
    }

    private String formatDate(Calendar now) {
        int mo = now.get(Calendar.MONTH) + 1;
        int d = now.get(Calendar.DAY_OF_MONTH);
        String week = WEEK[now.get(Calendar.DAY_OF_WEEK) - 1];
        String base = mo + "月" + d + "日 " + week;
        if (h24) {
            return base;
        }
        String half = now.get(Calendar.AM_PM) == Calendar.AM ? "上午" : "下午";
        return half + " · " + base;
    }
}
