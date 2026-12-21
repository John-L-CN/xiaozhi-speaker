package com.xiaozhi.speaker.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 苹果风大字号可滚动对话字幕卡片（支持完整多行换行、流式增量、多句答案自动顺延与清空）。
 */
public class CaptionStrip extends LinearLayout {

    private static final int MAX_HARD_LINES = 10;

    private final TextView headerLabel;
    private final TextView clearBtn;
    private final View divider;
    private final ScrollView scroll;
    private final LinearLayout lines;
    private final List<TextView> views = new ArrayList<TextView>();
    private final List<Boolean> isUser = new ArrayList<Boolean>();

    private int maxLines = 6;
    private Runnable onTap;
    private Runnable onVisibilityChange;
    private boolean hiding;
    private boolean partialUserOpen;
    private boolean replyStreaming;

    public CaptionStrip(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setClickable(true);
        setClipChildren(true);
        setClipToPadding(true);
        Ui.pad(this, 16f, 12f, 16f, 14f);

        // 顶部细栏：标题 + 右侧清空按钮
        LinearLayout header = Ui.row(c);
        header.setGravity(Gravity.CENTER_VERTICAL);

        headerLabel = Ui.text(c, "对话字幕", Theme.T_TINY, Theme.TEXT_DIM, Theme.medium());
        LinearLayout.LayoutParams hlp = Ui.llp(0, LayoutParams.WRAP_CONTENT);
        hlp.weight = 1f;
        header.addView(headerLabel, hlp);

        clearBtn = Ui.text(c, "清空", Theme.T_TINY, Theme.TEXT_DIM, Theme.medium());
        Ui.pad(clearBtn, 10f, 3f, 10f, 3f);
        Ui.clickable(clearBtn, new Runnable() {
            @Override
            public void run() {
                if (onTap != null) {
                    onTap.run();
                } else {
                    clear();
                }
            }
        });
        header.addView(clearBtn, Ui.llp(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams topLp = Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        topLp.bottomMargin = Ui.dp(6f);
        addView(header, topLp);

        divider = new View(c);
        LinearLayout.LayoutParams divLp = Ui.llp(LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(0.6f)));
        divLp.bottomMargin = Ui.dp(6f);
        addView(divider, divLp);

        // 可滚动对话列表（横向/竖向自适应撑满剩余空间，严格裁剪防止滚出顶栏重叠）
        scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setFillViewport(false);
        scroll.setClipChildren(true);
        scroll.setClipToPadding(true);
        scroll.setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);

        lines = Ui.column(c);
        lines.setGravity(Gravity.TOP);
        scroll.addView(lines, Ui.lp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams slp = Ui.llp(LayoutParams.MATCH_PARENT, 0);
        slp.weight = 1f;
        addView(scroll, slp);

        applyTheme();
        setAlpha(0f);
        setVisibility(View.GONE);
    }

    public void applyTheme() {
        int cardBg = Theme.isDark() ? Theme.alpha(Theme.CARD, 0.86f) : Theme.alpha(Theme.CARD, 0.92f);
        int border = Theme.isDark() ? Theme.alpha(0xFFFFFFFF, 0.14f) : Theme.STROKE;
        Ui.bg(this, Ui.roundStroke(cardBg, 20f, border, 0.9f));
        headerLabel.setTextColor(Theme.TEXT_DIM);
        clearBtn.setTextColor(Theme.TEXT_DIM);
        divider.setBackgroundColor(Theme.alpha(Theme.STROKE, 0.7f));
        Ui.pressable(clearBtn, 999f, Theme.alpha(Theme.CONTROL_BG, 0.8f), Theme.CARD_PRESS);
        for (int i = 0; i < views.size(); i++) {
            boolean u = isUser.get(i);
            views.get(i).setTextColor(u ? Theme.TEXT_DIM : Theme.TEXT);
        }
    }

    /** 最多保留消息条数（{@code ui.captionLines}，1..10）。 */
    public void setMaxLines(int n) {
        maxLines = Math.max(1, Math.min(MAX_HARD_LINES, n));
        while (views.size() > maxLines) {
            removeLine(0);
        }
    }

    public void setOnTap(Runnable r) {
        onTap = r;
    }

    public void setOnVisibilityChange(Runnable r) {
        onVisibilityChange = r;
    }

    /** 新一轮语音唤醒或聆听开始时调用，避免下一轮回复与上一轮合并。 */
    public void markNewTurn() {
        replyStreaming = false;
        partialUserOpen = false;
    }

    /** 用户一句话定稿：以「你：…」单独成段（替换同一轮临时识别文本）。 */
    public void addUser(String text) {
        if (text == null) {
            return;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return;
        }
        replyStreaming = false;
        if (partialUserOpen && !views.isEmpty() && isUser.get(views.size() - 1)) {
            views.get(views.size() - 1).setText("你：" + t);
            partialUserOpen = false;
            scrollToBottom();
            reveal();
            return;
        }
        partialUserOpen = false;
        String full = "你：" + t;
        // 避免本地技能回落 xz_send_text 时连续显示两条完全相同的用户提问
        if (!views.isEmpty() && isUser.get(views.size() - 1)
                && full.equals(views.get(views.size() - 1).getText().toString())) {
            scrollToBottom();
            reveal();
            return;
        }
        addLine(full, true);
    }

    /** ASR 中间结果：就地刷新上一条临时识别文本。 */
    public void showPartialUser(String text) {
        if (text == null) {
            return;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return;
        }
        replyStreaming = false;
        if (partialUserOpen && !views.isEmpty() && isUser.get(views.size() - 1)) {
            views.get(views.size() - 1).setText("你：" + t);
            scrollToBottom();
            reveal();
            return;
        }
        partialUserOpen = true;
        addLine("你：" + t, true);
    }

    /** 助手回复流式增量：首次起新行，后续拼接在同一条答案末尾。 */
    public void appendReply(String delta) {
        if (delta == null || delta.length() == 0) {
            return;
        }
        partialUserOpen = false;
        if (replyStreaming && !views.isEmpty() && !isUser.get(views.size() - 1)) {
            TextView v = views.get(views.size() - 1);
            v.setText(v.getText().toString() + delta);
            scrollToBottom();
            reveal();
            return;
        }
        replyStreaming = true;
        addLine(delta, false);
    }

    /** 助手单句回复定稿：若同一轮连续多句到达，追加换行顺延而不覆盖前句。 */
    public void finalizeReply(String text) {
        if (text == null) {
            return;
        }
        String t = text.trim();
        if (t.length() == 0) {
            return;
        }
        partialUserOpen = false;
        if (!views.isEmpty() && !isUser.get(views.size() - 1)) {
            TextView v = views.get(views.size() - 1);
            if (replyStreaming) {
                v.setText(t);
            } else {
                String cur = v.getText().toString().trim();
                if (!cur.endsWith(t)) {
                    v.setText(cur.length() == 0 ? t : (cur + "\n" + t));
                }
            }
            replyStreaming = false;
            scrollToBottom();
            reveal();
            return;
        }
        replyStreaming = false;
        addLine(t, false);
    }

    /** 空闲超时收起字幕卡片（保留历史消息，下次开口自动重新浮出）。 */
    public void dismissIdle() {
        replyStreaming = false;
        partialUserOpen = false;
        if (getVisibility() == View.GONE && hiding) {
            return;
        }
        hide(false);
    }

    /** 清空并淡出。 */
    public void clear() {
        replyStreaming = false;
        partialUserOpen = false;
        lines.removeAllViews();
        views.clear();
        isUser.clear();
        hide(true);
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
        TextView v = Ui.text(getContext(), text, user ? 14.5f : 17.5f,
                user ? Theme.TEXT_DIM : Theme.TEXT, user ? Theme.regular() : Theme.medium());
        v.setTypeface(user ? Theme.regular() : Theme.medium(), Typeface.NORMAL);
        v.setLineSpacing(Theme.dp(4f), 1.05f);
        v.setSingleLine(false);
        v.setMaxLines(Integer.MAX_VALUE);
        v.setGravity(Gravity.LEFT);
        if (!user) {
            Ui.pad(v, 0f, 2f, 0f, 2f);
        }
        LinearLayout.LayoutParams lp = Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = views.isEmpty() ? 0 : Ui.dp(user ? 10f : 6f);
        lines.addView(v, lp);
        views.add(v);
        isUser.add(user);
        while (views.size() > maxLines) {
            removeLine(0);
        }
        v.setAlpha(0f);
        v.setTranslationY(Ui.dp(6f));
        v.animate().alpha(1f).translationY(0f).setDuration(Theme.DUR).start();
        scrollToBottom();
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

    private void scrollToBottom() {
        scroll.post(new Runnable() {
            @Override
            public void run() {
                scroll.fullScroll(ScrollView.FOCUS_DOWN);
            }
        });
    }

    private void reveal() {
        hiding = false;
        boolean becameVisible = getVisibility() != View.VISIBLE;
        if (becameVisible) {
            setVisibility(View.VISIBLE);
            setAlpha(0f);
            setTranslationY(Ui.dp(8f));
            if (onVisibilityChange != null) {
                onVisibilityChange.run();
            }
        }
        animate().alpha(1f).translationY(0f).setDuration(Theme.DUR).start();
    }

    private void hide(final boolean requireEmpty) {
        hiding = true;
        if (onVisibilityChange != null) {
            onVisibilityChange.run();
        }
        animate().alpha(0f).translationY(Ui.dp(6f)).setDuration(Theme.DUR).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (hiding && (!requireEmpty || views.isEmpty())) {
                    setVisibility(View.GONE);
                    if (onVisibilityChange != null) {
                        onVisibilityChange.run();
                    }
                }
            }
        }).start();
    }
}
