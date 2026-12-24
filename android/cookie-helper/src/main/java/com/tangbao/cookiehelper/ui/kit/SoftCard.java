package com.tangbao.cookiehelper.ui.kit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** 极简哑光卡片：纯色填充 + 1dp 细描边，无多层阴影过绘，老设备滚滑丝滑。 */
public class SoftCard extends FrameLayout {

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private float radius = Theme.R_CARD;
    private int fill = Theme.CARD;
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

    /** 保留签名以兼容现有调用方；哑光扁平设计默认不画多层外阴影。 */
    public SoftCard noShadow() {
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
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float rad = Theme.dp(radius);
        r.set(0, 0, w, h);
        p.setStyle(Paint.Style.FILL);
        p.setColor(fill);
        canvas.drawRoundRect(r, rad, rad, p);

        if (border) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, Theme.dp(0.8f)));
            p.setColor(Theme.STROKE);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            canvas.drawRoundRect(r, rad, rad, p);
        }
    }
}
