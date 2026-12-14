package com.xiaozhi.speaker.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.service.MusicPlayer;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

import java.util.Locale;

/**
 * 苹果风（iOS StandBy / 控制中心风格）媒体播放控件卡片，统一服务于音乐与有声绘本：
 * 支持播放/暂停、上一首/下一首、快退 15 秒 / 快进 15 秒、可拖拽时间轴、缓冲进度与停止按钮。
 */
public final class ApplePlayerCard extends LinearLayout {

    /** 控制动作回调。 */
    public interface Listener {
        void onPlayPause();
        void onPrev();
        void onNext();
        void onSeekBy(int deltaMs);
        void onSeekTo(int positionMs);
        void onStop();
        void onOpenDetail();
    }

    private static final int SEEK_STEP_MS = 15_000;

    private final TextView badgeView;
    private final TextView titleView;
    private final TextView subtitleView;
    private final GlyphButton stopBtn;
    private final MediaScrubber scrubber;
    private final TextView posView;
    private final TextView statusHintView;
    private final TextView durView;
    private final GlyphButton prevBtn;
    private final GlyphButton back15Btn;
    private final GlyphButton playPauseBtn;
    private final GlyphButton fwd15Btn;
    private final GlyphButton nextBtn;

    private Listener listener;
    private boolean lastIsBook = false;
    private boolean lastPaused = false;
    private int lastState = MusicPlayer.S_IDLE;

    public ApplePlayerCard(Context c) {
        super(c);
        setOrientation(VERTICAL);
        // 拦截卡片区域点击，避免误触底层的双击熄屏/页面手势
        setClickable(true);
        setFocusable(true);
        Ui.pad(this, 16f, 14f, 16f, 14f);

        // 1) 顶部：类型标签 + 曲名/绘本名与副标题 + 停止按钮
        LinearLayout top = Ui.row(c);
        top.setGravity(Gravity.CENTER_VERTICAL);

        badgeView = Ui.text(c, "音乐", Theme.T_TINY, Theme.ACCENT, Theme.medium());
        Ui.pad(badgeView, 8f, 3f, 8f, 3f);
        LinearLayout.LayoutParams blp = Ui.llp(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        blp.rightMargin = Ui.dp(10f);
        top.addView(badgeView, blp);

        LinearLayout metaCol = Ui.column(c);
        titleView = Ui.text(c, "", 16.5f, Theme.TEXT, Theme.medium());
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        titleView.setMarqueeRepeatLimit(-1);
        titleView.setSelected(true);
        metaCol.addView(titleView);

        subtitleView = Ui.text(c, "", 12.5f, Theme.TEXT_DIM, Theme.regular());
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(1.5f);
        metaCol.addView(subtitleView, slp);

        Ui.clickable(metaCol, new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onOpenDetail();
                }
            }
        });
        LinearLayout.LayoutParams mlp = Ui.llp(0, LayoutParams.WRAP_CONTENT);
        mlp.weight = 1f;
        top.addView(metaCol, mlp);

        stopBtn = new GlyphButton(c, Ui.dp(32f), IconDraw.CLOSE, false);
        stopBtn.setContentDescription("停止播放");
        Ui.clickable(stopBtn, new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onStop();
                }
            }
        });
        LinearLayout.LayoutParams stLp = Ui.llp(Ui.dp(32f), Ui.dp(32f));
        stLp.leftMargin = Ui.dp(8f);
        top.addView(stopBtn, stLp);

        addView(top, Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        // 2) 中段：苹果风可拖拽时间轴 + 时间刻度
        scrubber = new MediaScrubber(c, new MediaScrubber.Callback() {
            @Override
            public void onPreview(int positionMs, int durationMs) {
                posView.setText(formatTime(positionMs));
                if (durationMs > 0) {
                    durView.setText("-" + formatTime(Math.max(0, durationMs - positionMs)));
                }
            }

            @Override
            public void onCommit(int positionMs) {
                if (listener != null) {
                    listener.onSeekTo(positionMs);
                }
            }
        });
        LinearLayout.LayoutParams scLp = Ui.llp(LayoutParams.MATCH_PARENT, Ui.dp(24f));
        scLp.topMargin = Ui.dp(10f);
        addView(scrubber, scLp);

        LinearLayout times = Ui.row(c);
        times.setGravity(Gravity.CENTER_VERTICAL);
        posView = Ui.text(c, "00:00", 11.5f, Theme.TEXT_DIM, Theme.medium());
        statusHintView = Ui.text(c, "", 11f, Theme.TEXT_FAINT, Theme.regular());
        statusHintView.setGravity(Gravity.CENTER);
        durView = Ui.text(c, "--:--", 11.5f, Theme.TEXT_DIM, Theme.medium());
        durView.setGravity(Gravity.END);
        applyTabular(posView);
        applyTabular(durView);

        times.addView(posView, Ui.llp(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams shLp = Ui.llp(0, LayoutParams.WRAP_CONTENT);
        shLp.weight = 1f;
        times.addView(statusHintView, shLp);
        times.addView(durView, Ui.llp(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams tRowLp = Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        tRowLp.topMargin = Ui.dp(1f);
        addView(times, tRowLp);

        // 3) 底部：上一首 / -15s / 播放暂停 / +15s / 下一首
        LinearLayout controls = Ui.row(c);
        controls.setGravity(Gravity.CENTER);

        prevBtn = new GlyphButton(c, Ui.dp(38f), IconDraw.PREV_TRACK, false);
        prevBtn.setContentDescription("上一首");
        back15Btn = new GlyphButton(c, Ui.dp(40f), IconDraw.SEEK_BACK, false);
        back15Btn.setContentDescription("后退 15 秒");
        playPauseBtn = new GlyphButton(c, Ui.dp(48f), IconDraw.PAUSE, true);
        playPauseBtn.setContentDescription("播放或暂停");
        fwd15Btn = new GlyphButton(c, Ui.dp(40f), IconDraw.SEEK_FWD, false);
        fwd15Btn.setContentDescription("快进 15 秒");
        nextBtn = new GlyphButton(c, Ui.dp(38f), IconDraw.NEXT_TRACK, false);
        nextBtn.setContentDescription("下一首");

        Ui.clickable(prevBtn, () -> { if (listener != null) listener.onPrev(); });
        Ui.clickable(back15Btn, () -> { if (listener != null) listener.onSeekBy(-SEEK_STEP_MS); });
        Ui.clickable(playPauseBtn, () -> { if (listener != null) listener.onPlayPause(); });
        Ui.clickable(fwd15Btn, () -> { if (listener != null) listener.onSeekBy(SEEK_STEP_MS); });
        Ui.clickable(nextBtn, () -> { if (listener != null) listener.onNext(); });

        addControlButton(controls, prevBtn, 0);
        addControlButton(controls, back15Btn, 10f);
        addControlButton(controls, playPauseBtn, 14f);
        addControlButton(controls, fwd15Btn, 14f);
        addControlButton(controls, nextBtn, 10f);

        LinearLayout.LayoutParams cLp = Ui.llp(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        cLp.topMargin = Ui.dp(10f);
        addView(controls, cLp);

        applyTheme();
    }

    private void addControlButton(LinearLayout row, View btn, float leftGapDp) {
        int size = ((LayoutParams) btn.getLayoutParams()) != null
                ? btn.getLayoutParams().width
                : Ui.dp(40f);
        if (btn instanceof GlyphButton) {
            size = ((GlyphButton) btn).boxSize();
        }
        LinearLayout.LayoutParams lp = Ui.llp(size, size);
        if (leftGapDp > 0f) {
            lp.leftMargin = Ui.dp(leftGapDp);
        }
        row.addView(btn, lp);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void render(MusicPlayer mp) {
        if (mp == null || !mp.isActive()) {
            setVisibility(View.GONE);
            return;
        }
        lastState = mp.state();
        lastPaused = mp.isPaused();
        lastIsBook = mp.isPictureBook();

        String name = mp.currentName();
        String artist = mp.currentArtist();
        int idx = mp.queueIndex();
        int tot = mp.queueTotal();
        String stateText = mp.stateText();

        if (getVisibility() != View.VISIBLE) {
            setVisibility(View.VISIBLE);
        }

        badgeView.setText(lastIsBook ? "绘本" : "音乐");
        updateAccentColors();

        String displayTitle = name != null && name.length() > 0 ? name : stateText;
        if (!displayTitle.equals(titleView.getText().toString())) {
            titleView.setText(displayTitle);
        }

        StringBuilder sub = new StringBuilder();
        if (artist != null && artist.length() > 0) {
            sub.append(artist);
        }
        if (tot > 1 && idx > 0) {
            if (sub.length() > 0) {
                sub.append(" · ");
            }
            sub.append(idx).append('/').append(tot);
        } else if (sub.length() == 0 && (lastState == MusicPlayer.S_SEARCHING
                || lastState == MusicPlayer.S_RESOLVING || lastState == MusicPlayer.S_PREPARING)) {
            sub.append(stateText);
        } else if (sub.length() == 0) {
            sub.append(lastIsBook ? "有声绘本连播" : "正在播放");
        }
        subtitleView.setText(sub.toString());

        playPauseBtn.setIcon(lastPaused ? IconDraw.PLAY : IconDraw.PAUSE);

        if (lastState == MusicPlayer.S_SEARCHING || lastState == MusicPlayer.S_RESOLVING
                || lastState == MusicPlayer.S_PREPARING) {
            statusHintView.setText(stateText);
        } else if (lastPaused) {
            statusHintView.setText("已暂停");
        } else {
            statusHintView.setText("");
        }

        updateProgress(mp.currentPositionMs(), mp.durationMs(), mp.bufferedPercent());
    }

    public void updateProgress(int posMs, int durMs, int bufferedPct) {
        scrubber.update(posMs, durMs, bufferedPct);
        if (!scrubber.isDragging()) {
            posView.setText(formatTime(posMs));
            if (durMs > 0) {
                durView.setText(formatTime(durMs));
            } else {
                durView.setText("--:--");
            }
        }
    }

    public void applyTheme() {
        int cardBg = Theme.isDark() ? Theme.alpha(Theme.CARD, 0.86f) : Theme.alpha(Theme.CARD, 0.92f);
        int border = Theme.isDark() ? Theme.alpha(0xFFFFFFFF, 0.14f) : Theme.STROKE;
        Ui.bg(this, Ui.roundStroke(cardBg, 22f, border, 0.9f));

        titleView.setTextColor(Theme.TEXT);
        subtitleView.setTextColor(Theme.TEXT_DIM);
        posView.setTextColor(Theme.TEXT_DIM);
        statusHintView.setTextColor(Theme.TEXT_FAINT);
        durView.setTextColor(Theme.TEXT_DIM);

        stopBtn.refreshTheme();
        prevBtn.refreshTheme();
        back15Btn.refreshTheme();
        playPauseBtn.refreshTheme();
        fwd15Btn.refreshTheme();
        nextBtn.refreshTheme();
        scrubber.invalidate();
        updateAccentColors();
    }

    private void updateAccentColors() {
        int accent = lastIsBook ? Theme.PURPLE : Theme.ACCENT;
        badgeView.setTextColor(accent);
        Ui.bg(badgeView, Ui.round(Theme.alpha(accent, 0.18f), 999f));
        scrubber.setAccentColor(accent);
    }

    /** 毫秒格式化为 `mm:ss` 或 `H:mm:ss`（无效/负值返回 `00:00`）。 */
    public static String formatTime(int ms) {
        if (ms <= 0) {
            return "00:00";
        }
        int totalSec = ms / 1000;
        int sec = totalSec % 60;
        int min = (totalSec / 60) % 60;
        int hr = totalSec / 3600;
        if (hr > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hr, min, sec);
        }
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private static void applyTabular(TextView tv) {
        if (Build.VERSION.SDK_INT >= 21) {
            tv.setFontFeatureSettings("tnum");
        }
    }

    // ---------------------------------------------------------------- 内置苹果风按钮

    private static final class GlyphButton extends View {
        private final int sizePx;
        private final boolean primary;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int icon;
        private boolean pressed;

        GlyphButton(Context c, int sizePx, int icon, boolean primary) {
            super(c);
            this.sizePx = sizePx;
            this.icon = icon;
            this.primary = primary;
            setClickable(true);
        }

        int boxSize() {
            return sizePx;
        }

        void setIcon(int icon) {
            if (this.icon != icon) {
                this.icon = icon;
                invalidate();
            }
        }

        void refreshTheme() {
            invalidate();
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            boolean now = isPressed();
            if (now != pressed) {
                pressed = now;
                animate().scaleX(now ? 0.91f : 1f).scaleY(now ? 0.91f : 1f)
                        .setDuration(110).start();
                invalidate();
            }
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(sizePx, sizePx);
        }

        @Override
        protected void onDraw(Canvas c) {
            float r = Math.min(getWidth(), getHeight()) * 0.5f;
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            if (primary) {
                bgPaint.setColor(pressed ? Theme.mix(Theme.TEXT, Theme.CARD, 0.25f) : Theme.TEXT);
                c.drawCircle(cx, cy, r - Theme.dp(1f), bgPaint);
                IconDraw.draw(c, icon, cx, cy, sizePx * 0.44f, Theme.BG, 1.55f);
            } else {
                int baseBg = Theme.alpha(Theme.CONTROL_BG, Theme.isDark() ? 0.72f : 0.85f);
                bgPaint.setColor(pressed ? Theme.CARD_PRESS : baseBg);
                c.drawCircle(cx, cy, r - Theme.dp(1f), bgPaint);
                IconDraw.draw(c, icon, cx, cy, sizePx * 0.46f, Theme.TEXT, 1.55f);
            }
        }
    }

    // ---------------------------------------------------------------- 可拖拽时间轴

    private static final class MediaScrubber extends View {
        interface Callback {
            void onPreview(int positionMs, int durationMs);
            void onCommit(int positionMs);
        }

        private final Callback callback;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bar = new RectF();
        private int durationMs;
        private int positionMs;
        private int bufferedPercent;
        private int dragPosMs;
        private boolean dragging;
        private int accentColor = Theme.ACCENT;

        MediaScrubber(Context c, Callback callback) {
            super(c);
            this.callback = callback;
        }

        void setAccentColor(int color) {
            if (accentColor != color) {
                accentColor = color;
                invalidate();
            }
        }

        boolean isDragging() {
            return dragging;
        }

        void update(int posMs, int durMs, int bufPct) {
            this.positionMs = Math.max(0, posMs);
            this.durationMs = Math.max(0, durMs);
            this.bufferedPercent = Math.max(0, Math.min(100, bufPct));
            if (!dragging) {
                invalidate();
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (durationMs <= 0) {
                return super.onTouchEvent(e);
            }
            float pad = Theme.dp(7f);
            float usable = Math.max(1f, getWidth() - pad * 2f);
            float frac = Math.max(0f, Math.min(1f, (e.getX() - pad) / usable));
            int targetMs = Math.round(durationMs * frac);

            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    dragging = true;
                    dragPosMs = targetMs;
                    callback.onPreview(dragPosMs, durationMs);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging) {
                        dragPosMs = targetMs;
                        callback.onPreview(dragPosMs, durationMs);
                        invalidate();
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    if (dragging) {
                        dragPosMs = targetMs;
                        dragging = false;
                        callback.onCommit(dragPosMs);
                        invalidate();
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    invalidate();
                    return true;
                default:
                    break;
            }
            return super.onTouchEvent(e);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float pad = Theme.dp(7f);
            float barH = Theme.dp(dragging ? 7f : 4.5f);
            float cy = h * 0.5f;
            float left = pad;
            float right = Math.max(left + 1f, w - pad);
            float span = right - left;

            // 底轨
            trackPaint.setColor(Theme.alpha(Theme.TEXT, 0.16f));
            bar.set(left, cy - barH * 0.5f, right, cy + barH * 0.5f);
            c.drawRoundRect(bar, barH * 0.5f, barH * 0.5f, trackPaint);

            // 缓冲条
            if (durationMs > 0 && bufferedPercent > 0) {
                float bufRight = left + span * (bufferedPercent / 100f);
                trackPaint.setColor(Theme.alpha(Theme.TEXT, 0.25f));
                bar.set(left, cy - barH * 0.5f, Math.min(right, bufRight), cy + barH * 0.5f);
                c.drawRoundRect(bar, barH * 0.5f, barH * 0.5f, trackPaint);
            }

            // 已播放进度 + 滑块圆点
            if (durationMs > 0) {
                int showPos = dragging ? dragPosMs : positionMs;
                float frac = Math.max(0f, Math.min(1f, showPos / (float) durationMs));
                float curX = left + span * frac;
                trackPaint.setColor(accentColor);
                bar.set(left, cy - barH * 0.5f, Math.max(left + barH, curX), cy + barH * 0.5f);
                c.drawRoundRect(bar, barH * 0.5f, barH * 0.5f, trackPaint);

                float thumbR = Theme.dp(dragging ? 7.2f : 5.2f);
                trackPaint.setColor(0xFFFFFFFF);
                c.drawCircle(curX, cy, thumbR, trackPaint);
            }
        }
    }
}
