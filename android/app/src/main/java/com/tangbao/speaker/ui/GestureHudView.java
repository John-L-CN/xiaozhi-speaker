package com.tangbao.speaker.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Ui;

/**
 * 苹果控制中心风浮动胶囊 HUD：用于滑动调节亮度/音量时的实时百分比与进度条反馈。
 *
 * <p>纯 Canvas 绘制，兼容 API 19，不拦截触摸，拖动结束后自动淡出。</p>
 */
public class GestureHudView extends View {

    private static final long AUTO_HIDE_DELAY_MS = 900L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF cardRect = new RectF();
    private final RectF trackRect = new RectF();
    private final RectF fillRect = new RectF();

    private int mode = ScreenSwipeGesture.ZONE_NONE;
    private float progress = 0f;
    private int percent = 0;

    private final Runnable hideTask = new Runnable() {
        @Override
        public void run() {
            animate().cancel();
            animate()
                    .alpha(0f)
                    .setDuration(Theme.DUR)
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            setVisibility(View.GONE);
                        }
                    })
                    .start();
        }
    };

    public GestureHudView(Context c) {
        super(c);
        setClickable(false);
        setFocusable(false);
        strokePaint.setStyle(Paint.Style.STROKE);
        textPaint.setTextAlign(Paint.Align.RIGHT);
        textPaint.setTypeface(Theme.medium());
        applyTheme();
        setAlpha(0f);
        setVisibility(View.GONE);
    }

    public void applyTheme() {
        bgPaint.setColor(Theme.isDark() ? Theme.alpha(Theme.CARD, 0.92f) : Theme.alpha(Theme.CARD, 0.96f));
        strokePaint.setColor(Theme.isDark() ? Theme.alpha(0xFFFFFFFF, 0.16f) : Theme.STROKE_STRONG);
        strokePaint.setStrokeWidth(Theme.dp(1f));
        trackPaint.setColor(Theme.CONTROL_BG);
        textPaint.setColor(Theme.TEXT);
        textPaint.setTextSize(Theme.sp(Theme.T_SUB));
        invalidate();
    }

    /**
     * 更新并展示胶囊 HUD。
     *
     * @param zone    {@link ScreenSwipeGesture#ZONE_BRIGHTNESS} 或 {@link ScreenSwipeGesture#ZONE_VOLUME}
     * @param ratio   进度比例 [0, 1]
     * @param pct     显示百分比 [0, 100]
     */
    public void showValue(int zone, float ratio, int pct) {
        ui.removeCallbacks(hideTask);
        mode = zone;
        progress = Math.max(0f, Math.min(1f, ratio));
        percent = Math.max(0, Math.min(100, pct));

        if (getVisibility() != View.VISIBLE) {
            setVisibility(View.VISIBLE);
            setAlpha(0f);
            animate().cancel();
            animate().alpha(1f).setDuration(Theme.DUR_FAST).start();
        } else if (getAlpha() < 0.99f) {
            animate().cancel();
            animate().alpha(1f).setDuration(Theme.DUR_FAST).start();
        }
        invalidate();
    }

    /** 拖动结束后延迟淡出隐藏。 */
    public void scheduleHide() {
        ui.removeCallbacks(hideTask);
        ui.postDelayed(hideTask, AUTO_HIDE_DELAY_MS);
    }

    public void hideImmediate() {
        ui.removeCallbacks(hideTask);
        animate().cancel();
        setAlpha(0f);
        setVisibility(View.GONE);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = Ui.dp(220f);
        int h = Ui.dp(48f);
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float inset = strokePaint.getStrokeWidth() * 0.5f;
        float radius = h * 0.5f;
        cardRect.set(inset, inset, w - inset, h - inset);
        canvas.drawRoundRect(cardRect, radius, radius, bgPaint);
        canvas.drawRoundRect(cardRect, radius, radius, strokePaint);

        boolean isBrightness = (mode == ScreenSwipeGesture.ZONE_BRIGHTNESS);
        int accent = isBrightness ? Theme.ORANGE : Theme.ACCENT;
        int icon = isBrightness ? IconDraw.SUN : IconDraw.VOLUME;

        float padH = Theme.dp(16f);
        float iconSize = Theme.dp(19f);
        float iconCx = padH + iconSize * 0.5f;
        float cy = h * 0.5f;
        IconDraw.draw(canvas, icon, iconCx, cy, iconSize, accent, 1.6f);

        float textRight = w - padH;
        float textWidthReserve = Theme.dp(40f);
        float trackLeft = padH + iconSize + Theme.dp(12f);
        float trackRight = textRight - textWidthReserve - Theme.dp(10f);
        float trackH = Theme.dp(6f);
        float trackR = trackH * 0.5f;

        if (trackRight > trackLeft) {
            trackRect.set(trackLeft, cy - trackR, trackRight, cy + trackR);
            canvas.drawRoundRect(trackRect, trackR, trackR, trackPaint);

            float fillW = (trackRight - trackLeft) * progress;
            if (fillW > 0.5f) {
                fillPaint.setColor(accent);
                fillRect.set(trackLeft, cy - trackR,
                        Math.min(trackRight, trackLeft + Math.max(fillW, trackH)), cy + trackR);
                canvas.drawRoundRect(fillRect, trackR, trackR, fillPaint);
            }
        }

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float textBaseline = cy - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(percent + "%", textRight, textBaseline, textPaint);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        ui.removeCallbacks(hideTask);
        animate().cancel();
    }
}
