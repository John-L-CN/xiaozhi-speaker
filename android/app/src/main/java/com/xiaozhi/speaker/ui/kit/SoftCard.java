package com.xiaozhi.speaker.ui.kit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** 柔和阴影卡片：深色底上做多层低透明度外扩圆角，19 也能有“浮起”质感。 */
public class SoftCard extends FrameLayout {

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private float radius = Theme.R_CARD;
    private int fill = Theme.CARD;
    private boolean shadow = true;
    private boolean border = true;

    public SoftCard(Context c) {
        this(c, null);
    }

    public SoftCard(Context c, AttributeSet a) {
        super(c, a);
        setWillNotDraw(false);
        setClipToPadding(false);
        setPadding(Ui.dp(Theme.GAP), Ui.dp(Theme.GAP), Ui.dp(Theme.GAP), Ui.dp(Theme.GAP));
    }

    public SoftCard radius(float dp) {
        this.radius = dp;
        invalidate();
        return this;
    }

    public SoftCard fill(int color) {
        this.fill = color;
        invalidate();
        return this;
    }

    public SoftCard noShadow() {
        this.shadow = false;
        invalidate();
        return this;
    }

    public SoftCard noBorder() {
        this.border = false;
        invalidate();
        return this;
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        drawBg(canvas);
        super.dispatchDraw(canvas);
    }

    private void drawBg(Canvas canvas) {
        float rad = Theme.dp(radius);
        if (shadow) {
            int steps = 7;
            for (int i = steps; i >= 1; i--) {
                float grow = Theme.dp(i * 1.6f);
                r.set(grow, grow + Theme.dp(1.2f), getWidth() - grow, getHeight() - grow + Theme.dp(2.4f));
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x00000000 | ((int) (6 * (steps - i + 1)) << 24));
                canvas.drawRoundRect(r, rad, rad, p);
            }
        }
        r.set(0, 0, getWidth(), getHeight());
        p.setStyle(Paint.Style.FILL);
        p.setColor(fill);
        canvas.drawRoundRect(r, rad, rad, p);

        if (border) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, Theme.dp(0.7f)));
            p.setColor(Theme.STROKE);
            r.set(0.5f, 0.5f, getWidth() - 0.5f, getHeight() - 0.5f);
            canvas.drawRoundRect(r, rad, rad, p);
        }
    }
}
