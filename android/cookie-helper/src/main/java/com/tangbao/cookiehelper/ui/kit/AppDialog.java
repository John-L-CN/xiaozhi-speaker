package com.tangbao.cookiehelper.ui.kit;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Arrays;
import java.util.List;

/**
 * 全局统一弹窗：与设置页一致的圆角卡片 / 底部选择面板，替代系统 AlertDialog。
 * - pick：底部圆角列表选择面板（当前项带对勾，可滚动）；
 * - confirm / confirmDanger / message：居中圆角确认卡片；
 * - input：居中圆角输入卡片；
 * - panel：居中圆角卡片 + 自定义内容 + 双按钮（二维码等复杂弹窗）。
 */
public final class AppDialog {

    /** 列表选择回调。 */
    public interface OnPick {
        void onPick(int index);
    }

    /** 输入确认回调：返回 true 关闭弹窗，false 保留弹窗（校验失败时使用）。 */
    public interface OnSubmit {
        boolean onSubmit(String text);
    }

    private AppDialog() {
    }

    // ---------------------------------------------------------------- 列表选择

    public static Dialog pick(Activity a, String title, String[] items, int selected, OnPick onPick) {
        return pick(a, title, items == null ? null : Arrays.asList(items), selected, onPick, null, null);
    }

    public static Dialog pick(Activity a, String title, List<String> items, int selected, OnPick onPick) {
        return pick(a, title, items, selected, onPick, null, null);
    }

    /**
     * 底部圆角选择面板。extraLabel 非空时在“取消”上方追加一条动作（如「清空全部」）。
     */
    public static Dialog pick(Activity a, String title, final List<String> items, int selected,
                              final OnPick onPick, String extraLabel, final Runnable onExtra) {
        if (a == null || a.isFinishing()) {
            return null;
        }
        final Dialog d = newDialog(a);

        SoftCard sheet = new SoftCard(a);
        sheet.radius(Theme.R_SHEET);
        sheet.fill(Theme.CARD_HI);
        sheet.setPadding(Ui.dp(8), Ui.dp(14), Ui.dp(8), Ui.dp(8));

        LinearLayout col = Ui.column(a);
        if (title != null && title.length() > 0) {
            TextView head = Ui.text(a, title, Theme.T_HEAD, Theme.TEXT, Theme.medium());
            head.setPadding(Ui.dp(12), 0, Ui.dp(12), Ui.dp(10));
            col.addView(head, Ui.llp(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        LinearLayout rows = Ui.column(a);
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                final int idx = i;
                rows.addView(sheetRow(a, String.valueOf(items.get(i)), i == selected, new Runnable() {
                    @Override
                    public void run() {
                        d.dismiss();
                        if (onPick != null) {
                            onPick.onPick(idx);
                        }
                    }
                }));
            }
        }
        BoundedScrollView sv = new BoundedScrollView(a, maxHeight(a, 0.58f));
        sv.addView(rows, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(sv, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (extraLabel != null && extraLabel.length() > 0) {
            col.addView(sheetAction(a, extraLabel, Theme.RED, new Runnable() {
                @Override
                public void run() {
                    d.dismiss();
                    if (onExtra != null) {
                        onExtra.run();
                    }
                }
            }));
        }
        col.addView(sheetAction(a, "取消", Theme.TEXT_DIM, new Runnable() {
            @Override
            public void run() {
                d.dismiss();
            }
        }));

        sheet.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout wrap = new FrameLayout(a);
        wrap.setPadding(Ui.dp(12), 0, Ui.dp(12), Ui.dp(12) + navBarHeight(a));
        wrap.addView(sheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        d.setContentView(wrap);

        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.BOTTOM;
            lp.dimAmount = 0.45f;
            w.setAttributes(lp);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        d.show();
        return d;
    }

    private static View sheetRow(Context c, String label, boolean selected, final Runnable r) {
        LinearLayout line = Ui.row(c);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(Ui.dp(54));
        line.setPadding(Ui.dp(12), Ui.dp(8), Ui.dp(12), Ui.dp(8));
        Ui.pressable(line, 14, 0x00000000, Theme.PRESS_OVERLAY);

        TextView tv = Ui.text(c, label, Theme.T_BODY,
                selected ? Theme.ACCENT : Theme.TEXT,
                selected ? Theme.medium() : Theme.regular());
        tv.setLineSpacing(Ui.dp(2), 1f);
        line.addView(tv, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (selected) {
            View check = new View(c) {
                @Override
                protected void onDraw(Canvas canvas) {
                    IconDraw.draw(canvas, IconDraw.CHECK, getWidth() / 2f, getHeight() / 2f,
                            Math.min(getWidth(), getHeight()) * 0.82f, Theme.ACCENT, 2f);
                }
            };
            check.setWillNotDraw(false);
            LinearLayout.LayoutParams ilp = Ui.llp(Ui.dp(22), Ui.dp(22));
            ilp.leftMargin = Ui.dp(10);
            line.addView(check, ilp);
        }
        Ui.clickable(line, r);
        return line;
    }

    private static TextView sheetAction(Context c, String label, int color, final Runnable r) {
        TextView tv = Ui.text(c, label, Theme.T_BODY, color, Theme.medium());
        tv.setGravity(Gravity.CENTER);
        tv.setMinHeight(Ui.dp(48));
        Ui.pressable(tv, 14, 0x00000000, Theme.PRESS_OVERLAY);
        Ui.clickable(tv, r);
        LinearLayout.LayoutParams lp = Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(48));
        lp.topMargin = Ui.dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    // ---------------------------------------------------------------- 确认 / 提示

    public static Dialog confirm(Activity a, String title, String message,
                                 String positiveLabel, final Runnable onPositive) {
        return confirm(a, title, message, positiveLabel, Theme.ACCENT, onPositive, "取消", null);
    }

    public static Dialog confirm(Activity a, String title, String message,
                                 String positiveLabel, final Runnable onPositive,
                                 String negativeLabel, final Runnable onNegative) {
        return confirm(a, title, message, positiveLabel, Theme.ACCENT, onPositive, negativeLabel, onNegative);
    }

    public static Dialog confirmDanger(Activity a, String title, String message,
                                       String positiveLabel, final Runnable onPositive) {
        return confirm(a, title, message, positiveLabel, Theme.RED, onPositive, "取消", null);
    }

    public static Dialog message(Activity a, String title, String message,
                                 String positiveLabel, final Runnable onClose) {
        return confirm(a, title, message, positiveLabel, Theme.ACCENT, onClose, null, null);
    }

    private static Dialog confirm(final Activity a, String title, String message,
                                  String positiveLabel, int positiveColor,
                                  final Runnable onPositive,
                                  String negativeLabel, final Runnable onNegative) {
        if (a == null || a.isFinishing()) {
            return null;
        }
        final Dialog d = newDialog(a);

        LinearLayout card = centerCard(a);
        LinearLayout body = Ui.column(a);
        Ui.pad(body, 20, 20, 20, 16);

        TextView titleView = Ui.text(a, title == null ? "" : title, 17f, Theme.TEXT, Theme.medium());
        titleView.setGravity(Gravity.CENTER);
        titleView.setLineSpacing(Ui.dp(2), 1f);
        body.addView(titleView, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (message != null && message.length() > 0) {
            TextView msgView = Ui.text(a, message, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
            msgView.setGravity(Gravity.CENTER);
            msgView.setLineSpacing(Ui.dp(4), 1f);
            BoundedScrollView sv = new BoundedScrollView(a, maxHeight(a, 0.42f));
            sv.addView(msgView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams mlp = Ui.llp(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = Ui.dp(8);
            body.addView(sv, mlp);
        }
        card.addView(body, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        card.addView(hDivider(a));
        card.addView(actionsRow(a, d, negativeLabel, onNegative, positiveLabel, positiveColor, onPositive));

        showCenter(d, a, card, false);
        return d;
    }

    // ---------------------------------------------------------------- 输入

    /**
     * 居中圆角输入卡片。
     *
     * @param inputType InputType 常量（单行时会自动加 singleLine）
     * @param minLines  0 表示单行；大于 0 表示多行最少行数
     * @param mono      是否使用等宽字体（Cookie / JSON / JS 之类内容）
     */
    public static Dialog input(Activity a, String title, String subtitle, String hint,
                               int inputType, int minLines, boolean mono,
                               String submitLabel, final OnSubmit onSubmit) {
        return input(a, title, subtitle, hint, "", inputType, minLines, mono, submitLabel, onSubmit);
    }

    /** 带初始值的输入卡片（编辑已有 Cookie / 端口 / 密码等场景）。 */
    public static Dialog input(Activity a, String title, String subtitle, String hint,
                               String initialText, int inputType, int minLines, boolean mono,
                               String submitLabel, final OnSubmit onSubmit) {
        if (a == null || a.isFinishing()) {
            return null;
        }
        final Dialog d = newDialog(a);

        LinearLayout card = centerCard(a);
        LinearLayout body = Ui.column(a);
        Ui.pad(body, 20, 20, 20, 16);

        TextView titleView = Ui.text(a, title == null ? "" : title, 17f, Theme.TEXT, Theme.medium());
        titleView.setGravity(Gravity.CENTER);
        body.addView(titleView, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (subtitle != null && subtitle.length() > 0) {
            TextView sub = Ui.text(a, subtitle, Theme.T_TINY, Theme.TEXT_DIM, Theme.regular());
            sub.setGravity(Gravity.CENTER);
            sub.setLineSpacing(Ui.dp(3), 1f);
            LinearLayout.LayoutParams slp = Ui.llp(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.topMargin = Ui.dp(6);
            body.addView(sub, slp);
        }

        final EditText et = new EditText(a);
        et.setHint(hint == null ? "" : hint);
        if (initialText != null && initialText.length() > 0) {
            et.setText(initialText);
            et.setSelection(et.getText().length());
        }
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        if (mono) {
            et.setTypeface(Typeface.MONOSPACE);
            et.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_SUB));
        }
        if (minLines > 0) {
            et.setSingleLine(false);
            et.setMinLines(minLines);
            et.setMaxLines(minLines + 5);
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setHorizontallyScrolling(false);
            et.setInputType(inputType | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        } else {
            et.setSingleLine(true);
            et.setInputType(inputType);
        }
        et.setBackground(Ui.roundStroke(Theme.CONTROL_BG, 12f, Theme.STROKE, 0.8f));
        int pad = Ui.dp(12);
        et.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams elp = Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = Ui.dp(14);
        body.addView(et, elp);

        card.addView(body, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        card.addView(hDivider(a));
        card.addView(actionsRow(a, d, "取消", null, submitLabel,
                Theme.ACCENT, new Runnable() {
                    @Override
                    public void run() {
                        String text = et.getText() == null ? "" : et.getText().toString();
                        if (onSubmit == null || onSubmit.onSubmit(text)) {
                            d.dismiss();
                        }
                    }
                }));

        showCenter(d, a, card, true);
        return d;
    }

    // ---------------------------------------------------------------- 自定义内容面板

    /**
     * 居中圆角卡片：标题 + 自定义内容 + 双按钮（二维码登录等复杂弹窗）。
     */
    public static Dialog panel(Activity a, String title, View content,
                               String secondaryLabel, final Runnable onSecondary,
                               String primaryLabel, final Runnable onPrimary) {
        if (a == null || a.isFinishing()) {
            return null;
        }
        final Dialog d = newDialog(a);

        LinearLayout card = centerCard(a);
        LinearLayout body = Ui.column(a);
        Ui.pad(body, 20, 20, 20, 16);

        TextView titleView = Ui.text(a, title == null ? "" : title, 17f, Theme.TEXT, Theme.medium());
        titleView.setGravity(Gravity.CENTER);
        body.addView(titleView, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (content != null) {
            LinearLayout.LayoutParams clp = Ui.llp(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.topMargin = Ui.dp(14);
            body.addView(content, clp);
        }
        card.addView(body, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        card.addView(hDivider(a));
        card.addView(actionsRow(a, d, secondaryLabel, onSecondary, primaryLabel, Theme.ACCENT, onPrimary));

        showCenter(d, a, card, false);
        return d;
    }

    // ---------------------------------------------------------------- 内部工具

    private static Dialog newDialog(Activity a) {
        Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        return d;
    }

    private static LinearLayout centerCard(Activity a) {
        LinearLayout card = Ui.column(a);
        Ui.bg(card, Ui.roundStroke(Theme.CARD, 20f, Theme.STROKE, 0.8f));
        return card;
    }

    private static void showCenter(Dialog d, Activity a, View card, boolean showKeyboard) {
        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            DisplayMetrics dm = a.getResources().getDisplayMetrics();
            int dialogW = Math.min(dm.widthPixels - Ui.dp(48f), Ui.dp(400f));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dialogW;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.dimAmount = 0.45f;
            w.setAttributes(lp);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            if (showKeyboard) {
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
        }
        d.show();
    }

    private static View hDivider(Activity a) {
        View v = new View(a);
        v.setBackgroundColor(Theme.STROKE);
        v.setLayoutParams(Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(0.6f))));
        return v;
    }

    private static LinearLayout actionsRow(final Activity a, final Dialog d,
                                           String negativeLabel, final Runnable onNegative,
                                           String positiveLabel, int positiveColor,
                                           final Runnable onPositive) {
        LinearLayout actions = Ui.row(a);
        if (negativeLabel != null && negativeLabel.length() > 0) {
            TextView cancelBtn = actionButton(a, negativeLabel, Theme.TEXT_DIM, false, new Runnable() {
                @Override
                public void run() {
                    d.dismiss();
                    if (onNegative != null) {
                        onNegative.run();
                    }
                }
            });
            actions.addView(cancelBtn, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            View vDiv = new View(a);
            vDiv.setBackgroundColor(Theme.STROKE);
            actions.addView(vDiv, Ui.llp(Math.max(1, Ui.dp(0.6f)), Ui.dp(46f)));
        }
        TextView okBtn = actionButton(a, positiveLabel == null ? "确定" : positiveLabel,
                positiveColor, true, new Runnable() {
                    @Override
                    public void run() {
                        d.dismiss();
                        if (onPositive != null) {
                            onPositive.run();
                        }
                    }
                });
        actions.addView(okBtn, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return actions;
    }

    private static TextView actionButton(Activity a, String label, int color,
                                         boolean medium, final Runnable r) {
        TextView b = Ui.text(a, label, Theme.T_BODY, color,
                medium ? Theme.medium() : Theme.regular());
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(Ui.dp(46f));
        Ui.clickable(b, r);
        return b;
    }

    private static int maxHeight(Activity a, float fraction) {
        return (int) (a.getResources().getDisplayMetrics().heightPixels * fraction);
    }

    private static int navBarHeight(Activity a) {
        try {
            int id = a.getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            return id > 0 ? a.getResources().getDimensionPixelSize(id) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 高度封顶的 ScrollView：内容少时包裹内容，内容多时最多占 maxH。 */
    private static final class BoundedScrollView extends ScrollView {
        private final int maxH;

        BoundedScrollView(Context c, int maxH) {
            super(c);
            this.maxH = Math.max(1, maxH);
            setVerticalScrollBarEnabled(false);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int cap = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, cap);
        }
    }
}
