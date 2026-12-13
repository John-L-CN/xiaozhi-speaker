package com.xiaozhi.speaker.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

/**
 * 主页常驻交互层：右下角竖排圆形毛玻璃按扭 + 左下角服务状态胶囊。
 *
 * <p>按扭直径 48dp：半透明圆底 + 1px 描边 + 左上高光模拟玻璃质感，图标用 {@link IconDraw}。
 * 整体可用 {@link #setChromeVisible(boolean, boolean)} 淡出，进入「全屏时钟」模式。
 */
public class HomeChrome extends FrameLayout {

    private final RoundButton settings;
    private final RoundButton alarm;
    private final RoundButton album;
    private final RoundButton mic;

    private final LinearLayout pill;
    private final Dot dot;
    private final TextView pillText;

    private final LinearLayout buttons;
    private final int btnDp;
    private final int gapDp;

    private Runnable onSettings;
    private Runnable onAlarm;
    private Runnable onAlbum;
    private Runnable onMic;
    private boolean chromeVisible = true;
    private boolean micOn = true;

    public HomeChrome(Context c) {
        super(c);
        setClipChildren(false);

        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int hDp = Math.round(dm.heightPixels / Math.max(1f, dm.density));
        boolean compact = hDp < 400;   // 矮屏（手机横屏）收紧一档，避免压到右上天气
        btnDp = compact ? 44 : 48;
        gapDp = compact ? 8 : 12;

        // 右下：竖排圆钮（自上而下 设置 → 闹钟 → 相册 → 麦克风）
        buttons = Ui.column(c);
        buttons.setGravity(Gravity.CENTER_HORIZONTAL);
        settings = new RoundButton(c, IconDraw.GEAR);
        alarm = new RoundButton(c, IconDraw.ALARM);
        album = new RoundButton(c, IconDraw.PHOTO);
        mic = new RoundButton(c, IconDraw.MIC);
        addButton(settings);
        addButton(alarm);
        addButton(album);
        addButton(mic);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.RIGHT | Gravity.BOTTOM;
        blp.rightMargin = Ui.dp(btnDp > 44 ? 22f : 18f);
        blp.bottomMargin = Ui.dp(btnDp > 44 ? 20f : 16f);
        addView(buttons, blp);

        // 左下：服务状态胶囊
        pill = Ui.row(c);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(Ui.dp(12f), Ui.dp(7f), Ui.dp(14f), Ui.dp(7f));
        Ui.bg(pill, Ui.roundStroke(Theme.alpha(Theme.CARD, 0.42f), Theme.R_PILL,
                Theme.alpha(Theme.TEXT, 0.10f), 0.8f));
        dot = new Dot(c);
        pill.addView(dot, Ui.llp(Ui.dp(8f), Ui.dp(8f)));
        pillText = Ui.text(c, "已暂停", Theme.T_SUB, Theme.TEXT_DIM, Theme.medium());
        LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(8f);
        pill.addView(pillText, tlp);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.LEFT | Gravity.BOTTOM;
        plp.leftMargin = Ui.dp(btnDp > 44 ? 22f : 18f);
        plp.bottomMargin = Ui.dp(btnDp > 44 ? 20f : 16f);
        addView(pill, plp);

        bind(settings, 0);
        bind(alarm, 1);
        bind(album, 2);
        bind(mic, 3);

        mic.setColor(Theme.TEXT);
        setServiceRunning(false);
    }

    private void addButton(View v) {
        LinearLayout.LayoutParams lp = Ui.llp(Ui.dp(btnDp), Ui.dp(btnDp));
        lp.topMargin = buttons.getChildCount() == 0 ? 0 : Ui.dp(gapDp);
        buttons.addView(v, lp);
    }

    private void bind(final RoundButton b, final int which) {
        Ui.clickable(b, new Runnable() {
            @Override
            public void run() {
                Runnable r = which == 0 ? onSettings : which == 1 ? onAlarm
                        : which == 2 ? onAlbum : onMic;
                if (r != null) {
                    r.run();
                }
            }
        });
    }

    public void setOnSettings(Runnable r) {
        onSettings = r;
    }

    public void setOnAlarm(Runnable r) {
        onAlarm = r;
    }

    public void setOnAlbum(Runnable r) {
        onAlbum = r;
    }

    public void setOnMicToggle(Runnable r) {
        onMic = r;
    }

    /** 麦克风开关同步：关闭时图标变为 MIC_OFF 且转橙色。 */
    public void setMicOn(boolean on) {
        micOn = on;
        mic.setIcon(on ? IconDraw.MIC : IconDraw.MIC_OFF);
        mic.setColor(on ? Theme.TEXT : Theme.ORANGE);
    }

    public boolean micOn() {
        return micOn;
    }

    /** 左下胶囊：服务是否在聆听（绿点/灰点）。 */
    public void setServiceRunning(boolean running) {
        dot.setColor(running ? Theme.GREEN : Theme.TEXT_FAINT);
        pillText.setText(running ? "聆听中" : "已暂停");
        pillText.setTextColor(running ? Theme.TEXT_DIM : Theme.TEXT_FAINT);
        pill.animate().alpha(1f).setDuration(Theme.DUR_FAST).start();
    }

    public boolean chromeVisible() {
        return chromeVisible;
    }

    /** 双击背景切换：整层 chrome 淡出/淡入（同时下移/上移一点点，避免生硬）。 */
    public void setChromeVisible(boolean visible, boolean animate) {
        chromeVisible = visible;
        float target = visible ? 1f : 0f;
        float ty = visible ? 0f : Ui.dp(10f);
        if (!animate) {
            setAlpha(target);
            buttons.setTranslationY(ty);
            pill.setTranslationY(ty);
            setVisibility(visible ? VISIBLE : GONE);
            return;
        }
        if (visible) {
            setVisibility(VISIBLE);
        }
        animate().alpha(target).setDuration(Theme.DUR_SLOW)
                .setInterpolator(new AccelerateDecelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!chromeVisible) {
                            setVisibility(GONE);
                        }
                    }
                }).start();
        buttons.animate().translationY(ty).setDuration(Theme.DUR_SLOW)
                .setInterpolator(new AccelerateDecelerateInterpolator()).start();
        pill.animate().translationY(ty).setDuration(Theme.DUR_SLOW)
                .setInterpolator(new AccelerateDecelerateInterpolator()).start();
    }

    /** 48dp 圆形按钮：圆底 + 描边 + 玻璃高光 + 图标，自带按压缩放反馈。 */
    private static final class RoundButton extends View {

        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int icon;
        private int iconColor = Theme.TEXT;
        private Shader gloss;

        RoundButton(Context c, int icon) {
            super(c);
            this.icon = icon;
            fill.setStyle(Paint.Style.FILL);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Math.max(1f, Theme.dp(0.8f)));
            stroke.setColor(Theme.alpha(Theme.TEXT, 0.16f));
            glass.setStyle(Paint.Style.FILL);
            setClickable(true);
            setFocusable(true);
            setOnTouchListener(new OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            animate().scaleX(0.9f).scaleY(0.9f).alpha(0.75f)
                                    .setDuration(Theme.DUR_FAST)
                                    .setInterpolator(new DecelerateInterpolator()).start();
                            break;
                        case MotionEvent.ACTION_CANCEL:
                        case MotionEvent.ACTION_UP:
                            animate().scaleX(1f).scaleY(1f).alpha(1f)
                                    .setDuration(Theme.DUR)
                                    .setInterpolator(new AccelerateDecelerateInterpolator()).start();
                            break;
                        default:
                            break;
                    }
                    return false;
                }
            });
        }

        void setIcon(int icon) {
            this.icon = icon;
            invalidate();
        }

        void setColor(int color) {
            this.iconColor = color;
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w > 0 && h > 0) {
                gloss = new RadialGradient(w * 0.32f, h * 0.22f, w * 0.78f,
                        Theme.alpha(Theme.TEXT, 0.16f), Theme.alpha(Theme.TEXT, 0f),
                        Shader.TileMode.CLAMP);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float cx = w / 2f;
            float cy = h / 2f;
            float r = Math.min(w, h) / 2f - Theme.dp(0.5f);

            fill.setColor(Theme.alpha(Theme.CARD_HI, 0.62f));
            canvas.drawCircle(cx, cy, r, fill);

            if (gloss == null) {
                gloss = new LinearGradient(0, 0, 0, h,
                        Theme.alpha(Theme.TEXT, 0.14f), Theme.alpha(Theme.TEXT, 0f),
                        Shader.TileMode.CLAMP);
            }
            glass.setShader(gloss);
            canvas.drawCircle(cx, cy, r, glass);
            glass.setShader(null);

            canvas.drawCircle(cx, cy, r, stroke);
            IconDraw.draw(canvas, icon, cx, cy, Math.min(w, h) * 0.44f, iconColor, 1.6f);
        }
    }

    /** 8dp 状态点。 */
    private static final class Dot extends View {

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int color = Theme.TEXT_FAINT;

        Dot(Context c) {
            super(c);
        }

        void setColor(int color) {
            this.color = color;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float r = Math.min(w, h) / 2f;
            p.setColor(Theme.alpha(color, 0.28f));
            canvas.drawCircle(w / 2f, h / 2f, r, p);
            p.setColor(color);
            canvas.drawCircle(w / 2f, h / 2f, r * 0.62f, p);
        }
    }
}
