package com.xiaozhi.speaker.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;

import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

/**
 * 底部居中极简控制坞：哑光胶囊容器，集成 监听开关 / 对话 / 音乐 / 闹钟 / 浅深主题 / 设置。
 */
public class HomeChrome extends LinearLayout {

    private final DockButton micBtn;
    private final DockButton talkBtn;
    private final DockButton musicBtn;
    private final DockButton alarmBtn;
    private final DockButton themeBtn;
    private final DockButton settingsBtn;

    private Runnable onSettings;
    private Runnable onAlarm;
    private Runnable onAlbum;
    private Runnable onMicToggle;
    private Runnable onTalk;
    private Runnable onMusic;
    private Runnable onThemeToggle;

    private boolean micOn = true;
    private boolean serviceRunning;
    private boolean visible = true;

    public HomeChrome(Context c) {
        super(c);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER);
        setPadding(Ui.dp(10f), Ui.dp(5f), Ui.dp(10f), Ui.dp(5f));
        Ui.bg(this, Ui.roundStroke(Theme.CARD, 28f, Theme.STROKE, 0.8f));

        micBtn = new DockButton(c, IconDraw.MIC);
        talkBtn = new DockButton(c, IconDraw.WAVE);
        musicBtn = new DockButton(c, IconDraw.SPEAKER);
        alarmBtn = new DockButton(c, IconDraw.ALARM);
        themeBtn = new DockButton(c, Theme.isDark() ? IconDraw.SUN : IconDraw.MOON);
        settingsBtn = new DockButton(c, IconDraw.GEAR);

        talkBtn.setAccented(true);

        addBtn(micBtn, 0);
        addBtn(talkBtn, 4);
        addBtn(musicBtn, 4);
        addBtn(alarmBtn, 4);
        addBtn(themeBtn, 4);
        addBtn(settingsBtn, 4);

        micBtn.setOnTap(new Runnable() {
            @Override
            public void run() {
                if (onMicToggle != null) {
                    onMicToggle.run();
                }
            }
        });
        talkBtn.setOnTap(new Runnable() {
            @Override
            public void run() {
                if (onTalk != null) {
                    onTalk.run();
                }
            }
        });
        musicBtn.setOnTap(new Runnable() {
            @Override
            public void run() {
                if (onMusic != null) {
                    onMusic.run();
                } else if (onAlbum != null) {
                    onAlbum.run();
                }
            }
        });
        alarmBtn.setOnTap(new Runnable() {
            @Override
            public void run() {
                if (onAlarm != null) {
                    onAlarm.run();
                }
            }
        });
        themeBtn.setOnTap(new Runnable() {
            @Override
            public void run() {
                if (onThemeToggle != null) {
                    onThemeToggle.run();
                }
            }
        });
        settingsBtn.setOnTap(new Runnable() {
            @Override
            public void run() {
                if (onSettings != null) {
                    onSettings.run();
                }
            }
        });
    }

    private void addBtn(DockButton b, float leftGapDp) {
        int size = Ui.dp(42f);
        LinearLayout.LayoutParams lp = Ui.llp(size, size);
        lp.leftMargin = Ui.dp(leftGapDp);
        addView(b, lp);
    }

    public void refreshTheme() {
        Ui.bg(this, Ui.roundStroke(Theme.CARD, 28f, Theme.STROKE, 0.8f));
        themeBtn.setIcon(Theme.isDark() ? IconDraw.SUN : IconDraw.MOON);
        micBtn.invalidate();
        talkBtn.invalidate();
        musicBtn.invalidate();
        alarmBtn.invalidate();
        themeBtn.invalidate();
        settingsBtn.invalidate();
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
        onMicToggle = r;
    }

    public void setOnTalk(Runnable r) {
        onTalk = r;
    }

    public void setOnMusic(Runnable r) {
        onMusic = r;
    }

    public void setOnThemeToggle(Runnable r) {
        onThemeToggle = r;
    }

    public void setMicOn(boolean on) {
        micOn = on;
        micBtn.setIcon(on ? IconDraw.MIC : IconDraw.MIC_OFF);
        micBtn.setDot(on ? Theme.GREEN : Theme.RED);
    }

    public boolean micOn() {
        return micOn;
    }

    public void setServiceRunning(boolean running) {
        serviceRunning = running;
        micBtn.setDot(running ? Theme.GREEN : Theme.TEXT_FAINT);
    }

    public boolean chromeVisible() {
        return visible;
    }

    public void setChromeVisible(boolean v, boolean animate) {
        visible = v;
        if (v) {
            setVisibility(View.VISIBLE);
            if (animate) {
                animate().alpha(1f).setDuration(Theme.DUR).start();
            } else {
                setAlpha(1f);
            }
        } else {
            if (animate) {
                animate().alpha(0f).setDuration(Theme.DUR).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!visible) {
                            setVisibility(View.INVISIBLE);
                        }
                    }
                }).start();
            } else {
                setAlpha(0f);
                setVisibility(View.INVISIBLE);
            }
        }
    }

    private static final class DockButton extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int icon;
        private boolean accented;
        private int dotColor;
        private boolean pressed;
        private Runnable onTap;

        DockButton(Context c, int icon) {
            super(c);
            this.icon = icon;
            setWillNotDraw(false);
            setClickable(true);
            setOnTouchListener(new View.OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            pressed = true;
                            invalidate();
                            break;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            pressed = false;
                            invalidate();
                            break;
                        default:
                            break;
                    }
                    return false;
                }
            });
            setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (onTap != null) {
                        onTap.run();
                    }
                }
            });
        }

        void setIcon(int i) {
            icon = i;
            invalidate();
        }

        void setAccented(boolean a) {
            accented = a;
            invalidate();
        }

        void setDot(int c) {
            dotColor = c;
            invalidate();
        }

        void setOnTap(Runnable r) {
            onTap = r;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - Ui.dp(2f);
            if (accented || pressed) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(pressed ? Theme.CARD_PRESS : Theme.ACCENT_DIM);
                canvas.drawCircle(cx, cy, r, p);
            }
            int iconColor = accented ? Theme.ACCENT : Theme.TEXT;
            IconDraw.draw(canvas, icon, cx, cy, Ui.dp(19f), iconColor, 1.8f);
            if (dotColor != 0) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(dotColor);
                canvas.drawCircle(cx + Ui.dp(9f), cy - Ui.dp(9f), Ui.dp(2.6f), p);
            }
        }
    }
}
