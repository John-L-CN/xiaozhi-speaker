package com.tangbao.speaker.ui.kit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.OverScroller;

/**
 * 时间滚轮（iOS 风格）：上下拖动 + 惯性 + 吸附，中间行高亮。
 * 用于闹钟时间选择、时长选择。
 */
public class WheelPicker extends View {

    public interface OnChange {
        void onChanged(int index);
    }

    private String[] items = new String[0];
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF hl = new RectF();
    private float offset;      // 像素偏移（正 = 内容下移）
    private int selected;
    private final OverScroller scroller;
    private VelocityTracker vt;
    private int touchSlop;
    private float downY;
    private boolean dragging;
    private OnChange listener;
    private int itemH;
    private final int visible = 5;

    public WheelPicker(Context c) {
        super(c);
        scroller = new OverScroller(c);
        touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
        itemH = Ui.dp(42);
    }

    public void setItems(String[] items) {
        this.items = items == null ? new String[0] : items;
        selected = Math.min(selected, Math.max(0, this.items.length - 1));
        offset = 0;
        invalidate();
    }

    public void setSelected(int idx, boolean notify) {
        if (items.length == 0) {
            return;
        }
        selected = Math.max(0, Math.min(items.length - 1, idx));
        offset = 0;
        invalidate();
        if (notify && listener != null) {
            listener.onChanged(selected);
        }
    }

    public int getSelected() {
        return selected;
    }

    public String getValue() {
        return items.length == 0 ? "" : items[Math.max(0, Math.min(items.length - 1, selected))];
    }

    public void setOnChange(OnChange l) {
        listener = l;
    }

    public void setItemHeightDp(float dp) {
        itemH = Ui.dp(dp);
        requestLayout();
    }

    @Override
    protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w);
        setMeasuredDimension(width, itemH * visible);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (items.length == 0) {
            return false;
        }
        if (vt == null) {
            vt = VelocityTracker.obtain();
        }
        vt.addMovement(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                scroller.forceFinished(true);
                downY = e.getY();
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dy = e.getY() - downY;
                if (!dragging && Math.abs(dy) > touchSlop) {
                    dragging = true;
                    downY = e.getY();
                } else if (dragging) {
                    offset += dy;
                    downY = e.getY();
                    clampOffset();
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (dragging) {
                    vt.computeCurrentVelocity(1000);
                    float vy = vt.getYVelocity();
                    int startY = (int) offset;
                    scroller.fling(0, startY, 0, (int) -vy, 0, 0,
                            Integer.MIN_VALUE / 2, Integer.MAX_VALUE / 2);
                    // 用 scroller 的当前值做动画，最终吸附
                    scroller.abortAnimation();
                    offset += -vy * 0.06f;
                    snap();
                } else {
                    snap();
                }
                dragging = false;
                return true;
            }
            default:
                return super.onTouchEvent(e);
        }
    }

    private void clampOffset() {
        float max = itemH * (float) (items.length - 1) / 2f + itemH;
        offset = Math.max(-max, Math.min(max, offset));
    }

    private void snap() {
        int idx = Math.round(offset / itemH);
        idx = Math.max(-(items.length - 1), Math.min(items.length - 1, idx));
        offset = idx * itemH;
        int newSel = Math.max(0, Math.min(items.length - 1, selected - idx));
        boolean changed = newSel != selected;
        selected = newSel;
        offset = 0;
        if (changed && listener != null) {
            listener.onChanged(selected);
        }
        animate().cancel();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float h = getHeight();
        float cy = h / 2f;

        hl.set(Ui.dp(4), cy - itemH / 2f + Ui.dp(2), getWidth() - Ui.dp(4), cy + itemH / 2f - Ui.dp(2));
        p.setStyle(Paint.Style.FILL);
        p.setColor(Theme.CONTROL_BG);
        canvas.drawRoundRect(hl, Ui.dp(12), Ui.dp(12), p);

        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(Theme.sp(22));
        for (int i = 0; i < items.length; i++) {
            float y = cy + (i - selected) * itemH + offset;
            float dist = Math.abs(y - cy) / itemH;
            if (dist > visible / 2f + 0.6f) {
                continue;
            }
            float alpha = Math.max(0f, 1f - dist * 0.32f);
            p.setColor(Theme.alpha(Theme.TEXT, alpha * (dist < 0.5f ? 1f : 0.72f)));
            p.setTypeface(dist < 0.5f ? Theme.medium() : Theme.regular());
            float baseline = y - (p.descent() + p.ascent()) / 2f;
            canvas.drawText(items[i], getWidth() / 2f, baseline, p);
        }
        p.setTextAlign(Paint.Align.LEFT);

        // 上下渐隐遮罩
        p.setColor(Theme.BG);
    }
}
