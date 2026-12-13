package com.xiaozhi.speaker.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 底部字幕区：最多 {@code ui.captionLines} 行。
 *
 * <p>{@code reply_delta} 逐字追加、{@code reply_final} 定稿覆盖；
 * {@code asr_final} 以「你：…」单独成行。无内容时整体淡出隐藏，
 * 文字带轻微阴影 + 半透明圆角底衬，任意照片背景上都可读。
 */
public class CaptionStrip extends LinearLayout {

    private static final int MAX_HARD_LINES = 6;

    private final LinearLayout lines;
    private final List<TextView> views = new ArrayList<TextView>();
    private final List<Boolean> isUser = new ArrayList<Boolean>();

    private int maxLines = 3;
    private Runnable onTap;
    private boolean hiding;

    public CaptionStrip(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setGravity(Gravity.BOTTOM);
        setClipChildren(false);
        setClipToPadding(false);
        setPadding(Ui.dp(16f), Ui.dp(12f), Ui.dp(16f), Ui.dp(12f));
        Ui.bg(this, Ui.roundStroke(Theme.alpha(Theme.BG, 0.34f), Theme.R_CARD,
                Theme.alpha(Theme.TEXT, 0.06f), 0.8f));

        lines = Ui.column(c);
        lines.setGravity(Gravity.BOTTOM);
        addView(lines, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        setAlpha(0f);
        setVisibility(View.GONE);
        setClickable(true);
        Ui.clickable(this, new Runnable() {
            @Override
            public void run() {
                if (onTap != null) {
                    onTap.run();
                } else {
                    clear();
                }
            }
        });
    }

    /** 最多显示行数（{@code ui.captionLines}，1..6）。 */
    public void setMaxLines(int n) {
        maxLines = Math.max(1, Math.min(MAX_HARD_LINES, n));
        while (views.size() > maxLines) {
            removeLine(0);
        }
    }

    public void setOnTap(Runnable r) {
        onTap = r;
    }

    /** 用户一句话定稿：以「你：…」前缀单独一行。 */
    public void addUser(String text) {
        if (text == null) {
            return;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return;
        }
        addLine("你：" + t, true);
    }

    /** ASR 中间结果：替换掉上一行「你：…」的临时内容（没有则新建）。 */
    public void showPartialUser(String text) {
        if (text == null) {
            return;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return;
        }
        if (!views.isEmpty()) {
            int last = views.size() - 1;
            if (isUser.get(last)) {
                views.get(last).setText("你：" + t);
                reveal();
                return;
            }
        }
        addLine("你：" + t, true);
    }

    /** 助手回复流式拼接；最后一行不是助手行时新起一行。 */
    public void appendReply(String delta) {
        if (delta == null || delta.length() == 0) {
            return;
        }
        if (!views.isEmpty()) {
            int last = views.size() - 1;
            if (!isUser.get(last)) {
                TextView v = views.get(last);
                v.setText(v.getText().toString() + delta);
                reveal();
                return;
            }
        }
        addLine(delta, false);
    }

    /** 助手回复定稿：覆盖最后一行助手文本（以最终答案为准）。 */
    public void finalizeReply(String text) {
        if (text == null) {
            return;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return;
        }
        if (!views.isEmpty()) {
            int last = views.size() - 1;
            if (!isUser.get(last)) {
                views.get(last).setText(t);
                reveal();
                return;
            }
        }
        addLine(t, false);
    }

    /** 清空并淡出（点击字幕 / 新一轮对话开始时）。 */
    public void clear() {
        lines.removeAllViews();
        views.clear();
        isUser.clear();
        hide();
    }

    public boolean isEmpty() {
        return views.isEmpty();
    }

    public List<String> texts() {
        List<String> out = new ArrayList<String>();
        for (TextView v : views) {
            out.add(v.getText().toString());
        }
        return out;
    }

    // ---- 内部 ----

    private void addLine(String text, boolean user) {
        TextView v = Ui.text(getContext(), text, user ? Theme.T_SUB : Theme.T_HEAD,
                user ? Theme.TEXT_DIM : Theme.TEXT, user ? Theme.regular() : Theme.regular());
        v.setTypeface(user ? Theme.regular() : Theme.medium(), Typeface.NORMAL);
        v.setShadowLayer(Theme.dp(6f), 0f, Theme.dp(1.5f), Theme.alpha(Theme.BG, 0.85f));
        v.setLineSpacing(Theme.dp(2f), 1f);
        v.setMaxLines(3);
        v.setGravity(Gravity.LEFT);
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = views.isEmpty() ? 0 : Ui.dp(4f);
        lines.addView(v, lp);
        views.add(v);
        isUser.add(user);
        while (views.size() > maxLines) {
            removeLine(0);
        }
        v.setAlpha(0f);
        v.setTranslationY(Ui.dp(6f));
        v.animate().alpha(1f).translationY(0f).setDuration(Theme.DUR).start();
        reveal();
    }

    private void removeLine(int i) {
        TextView v = views.remove(i);
        isUser.remove(i);
        lines.removeView(v);
        if (!views.isEmpty()) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) views.get(0).getLayoutParams();
            lp.topMargin = 0;
            views.get(0).setLayoutParams(lp);
        }
    }

    private void reveal() {
        hiding = false;
        if (getVisibility() != View.VISIBLE) {
            setVisibility(View.VISIBLE);
            setAlpha(0f);
            setTranslationY(Ui.dp(8f));
        }
        animate().alpha(1f).translationY(0f).setDuration(Theme.DUR).start();
    }

    private void hide() {
        hiding = true;
        animate().alpha(0f).translationY(Ui.dp(6f)).setDuration(Theme.DUR).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (hiding && views.isEmpty()) {
                    setVisibility(View.GONE);
                }
            }
        }).start();
    }
}
