package com.tangbao.cookiehelper.ui.kit;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** iOS 分段控件：底色胶囊 + 滑动白色高亮块。 */
public class SegmentedControl extends View {

    public interface OnSelect {
        void onSelect(int index);
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private String[] items = new String[0];
    private int selected;
    private float pillX, pillW;
    private OnSelect listener;
    private ValueAnimator va;

    public SegmentedControl(Context c) {
        super(c);
        setClickable(true);
    }

    public void setItems(String[] items, int selected) {
        this.items = items == null ? new String[0] : items;
        this.selected = Math.max(0, Math.min(this.items.length - 1, selected));
        requestLayout();
        invalidate();
    }

    public void setSelected(int idx, boolean notify) {
        if (items.length == 0) {
            return;
        }
        selected = Math.max(0, Math.min(items.length - 1, idx));
        if (va != null) {
            va.cancel();
            va = null;
        }
        if (pillW <= 0f || getWidth() <= 0) {
            invalidate();
        } else if (!notify) {
            pillX = selected * pillW;
            invalidate();
        } else {
            animatePill();
            invalidate();
        }
        if (notify && listener != null) {
            listener.onSelect(selected);
        }
    }

    public int getSelected() {
        return selected;
    }

    public void setOnSelect(OnSelect l) {
        listener = l;
    }

    @Override
    protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w);
        setMeasuredDimension(width, Ui.dp(34));
        if (va != null) {
            va.cancel();
            va = null;
        }
        pillW = width / Math.max(1, items.length);
        pillX = selected * pillW;
    }

    private void animatePill() {
        if (items.length == 0) {
            return;
        }
        float targetX = selected * pillW;
        if (va != null) {
            va.cancel();
        }
        va = ValueAnimator.ofFloat(pillX, targetX);
        va.setDuration(Theme.DUR_FAST);
        va.setInterpolator(new DecelerateInterpolator(1.8f));
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                pillX = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        va.start();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (items.length == 0) {
            return false;
        }
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            int idx = (int) (e.getX() / Math.max(1f, pillW));
            setSelected(idx, true);
            return true;
        }
        return super.onTouchEvent(e);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float h = getHeight();
        r.set(0, 0, getWidth(), h);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Theme.CONTROL_BG);
        canvas.drawRoundRect(r, h / 2f, h / 2f, p);

        if (items.length > 0) {
            float pillRad = (h - Ui.dp(4)) / 2f;
            r.set(pillX + Ui.dp(2), Ui.dp(2), pillX + pillW - Ui.dp(2), h - Ui.dp(2));
            p.setColor(Theme.CONTROL_PILL);
            canvas.drawRoundRect(r, pillRad, pillRad, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, Ui.dp(0.6f)));
            p.setColor(Theme.STROKE);
            canvas.drawRoundRect(r, pillRad, pillRad, p);
            p.setStyle(Paint.Style.FILL);
            p.setTextAlign(Paint.Align.CENTER);
            float avail = Math.max(1f, pillW - Ui.dp(10));
            for (int i = 0; i < items.length; i++) {
                p.setColor(i == selected ? Theme.TEXT : Theme.TEXT_DIM);
                p.setTypeface(i == selected ? Theme.medium() : Theme.regular());
                // 逐段自适应字号：中文标签在窄分段里也不会压到相邻段
                float size = Theme.sp(13);
                p.setTextSize(size);
                float tw = p.measureText(items[i]);
                if (tw > avail && tw > 0) {
                    size = Math.max(Theme.sp(9.5f), size * (avail / tw));
                    p.setTextSize(size);
                }
                float cx = i * pillW + pillW / 2f;
                float baseline = h / 2f - (p.descent() + p.ascent()) / 2f;
                canvas.drawText(items[i], cx, baseline, p);
            }
            p.setTextAlign(Paint.Align.LEFT);
        }
    }
}
