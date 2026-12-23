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

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

import org.json.JSONArray;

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

        label = Ui.text(c, "糖包 · 待机", Theme.T_SUB, Theme.TEXT, Theme.medium());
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
                customLabel = "请先配置 AI 对话服务";
            } else if ("error".equals(connState)) {
                customLabel = "AI 服务未就绪 · 点按设置";
            } else if ("connected".equals(connState)) {
                customLabel = readyHint();
            } else {
                customLabel = null;
            }
        }
        render();
    }

    /** 唤醒词或开关变化后刷新左上角就绪提示。 */
    public void refreshWakeHint() {
        if (SLEEP.equals(cur) && "connected".equals(connState)) {
            customLabel = readyHint();
        }
        render();
    }

    private String readyHint() {
        Context ctx = getContext();
        if (ctx == null || !Prefs.getBool(ctx, "wake.enabled", true)) {
            return "糖包已就绪 · 点按对话";
        }
        String word = firstActiveWakeWord(ctx);
        if (word.length() == 0) {
            return "糖包已就绪 · 点按对话";
        }
        return "糖包已就绪 · 说「" + word + "」";
    }

    private static String firstActiveWakeWord(Context ctx) {
        JSONArray arr = Prefs.words(ctx);
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String w = arr.optString(i, "").trim();
                if (w.length() == 0) {
                    continue;
                }
                // 高级音素行格式（x iǎo zh ì @名称）：优先取 @ 后面的展示名
                int at = w.indexOf('@');
                if (at >= 0 && at + 1 < w.length()) {
                    w = w.substring(at + 1).trim();
                }
                if (w.length() > 0) {
                    return w;
                }
            }
        }
        return "糖包糖包";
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
            txt = "糖包思考中…";
        } else if (SPEAKING.equals(cur)) {
            dotColor = Theme.ACCENT;
            txt = "播报中 · 点按打断";
        } else if (FOLLOWUP.equals(cur)) {
            dotColor = Theme.GREEN;
            txt = "请继续说…";
        } else {
            boolean wakeReady = Prefs.getBool(getContext(), "wake.enabled", true);
            dotColor = "connected".equals(connState) || wakeReady ? Theme.GREEN
                    : ("activating".equals(connState) || "error".equals(connState) ? Theme.ORANGE : Theme.TEXT_FAINT);
            txt = customLabel != null && customLabel.length() > 0 ? customLabel
                    : (readyHint().length() > 0 ? readyHint() : "点按对话 · 或喊糖包");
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
