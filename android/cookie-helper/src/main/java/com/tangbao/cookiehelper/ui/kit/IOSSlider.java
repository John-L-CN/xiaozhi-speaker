package com.tangbao.cookiehelper.ui.kit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** iOS 风格滑块（细轨 + 白色圆钮），值域 0..1。 */
public class IOSSlider extends View {

    public interface OnValueChange {
        void onChanged(float value, boolean fromUser);
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private float value = 0.5f;
    private boolean tracking;
    private float knobScale = 1f;
    private OnValueChange listener;
    private boolean showValue = false;
    private String suffix = "";

    public IOSSlider(Context c) {
        super(c);
        setClickable(true);
    }

    public void setValue(float v) {
        setValue(v, false);
    }

    public void setValue(float v, boolean notify) {
        value = Math.max(0f, Math.min(1f, v));
        invalidate();
        if (notify && listener != null) {
            listener.onChanged(value, false);
        }
    }

    public float getValue() {
        return value;
    }

    public void setOnValueChange(OnValueChange l) {
        listener = l;
    }

    public void showValue(boolean b, String suffix) {
        this.showValue = b;
        this.suffix = suffix == null ? "" : suffix;
        invalidate();
    }

    @Override
    protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w);
        setMeasuredDimension(width, Ui.dp(44));
    }

    private float left() {
        return Ui.dp(12);
    }

    private float right() {
        return getWidth() - Ui.dp(12);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) {
            return false;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                tracking = true;
                knobScale = 1.18f;
                getParent().requestDisallowInterceptTouchEvent(true);
                update(e.getX(), true);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (tracking) {
                    update(e.getX(), true);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                tracking = false;
                knobScale = 1f;
                invalidate();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private void update(float x, boolean user) {
        float t = (x - left()) / Math.max(1f, right() - left());
        value = Math.max(0f, Math.min(1f, t));
        invalidate();
        if (listener != null) {
            listener.onChanged(value, user);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float cy = getHeight() / 2f;
        float trackH = Ui.dp(4);
        r.set(left(), cy - trackH / 2f, right(), cy + trackH / 2f);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Theme.CONTROL_BG);
        canvas.drawRoundRect(r, trackH / 2f, trackH / 2f, p);

        float cx = left() + (right() - left()) * value;
        r.set(left(), cy - trackH / 2f, cx, cy + trackH / 2f);
        p.setColor(Theme.ACCENT);
        canvas.drawRoundRect(r, trackH / 2f, trackH / 2f, p);

        float knobR = Ui.dp(10) * knobScale;
        p.setColor(0x28000000);
        canvas.drawCircle(cx, cy + Ui.dp(1), knobR + Ui.dp(1f), p);
        p.setColor(Theme.KNOB);
        canvas.drawCircle(cx, cy, knobR, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1f, Ui.dp(0.6f)));
        p.setColor(Theme.STROKE);
        canvas.drawCircle(cx, cy, knobR, p);
        p.setStyle(Paint.Style.FILL);

        if (showValue) {
            p.setColor(Theme.TEXT_DIM);
            p.setTextSize(Theme.sp(11));
            p.setTextAlign(Paint.Align.RIGHT);
            String s = Math.round(value * 100) + "%" + suffix;
            canvas.drawText(s, getWidth() - Ui.dp(2), cy - Ui.dp(12), p);
            p.setTextAlign(Paint.Align.LEFT);
        }
    }
}
