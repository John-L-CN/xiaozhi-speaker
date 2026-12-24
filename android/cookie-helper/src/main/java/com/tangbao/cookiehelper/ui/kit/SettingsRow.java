package com.tangbao.cookiehelper.ui.kit;

import android.content.Context;
import android.graphics.Canvas;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 设置项行（LinearLayout 纵向编排）：
 * - 顶行横向 `[图标 20dp] + [标题 weight=1] + [右侧数值/开关/箭头]`，任何字号/屏宽都不会重叠；
 * - 中行可选副标题，独立换行不与右侧控件争抢；
 * - 底行可选滑块、分段控件或输入框，全宽展开。
 */
public class SettingsRow extends LinearLayout {

    private final LinearLayout headerRow;
    private final View iconView;
    private final TextView title;
    private final TextView subtitle;
    private final TextView value;
    private final View chevron;
    private final LinearLayout rightSlot;
    private final int iconId;
    private int iconColor;

    public SettingsRow(Context c, int icon, String t, String sub, boolean chevronFlag) {
        super(c);
        this.iconId = icon;
        this.iconColor = Theme.TEXT_DIM;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setMinimumHeight(Ui.dp(Theme.ROW_H));
        setPadding(Ui.dp(16), Ui.dp(11), Ui.dp(16), Ui.dp(11));
        setClickable(true);

        headerRow = Ui.row(c);
        addView(headerRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        iconView = new View(c) {
            @Override
            protected void onDraw(Canvas canvas) {
                if (iconId > 0) {
                    IconDraw.draw(canvas, iconId, getWidth() / 2f, getHeight() / 2f,
                            Math.min(getWidth(), getHeight()) * 0.85f, iconColor, 1.45f);
                }
            }
        };
        iconView.setWillNotDraw(false);
        LinearLayout.LayoutParams ilp = Ui.llp(Ui.dp(20), Ui.dp(20));
        ilp.rightMargin = Ui.dp(14);
        if (iconId <= 0) {
            iconView.setVisibility(View.GONE);
        }
        headerRow.addView(iconView, ilp);

        title = Ui.text(c, t, Theme.T_BODY, Theme.TEXT, Theme.regular());
        LinearLayout.LayoutParams tlp = Ui.llp(0, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.weight = 1f;
        headerRow.addView(title, tlp);

        rightSlot = Ui.row(c);
        rightSlot.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = Ui.dp(10);
        headerRow.addView(rightSlot, rlp);

        value = Ui.text(c, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        value.setSingleLine(true);
        value.setEllipsize(TextUtils.TruncateAt.END);
        value.setMaxWidth(Ui.dp(140));
        value.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        value.setVisibility(View.GONE);
        rightSlot.addView(value);

        chevron = new View(c) {
            @Override
            protected void onDraw(Canvas canvas) {
                IconDraw.draw(canvas, IconDraw.CHEVRON_R, getWidth() / 2f, getHeight() / 2f,
                        Ui.dp(14), Theme.TEXT_FAINT, 1.7f);
            }
        };
        chevron.setWillNotDraw(false);
        chevron.setVisibility(chevronFlag ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams clp = Ui.llp(Ui.dp(14), Ui.dp(14));
        clp.leftMargin = Ui.dp(6);
        rightSlot.addView(chevron, clp);

        subtitle = Ui.text(c, sub == null ? "" : sub, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        subtitle.setLineSpacing(Ui.dp(2), 1f);
        subtitle.setVisibility(sub == null || sub.length() == 0 ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams slp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = iconId > 0 ? Ui.dp(34) : 0;
        slp.topMargin = Ui.dp(3);
        addView(subtitle, slp);

        if (chevronFlag) {
            Ui.pressable(this, 0, 0x00000000, Theme.PRESS_OVERLAY);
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
        rightSlot.removeView(chevron);
        rightSlot.addView(v);
        rightSlot.addView(chevron);
        chevron.setVisibility(View.GONE);
        return this;
    }

    /** 把控件放到标题/副标题下方，全宽展开。 */
    public SettingsRow below(View v) {
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = iconId > 0 ? Ui.dp(34) : 0;
        lp.topMargin = Ui.dp(8);
        addView(v, lp);
        return this;
    }

    public SettingsRow rightOnly(View v) {
        value.setVisibility(View.GONE);
        rightSlot.removeAllViews();
        rightSlot.addView(v);
        chevron.setVisibility(View.GONE);
        return this;
    }

    public SettingsRow slotWidth(float dp) {
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) rightSlot.getLayoutParams();
        lp.width = Ui.dp(dp);
        rightSlot.setLayoutParams(lp);
        return this;
    }

    /** LinearLayout 已自动分配权重，不再需要手算右留白，保留空实现以兼容旧调用。 */
    public SettingsRow reserveRight(float dp) {
        return this;
    }

    public SettingsRow chevron(boolean b) {
        chevron.setVisibility(b ? View.VISIBLE : View.GONE);
        return this;
    }

    public SettingsRow iconColor(int color) {
        this.iconColor = color;
        iconView.invalidate();
        return this;
    }
}
