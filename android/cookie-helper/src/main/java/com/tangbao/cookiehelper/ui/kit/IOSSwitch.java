package com.tangbao.cookiehelper.ui.kit;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** iOS 风格开关（51×31dp，弹簧位移）。 */
public class IOSSwitch extends View {

    public interface OnCheckedChange {
        void onChanged(boolean checked);
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF track = new RectF();
    private boolean checked;
    private float anim = 0f;
    private ValueAnimator va;
    private OnCheckedChange listener;
    private boolean enabledView = true;

    public IOSSwitch(Context c) {
        super(c);
        setClickable(true);
        setFocusable(true);
    }

    public void setChecked(boolean v) {
        setChecked(v, true);
    }

    public void setChecked(boolean v, boolean animate) {
        if (checked == v) {
            return;
        }
        checked = v;
        if (animate) {
            if (va != null) {
                va.cancel();
            }
            va = ValueAnimator.ofFloat(anim, v ? 1f : 0f);
            va.setDuration(Theme.DUR_FAST);
            va.setInterpolator(new DecelerateInterpolator(1.6f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator a) {
                    anim = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            va.start();
        } else {
            anim = v ? 1f : 0f;
            invalidate();
        }
        if (listener != null) {
            listener.onChanged(v);
        }
    }

    public boolean isChecked() {
        return checked;
    }

    public void setOnCheckedChange(OnCheckedChange l) {
        listener = l;
    }

    @Override
    public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        enabledView = enabled;
        invalidate();
    }

    @Override
    protected void onMeasure(int w, int h) {
        setMeasuredDimension(Ui.dp(51), Ui.dp(31));
    }

    @Override
    public boolean performClick() {
        if (!enabledView) {
            return false;
        }
        setChecked(!checked);
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        float pad = Ui.dp(2);
        track.set(pad, pad, w - pad, h - pad);
        float rad = track.height() / 2f;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Theme.mix(Theme.SWITCH_OFF, Theme.GREEN, anim));
        canvas.drawRoundRect(track, rad, rad, p);

        float knobR = (track.height() - Ui.dp(2)) / 2f;
        float cx = track.left + knobR + Ui.dp(1) + anim * (track.width() - 2 * knobR - Ui.dp(2));
        float cy = track.centerY();
        p.setColor(0x24000000);
        canvas.drawCircle(cx, cy + Ui.dp(0.8f), knobR + Ui.dp(0.4f), p);
        p.setColor(Theme.KNOB);
        canvas.drawCircle(cx, cy, knobR, p);
        if (!enabledView) {
            p.setColor(Theme.alpha(Theme.BG, 0.45f));
            canvas.drawRoundRect(track, rad, rad, p);
        }
    }
}
