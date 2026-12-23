package com.tangbao.speaker.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.ui.kit.Theme;

import java.util.Calendar;
import java.util.Locale;

/**
 * 主页时钟：苹果风极简居中排版，按可用宽高自适应缩放，绝不溢出或裁切。
 */
public class ClockView extends View {

    private static final String[] WEEK = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};

    private final Paint pTime = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDate = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean h24 = true;
    private boolean compact = false;
    /** 用户缩放百分比（0.6~1.8，1.0 = 默认），叠加在自适应字号之上。 */
    private float userScale = 1f;
    private boolean onWallpaper = false;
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
        pTime.setTextAlign(Paint.Align.CENTER);
        pTime.setSubpixelText(true);
        pDate.setTypeface(Theme.medium());
        pDate.setColor(Theme.TEXT_DIM);
        pDate.setTextAlign(Paint.Align.CENTER);
        pDate.setSubpixelText(true);
        applyStyle();
        tick();
    }

    public void refreshTheme() {
        updateTextPaints();
        invalidate();
    }

    public void setCompact(boolean on) {
        if (compact == on) {
            return;
        }
        compact = on;
        applyStyle();
        requestLayout();
        invalidate();
    }

    public void setOnWallpaper(boolean on) {
        if (onWallpaper == on) {
            return;
        }
        onWallpaper = on;
        updateTextPaints();
        invalidate();
    }

    private void updateTextPaints() {
        if (onWallpaper) {
            pTime.setColor(0xFFFFFFFF);
            pDate.setColor(0xE0F5F5F7);
            pTime.setShadowLayer(Theme.dp(6f), 0f, Theme.dp(1.5f), 0x8C000000);
            pDate.setShadowLayer(Theme.dp(4f), 0f, Theme.dp(1f), 0x8C000000);
        } else {
            pTime.setColor(Theme.TEXT);
            pDate.setColor(Theme.TEXT_DIM);
            pTime.clearShadowLayer();
            pDate.clearShadowLayer();
        }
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
        style = "minimal".equals(s) ? "minimal" : "hero";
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

    /** 12 小时制下的中文半天标识。 */
    public String amPmLabel() {
        if (h24) {
            return "";
        }
        Calendar now = Calendar.getInstance();
        return now.get(Calendar.AM_PM) == Calendar.AM ? "上午" : "下午";
    }

    /** 水平和垂直位置：left/center/right + 垂直偏移（dp，正数向下）。 */
    public void setPlacement(String align, int offsetYDp) {
        android.view.ViewGroup.LayoutParams raw = getLayoutParams();
        if (!(raw instanceof android.widget.LinearLayout.LayoutParams)) {
            return;
        }
        android.widget.LinearLayout.LayoutParams lp = (android.widget.LinearLayout.LayoutParams) raw;
        // WRAP_CONTENT 才能让 gravity 生效（MATCH_PARENT 下 gravity 无意义）
        lp.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
        lp.gravity = "left".equals(align) ? android.view.Gravity.START
                : ("right".equals(align) ? android.view.Gravity.END
                : android.view.Gravity.CENTER_HORIZONTAL);
        lp.topMargin = (int) (Theme.dp(1f) * offsetYDp);
        setLayoutParams(lp);
        requestLayout();
    }

    private void applyStyle() {
        int hDp = Math.round(getResources().getDisplayMetrics().heightPixels / Math.max(1f, Theme.dp(1f)));
        if (isMinimal()) {
            float sz = compact ? Math.min(44f, Math.max(30f, hDp * 0.085f))
                    : Math.min(54f, Math.max(36f, hDp * 0.11f));
            pTime.setTextSize(Theme.sp(sz));
            pDate.setTextSize(Theme.sp(compact ? 12f : Theme.T_SUB));
        } else {
            float scale = compact
                    ? Math.min(0.68f, Math.max(0.45f, hDp / 700f))
                    : Math.min(1f, Math.max(0.56f, hDp / 580f));
            pTime.setTextSize(Theme.sp(Theme.T_HERO * scale));
            pDate.setTextSize(Theme.sp(compact ? 14.5f : Theme.T_HEAD));
        }
        if (userScale != 1f) {
            pTime.setTextSize(pTime.getTextSize() * userScale);
            pDate.setTextSize(pDate.getTextSize() * userScale);
        }
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        applyStyle();
        int wMode = MeasureSpec.getMode(wSpec);
        int wSize = MeasureSpec.getSize(wSpec);
        int hMode = MeasureSpec.getMode(hSpec);
        int hSize = MeasureSpec.getSize(hSpec);

        String sample = h24 ? "00:00" : "12:00";
        if (wMode != MeasureSpec.UNSPECIFIED && wSize > 0) {
            float textW = pTime.measureText(sample);
            float maxW = wSize * 0.90f;
            if (textW > maxW && textW > 0) {
                pTime.setTextSize(Math.max(Theme.sp(28f), pTime.getTextSize() * (maxW / textW)));
            }
        }
        if (hMode != MeasureSpec.UNSPECIFIED && hSize > 0) {
            float gap = Theme.dp(8f);
            float timeH = pTime.getFontMetrics().descent - pTime.getFontMetrics().ascent;
            float dateH = pDate.getFontMetrics().descent - pDate.getFontMetrics().ascent;
            float maxH = Math.max(Theme.dp(48f), hSize * 0.86f);
            if (timeH + gap + dateH > maxH && timeH > 0) {
                float availTime = Math.max(Theme.dp(28f), maxH - gap - dateH);
                pTime.setTextSize(Math.max(Theme.sp(26f), pTime.getTextSize() * (availTime / timeH)));
            }
        }

        float finalTimeW = pTime.measureText(sample);
        float finalDateW = pDate.measureText(dateText);
        float timeH = pTime.getFontMetrics().descent - pTime.getFontMetrics().ascent;
        float dateH = pDate.getFontMetrics().descent - pDate.getFontMetrics().ascent;

        int desiredW = (int) Math.ceil(Math.max(finalTimeW, finalDateW) + Theme.dp(16f));
        int desiredH = (int) Math.ceil(timeH + Theme.dp(8f) + dateH + Theme.dp(4f));

        int width = wMode == MeasureSpec.EXACTLY ? wSize : (wMode == MeasureSpec.AT_MOST ? Math.min(wSize, desiredW) : desiredW);
        int height = hMode == MeasureSpec.EXACTLY ? hSize : (hMode == MeasureSpec.AT_MOST ? Math.min(hSize, desiredH) : desiredH);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        updateTextPaints();
        float cx = getWidth() / 2f;
        float timeH = pTime.getFontMetrics().descent - pTime.getFontMetrics().ascent;
        float dateH = pDate.getFontMetrics().descent - pDate.getFontMetrics().ascent;
        float contentH = timeH + Theme.dp(6f) + dateH;
        float topOffset = Math.max(Theme.dp(2f), (getHeight() - contentH) * 0.5f);
        float y = topOffset - pTime.getFontMetrics().ascent;
        pTime.setAlpha(Math.round(255 * timeAlpha));
        canvas.drawText(timeText, cx, y, pTime);
        float dy = y + pTime.getFontMetrics().descent + Theme.dp(6f) - pDate.getFontMetrics().ascent;
        canvas.drawText(dateText, cx, dy, pDate);
    }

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
        fade = ValueAnimator.ofFloat(0.65f, 1f);
        fade.setDuration(Theme.DUR);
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

    public void applyConfig() {
        Context c = getContext();
        float sc = Prefs.getFloat(c, "ui.clockScale", 1.0f);
        userScale = Math.max(0.6f, Math.min(1.8f, sc));
        setPlacement(Prefs.getString(c, "ui.clockAlign", "center"),
                Prefs.getInt(c, "ui.clockOffsetY", 0));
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
