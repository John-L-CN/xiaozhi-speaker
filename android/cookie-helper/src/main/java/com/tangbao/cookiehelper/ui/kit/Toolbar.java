package com.tangbao.cookiehelper.ui.kit;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/** 极简顶栏：左返回箭头 + 居中不碰撞标题 + 右侧动作 + 底部分隔线。 */
public class Toolbar extends FrameLayout {

    private final TextView title;
    private final TextView action;
    private final Paint divPaint = new Paint();

    public Toolbar(final Activity a, String t) {
        super(a);
        setWillNotDraw(false);
        setBackgroundColor(Theme.BG);
        divPaint.setColor(Theme.HAIRLINE);

        View back = new View(a) {
            @Override
            protected void onDraw(Canvas canvas) {
                IconDraw.draw(canvas, IconDraw.CHEVRON_L, getWidth() / 2f, getHeight() / 2f,
                        Ui.dp(20), Theme.ACCENT, 1.8f);
            }
        };
        back.setWillNotDraw(false);
        back.setClickable(true);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                a.onBackPressed();
            }
        });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(Ui.dp(48), Ui.dp(48));
        blp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        blp.leftMargin = Ui.dp(4);
        addView(back, blp);

        title = Ui.text(a, t, Theme.T_HEAD, Theme.TEXT, Theme.medium());
        title.setGravity(Gravity.CENTER);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.CENTER;
        tlp.leftMargin = Ui.dp(60);
        tlp.rightMargin = Ui.dp(60);
        addView(title, tlp);

        action = Ui.text(a, "", Theme.T_BODY, Theme.ACCENT, Theme.medium());
        action.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        action.setVisibility(View.GONE);
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        alp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        alp.rightMargin = Ui.dp(6);
        addView(action, alp);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        float h = getHeight();
        float lineH = Math.max(1f, Theme.dp(0.6f));
        divPaint.setColor(Theme.HAIRLINE);
        canvas.drawRect(0, h - lineH, getWidth(), h, divPaint);
    }

    public Toolbar title(String t) {
        title.setText(t);
        return this;
    }

    public Toolbar action(String text, final Runnable r) {
        if (text == null || text.length() == 0) {
            action.setVisibility(View.GONE);
        } else {
            action.setVisibility(View.VISIBLE);
            action.setText(text);
            action.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    r.run();
                }
            });
        }
        return this;
    }

    public void hideBack() {
        View b = getChildAt(0);
        if (b != null) {
            b.setVisibility(View.GONE);
        }
    }
}
