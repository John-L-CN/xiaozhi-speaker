package com.tangbao.speaker.ui;

import android.content.Context;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.lyrics.LrcLine;
import com.tangbao.speaker.lyrics.LrcParser;
import com.tangbao.speaker.service.MusicPlayer;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Ui;

import java.util.List;

/**
 * 首页底部的两行同步歌词：当前句高亮放大，下一句用小字预告。
 *
 * <p>由 {@link HomeActivity} 决定显示位置与显隐；这里只负责按播放进度切换文本。
 * 每 250ms 的进度回调会调用 {@link #bind(MusicPlayer, int)}，只有歌词下标真正变化时才
 * setText/做动画，避免在旧设备上反复重排布局。
 */
public final class LyricsStrip extends LinearLayout {

    private final TextView currentView;
    private final TextView nextView;

    private List<LrcLine> boundLines;
    private int lastIndex = -2;
    private String lastCurrent = "";
    private String lastNext = "";

    public LyricsStrip(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setClickable(false);
        setFocusable(false);
        setClipChildren(false);
        Ui.pad(this, 18f, 9f, 18f, 10f);

        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        boolean compact = dm.heightPixels < Ui.dp(480f);
        // 大字号桌面歌词观感：当前句 27sp、下一句 16.5sp（小屏仍保持约 1.5 倍原字号）
        float currentSp = compact ? 22f : 27f;
        float nextSp = compact ? 14f : 16.5f;

        currentView = Ui.text(c, "", currentSp, Theme.TEXT, Theme.medium());
        currentView.setSingleLine(true);
        currentView.setEllipsize(TextUtils.TruncateAt.END);
        currentView.setGravity(Gravity.CENTER);
        currentView.setAlpha(1f);
        addView(currentView, Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        nextView = Ui.text(c, " ", nextSp, Theme.TEXT_DIM, Theme.regular());
        nextView.setSingleLine(true);
        nextView.setEllipsize(TextUtils.TruncateAt.END);
        nextView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nlp = Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        nlp.topMargin = Ui.dp(4f);
        addView(nextView, nlp);

        applyTheme();
    }

    public void configure(String align) {
        String a = align == null ? "center" : align.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"left".equals(a) && !"right".equals(a)) {
            a = "center";
        }
        int g = "left".equals(a) ? Gravity.LEFT : ("right".equals(a) ? Gravity.RIGHT : Gravity.CENTER_HORIZONTAL);
        setGravity(g);
        currentView.setGravity(g);
        nextView.setGravity(g);
    }

    public void applyTheme() {
        int cardBg = Theme.isDark() ? Theme.alpha(Theme.CARD, 0.74f) : Theme.alpha(Theme.CARD, 0.84f);
        int border = Theme.isDark() ? Theme.alpha(0xFFFFFFFF, 0.16f) : Theme.STROKE;
        Ui.bg(this, Ui.roundStroke(cardBg, 18f, border, 0.8f));
        currentView.setTextColor(Theme.TEXT);
        nextView.setTextColor(Theme.TEXT_DIM);
    }

    /**
     * 按当前播放位置刷新两行歌词。
     *
     * @param mp          播放器
     * @param positionMs  当前播放位置（毫秒）
     */
    public void bind(MusicPlayer mp, int positionMs) {
        List<LrcLine> lines = mp == null ? null : mp.lyrics();
        if (lines == null || lines.isEmpty()) {
            reset();
            return;
        }
        if (lines != boundLines) {
            boundLines = lines;
            lastIndex = -2;
            lastCurrent = "";
            lastNext = "";
            nextView.setText(" ");
            nextView.setVisibility(View.INVISIBLE);
        }
        int idx = LrcParser.indexAt(lines, positionMs);
        if (idx < 0) {
            reset();
            return;
        }
        if (idx == lastIndex) {
            return;
        }
        boolean visible = getVisibility() == View.VISIBLE;
        boolean wasEmpty = lastIndex == -2;
        lastIndex = idx;
        String cur = lines.get(idx).text;
        String next = idx + 1 < lines.size() ? lines.get(idx + 1).text : "";
        if (!cur.equals(lastCurrent)) {
            lastCurrent = cur;
            currentView.setText(cur);
            if (visible && !wasEmpty) {
                currentView.animate().cancel();
                currentView.setAlpha(0f);
                currentView.setTranslationY(Ui.dp(5f));
                currentView.animate().alpha(1f).translationY(0f)
                        .setDuration(Theme.DUR_FAST).start();
            } else {
                currentView.setAlpha(1f);
                currentView.setTranslationY(0f);
            }
        }
        if (!next.equals(lastNext)) {
            lastNext = next;
            nextView.setText(next.length() > 0 ? next : " ");
            nextView.setVisibility(next.length() > 0 ? View.VISIBLE : View.INVISIBLE);
        }
        setContentDescription(cur + (next.length() > 0 ? "，下一句：" + next : ""));
    }

    private void reset() {
        if (lastIndex == -2 && lastCurrent.length() == 0) {
            return;
        }
        boundLines = null;
        lastIndex = -2;
        lastCurrent = "";
        lastNext = "";
        currentView.setText("");
        nextView.setText(" ");
        nextView.setVisibility(View.INVISIBLE);
        setContentDescription("");
    }
}
