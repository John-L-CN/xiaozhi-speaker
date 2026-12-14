package com.xiaozhi.speaker.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

/**
 * 极简对话状态胶囊：取代整屏发光大球，零常驻动画零过绘，老设备不卡顿也不挡时钟。
 */
public class StatusOrb extends LinearLayout {

    public static final String SLEEP = "sleep";
    public static final String WAKED = "waked";
    public static final String LISTENING = "listening";
    public static final String THINKING = "thinking";
    public static final String SPEAKING = "speaking";
    public static final String FOLLOWUP = "followup";

    private final DotView dot;
    private final TextView label;
    private String cur = SLEEP;
    private String connState = "";
    private String customLabel;
    private Runnable onClick;
    private Runnable onLongClick;

    public StatusOrb(Context c) {
        super(c);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(Ui.dp(12f), Ui.dp(7f), Ui.dp(13f), Ui.dp(7f));
        Ui.bg(this, Ui.roundStroke(Theme.CARD, 999f, Theme.STROKE, 0.8f));

        dot = new DotView(c);
        addView(dot, Ui.llp(Ui.dp(9f), Ui.dp(9f)));

        label = Ui.text(c, "小智 · 待机", Theme.T_SUB, Theme.TEXT, Theme.medium());
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setMaxWidth(Ui.dp(185f));
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(8f);
        addView(label, lp);

        setClickable(true);
        setFocusable(true);
        setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        setAlpha(0.72f);
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        setAlpha(1f);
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
                if (onClick != null) {
                    onClick.run();
                }
            }
        });
        setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (onLongClick != null) {
                    onLongClick.run();
                    return true;
                }
                return false;
            }
        });
        render();
    }

    public void refreshTheme() {
        Ui.bg(this, Ui.roundStroke(Theme.CARD, 999f, Theme.STROKE, 0.8f));
        label.setTextColor(Theme.TEXT);
        render();
    }

    public void setState(String s) {
        cur = s == null ? SLEEP : s;
        render();
    }

    public String state() {
        return cur;
    }

    public void setConnectionStatus(String st, String msg) {
        connState = st == null ? "" : st;
        if (SLEEP.equals(cur)) {
            if ("activating".equals(connState)) {
                customLabel = "待激活 · 点设置查看激活码";
            } else if ("error".equals(connState)) {
                customLabel = "未连小智 · 点按对话";
            } else if ("connected".equals(connState)) {
                customLabel = "小智已就绪 · 说「小智小智」";
            } else {
                customLabel = null;
            }
        }
        render();
    }

    public void setOnOrbClick(Runnable r) {
        onClick = r;
    }

    public void setOnOrbLongClick(Runnable r) {
        onLongClick = r;
    }

    public void setLabel(String text) {
        customLabel = text;
        render();
    }

    public void release() {
        // 无持续动画需要回收
    }

    private void render() {
        int dotColor;
        String txt;
        if (WAKED.equals(cur) || LISTENING.equals(cur)) {
            dotColor = Theme.GREEN;
            txt = "正在聆听…";
        } else if (THINKING.equals(cur)) {
            dotColor = Theme.ORANGE;
            txt = "小智思考中…";
        } else if (SPEAKING.equals(cur)) {
            dotColor = Theme.ACCENT;
            txt = "播报中 · 点按打断";
        } else if (FOLLOWUP.equals(cur)) {
            dotColor = Theme.GREEN;
            txt = "请继续说…";
        } else {
            dotColor = "connected".equals(connState) ? Theme.GREEN
                    : ("activating".equals(connState) || "error".equals(connState) ? Theme.ORANGE : Theme.TEXT_FAINT);
            txt = customLabel != null && customLabel.length() > 0 ? customLabel : "点按对话 · 或喊小智";
        }
        dot.setColor(dotColor);
        label.setText(txt);
    }

    private static final class DotView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int color = Theme.TEXT_FAINT;

        DotView(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        void setColor(int col) {
            color = col;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            float r = Math.min(getWidth(), getHeight()) / 2f;
            canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, r, p);
        }
    }
}
