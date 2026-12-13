package com.xiaozhi.speaker.ui.kit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 设置项行：图标 + 标题/副标题 + 右侧配件（文字/开关/箭头/自定义）。 */
public class SettingsRow extends FrameLayout {

    private final View iconView;
    private final TextView title;
    private final TextView subtitle;
    private final TextView value;
    private final View chevron;
    private final LinearLayout rightSlot;
    private final LinearLayout textCol;
    private final int iconId;
    private final int iconColor;
    private boolean showChevron;

    public SettingsRow(Context c, int icon, String t, String sub, boolean chevronFlag) {
        super(c);
        this.iconId = icon;
        this.iconColor = Theme.TEXT_DIM;
        this.showChevron = chevronFlag;
        setWillNotDraw(false);
        setClickable(true);

        iconView = new View(c) {
            @Override
            protected void onDraw(Canvas canvas) {
                IconDraw.draw(canvas, iconId, getWidth() / 2f, getHeight() / 2f,
                        Math.min(getWidth(), getHeight()) * 0.78f, iconColor, 1.6f);
            }
        };
        iconView.setWillNotDraw(false);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(Ui.dp(24), Ui.dp(24));
        ilp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        ilp.leftMargin = Ui.dp(16);
        addView(iconView, ilp);

        textCol = Ui.column(c);
        title = Ui.text(c, t, Theme.T_BODY, Theme.TEXT, Theme.regular());
        textCol.addView(title);
        subtitle = Ui.text(c, sub == null ? "" : sub, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        subtitle.setVisibility(sub == null || sub.length() == 0 ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams slp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(2);
        textCol.addView(subtitle, slp);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        tlp.leftMargin = Ui.dp(52);
        tlp.rightMargin = Ui.dp(44);
        addView(textCol, tlp);

        rightSlot = Ui.row(c);
        rightSlot.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        rlp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        rlp.rightMargin = Ui.dp(16);
        addView(rightSlot, rlp);

        value = Ui.text(c, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        rightSlot.addView(value);

        chevron = new View(c) {
            @Override
            protected void onDraw(Canvas canvas) {
                IconDraw.draw(canvas, IconDraw.CHEVRON_R, getWidth() / 2f, getHeight() / 2f,
                        Ui.dp(14), Theme.TEXT_FAINT, 2f);
            }
        };
        chevron.setWillNotDraw(false);
        chevron.setVisibility(chevronFlag ? View.VISIBLE : View.GONE);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(Ui.dp(16), Ui.dp(16));
        clp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        clp.rightMargin = Ui.dp(14);
        addView(chevron, clp);

        if (chevronFlag) {
            Ui.pressable(this, 0, 0x00000000, 0x14FFFFFF);
        }
    }

    public SettingsRow title(String t) {
        title.setText(t);
        return this;
    }

    public SettingsRow subtitle(String s) {
        subtitle.setText(s == null ? "" : s);
        subtitle.setVisibility(s == null || s.length() == 0 ? View.GONE : View.VISIBLE);
        return this;
    }

    public SettingsRow value(String v) {
        value.setText(v == null ? "" : v);
        value.setVisibility(v == null || v.length() == 0 ? View.GONE : View.VISIBLE);
        return this;
    }

    public SettingsRow right(View v) {
        value.setVisibility(View.GONE);
        rightSlot.addView(v);
        chevron.setVisibility(View.GONE);
        return this;
    }

    /**
     * 把控件放到标题/副标题下方，占满整行宽度。
     *
     * <p>滑块、分段控件这类宽控件放在右侧槽里在窄屏（手机竖屏 411dp）会被挤到
     * 只剩几十像素，标题直接看不见；改成「标题一行 + 控件一行」后既不会互相挤压，
     * 触摸目标也更大。
     */
    public SettingsRow below(View v) {
        FrameLayout.LayoutParams tlp = (FrameLayout.LayoutParams) textCol.getLayoutParams();
        tlp.width = FrameLayout.LayoutParams.MATCH_PARENT;
        tlp.rightMargin = Ui.dp(16);
        textCol.setLayoutParams(tlp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(4);
        textCol.addView(v, lp);
        // 行变高后图标别再居中：跟标题首行对齐更稳
        FrameLayout.LayoutParams ilp = (FrameLayout.LayoutParams) iconView.getLayoutParams();
        ilp.gravity = Gravity.TOP | Gravity.START;
        ilp.topMargin = Ui.dp(1);
        iconView.setLayoutParams(ilp);
        return this;
    }

    /** 清空右侧槽后放入配件（滑块/分段控件等需要独占宽度的控件用它）。 */
    public SettingsRow rightOnly(View v) {
        value.setVisibility(View.GONE);
        rightSlot.removeAllViews();
        rightSlot.addView(v);
        chevron.setVisibility(View.GONE);
        return this;
    }

    /** 固定右侧槽宽度，避免宽控件把整行撑满、压住标题。 */
    public SettingsRow slotWidth(float dp) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rightSlot.getLayoutParams();
        lp.width = Ui.dp(dp);
        lp.rightMargin = Ui.dp(14);
        rightSlot.setLayoutParams(lp);
        return this;
    }

    /** 右侧配件较宽时，给标题列预留空间，避免副标题被滑块/分段控件压住。 */
    public SettingsRow reserveRight(float dp) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) textCol.getLayoutParams();
        lp.rightMargin = Ui.dp(dp);
        textCol.setLayoutParams(lp);
        return this;
    }

    public SettingsRow chevron(boolean b) {
        chevron.setVisibility(b ? View.VISIBLE : View.GONE);
        return this;
    }

    public SettingsRow iconColor(int color) {
        // 重绘图标：用一个可变的包装
        final int c = color;
        View v = new View(getContext()) {
            @Override
            protected void onDraw(Canvas canvas) {
                IconDraw.draw(canvas, iconId, getWidth() / 2f, getHeight() / 2f,
                        Math.min(getWidth(), getHeight()) * 0.78f, c, 1.6f);
            }
        };
        v.setWillNotDraw(false);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) iconView.getLayoutParams();
        removeView(iconView);
        addView(v, lp);
        return this;
    }

    @Override
    protected void onMeasure(int w, int h) {
        super.onMeasure(w, h);
        int minH = Ui.dp(Theme.ROW_H);
        if (getMeasuredHeight() < minH) {
            setMeasuredDimension(getMeasuredWidth(), minH);
        }
    }
}
