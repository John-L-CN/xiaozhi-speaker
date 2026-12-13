package com.xiaozhi.speaker.ui.kit;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 设置页骨架：Toolbar + 可滚动内容区，负责分组标题、卡片、脚注的一致间距。
 * 用法：
 * <pre>
 *   SettingsPage page = new SettingsPage(this, "唤醒与语音");
 *   SettingsSection s = page.section("唤醒词");
 *   s.switchRow(IconDraw.MIC, "语音唤醒", null, true, cb);
 *   page.note("提示：……");
 * </pre>
 */
public class SettingsPage extends LinearLayout {

    private final Activity act;
    private final LinearLayout content;
    private final ScrollView scroll;
    private final Toolbar toolbar;

    public SettingsPage(Activity a, String title) {
        super(a);
        this.act = a;
        setOrientation(VERTICAL);
        setBackgroundColor(Theme.BG);

        toolbar = new Toolbar(a, title);
        addView(toolbar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(56)));

        scroll = new ScrollView(a);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        content = Ui.column(a);
        content.setPadding(Ui.dp(Theme.PAGE_PAD), Ui.dp(6), Ui.dp(Theme.PAGE_PAD), Ui.dp(48));
        scroll.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    public Toolbar toolbar() {
        return toolbar;
    }

    public LinearLayout content() {
        return content;
    }

    public ScrollView scroller() {
        return scroll;
    }

    /** 分组标题 + 卡片。 */
    public SettingsSection section(String header) {
        if (header != null && header.length() > 0) {
            TextView h = Ui.text(act, header, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
            LinearLayout.LayoutParams hp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            hp.leftMargin = Ui.dp(6);
            hp.topMargin = Ui.dp(18);
            hp.bottomMargin = Ui.dp(8);
            content.addView(h, hp);
        }
        SettingsSection s = new SettingsSection(act);
        LinearLayout.LayoutParams sp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        content.addView(s, sp);
        return s;
    }

    public SettingsSection section() {
        return section(null);
    }

    /** 脚注说明文字。 */
    public void note(String text) {
        TextView t = Ui.text(act, text, Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        t.setLineSpacing(Ui.dp(3), 1f);
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(6);
        lp.rightMargin = Ui.dp(6);
        lp.topMargin = Ui.dp(8);
        content.addView(t, lp);
    }

    /** 任意自定义视图。 */
    public void custom(View v) {
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(14);
        content.addView(v, lp);
    }

    /** 大标题按钮（如“录制唤醒词”）。 */
    public TextView primaryButton(String text, final Runnable onClick) {
        TextView b = Ui.text(act, text, Theme.T_BODY, 0xFFFFFFFF, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, Ui.dp(15), 0, Ui.dp(15));
        Ui.pressable(b, 14, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
        Ui.clickable(b, onClick);
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(16);
        content.addView(b, lp);
        return b;
    }

    /** 次要按钮（描边）。 */
    public TextView ghostButton(String text, final Runnable onClick) {
        TextView b = Ui.text(act, text, Theme.T_BODY, Theme.TEXT, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, Ui.dp(14), 0, Ui.dp(14));
        Ui.pressable(b, 14, 0x1AFFFFFF, 0x33FFFFFF);
        Ui.clickable(b, onClick);
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(10);
        content.addView(b, lp);
        return b;
    }
}
