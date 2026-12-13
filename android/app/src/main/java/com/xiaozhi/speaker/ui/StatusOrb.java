package com.xiaozhi.speaker.ui;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

/**
 * 中央状态球：三层同心圆环 + 呼吸动画，颜色/速度随对话状态变化，下方一行状态文案。
 *
 * <p>状态：sleep 冷灰蓝（很慢）/ waked 亮蓝 / listening 蓝（呼吸更快）/ thinking 紫（旋转弧线）
 * / speaking 绿（波形律动）/ followup 蓝（等待续话）。
 */
public class StatusOrb extends LinearLayout {

    public static final String SLEEP = "sleep";
    public static final String WAKED = "waked";
    public static final String LISTENING = "listening";
    public static final String THINKING = "thinking";
    public static final String SPEAKING = "speaking";
    public static final String FOLLOWUP = "followup";

    private final Art art;
    private final TextView label;
    private String state = SLEEP;

    public StatusOrb(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setClipChildren(false);

        art = new Art(c);
        int size = Ui.dp(120f);
        addView(art, Ui.llp(size, size));

        label = Ui.text(c, "", Theme.T_BODY, Theme.TEXT_DIM, Theme.medium());
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setShadowLayer(Theme.dp(6f), 0f, Theme.dp(1f), Theme.alpha(Theme.BG, 0.7f));
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(10f);
        addView(label, lp);

        setState(SLEEP);
    }

    /** 切换状态（sleep/waked/listening/thinking/speaking/followup）。 */
    public void setState(String s) {
        String next = s == null || s.length() == 0 ? SLEEP : s;
        boolean changed = !next.equals(state);
        state = next;
        if (changed) {
            art.applyState(next, true);
            label.setText(labelFor(next));
            label.setAlpha(0.2f);
            label.animate().alpha(1f).setDuration(Theme.DUR).start();
        } else {
            label.setText(labelFor(next));
        }
    }

    public String state() {
        return state;
    }

    /** 点按状态球（Activity 决定是「停止播报」还是「立即聆听」）。 */
    public void setOnOrbClick(Runnable r) {
        art.setOnTap(r);
    }

    /** 长按状态球（打开设置）。 */
    public void setOnOrbLongClick(Runnable r) {
        art.setOnHold(r);
    }

    /** 文案外部切换（例如提示配置）。 */
    public void setLabel(String text) {
        label.setText(text);
    }

    /** Activity 销毁时释放动画。 */
    public void release() {
        art.release();
    }

    private static String labelFor(String s) {
        if (LISTENING.equals(s)) {
            return "正在聆听…";
        }
        if (THINKING.equals(s)) {
            return "正在思考…";
        }
        if (SPEAKING.equals(s)) {
            return "正在播报…";
        }
        if (WAKED.equals(s)) {
            return "我在";
        }
        if (FOLLOWUP.equals(s)) {
            return "那就继续说吧…";
        }
        return "说“小智小智”唤醒";
    }

    /** 状态球本体：全部 Canvas 绘制，单一 ValueAnimator 驱动，不额外开线程。 */
    private static final class Art extends View {

        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();

        private ValueAnimator anim;
        private float phase;
        private String state = SLEEP;
        private int color = Theme.TEXT_FAINT;

        private Runnable onTap;
        private Runnable onHold;
        private boolean pressed;

        Art(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            arc.setStyle(Paint.Style.STROKE);
            arc.setStrokeCap(Paint.Cap.ROUND);
            dot.setStyle(Paint.Style.FILL);
            bar.setStyle(Paint.Style.FILL);
            setClickable(true);
            setFocusable(true);

            setOnTouchListener(new OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            down();
                            break;
                        case MotionEvent.ACTION_UP:
                            up();
                            break;
                        case MotionEvent.ACTION_CANCEL:
                            cancel();
                            break;
                        case MotionEvent.ACTION_MOVE:
                            break;
                        default:
                            break;
                    }
                    return false;
                }
            });
            setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (onTap != null) {
                        onTap.run();
                    }
                }
            });
            setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    if (onHold != null) {
                        onHold.run();
                        return true;
                    }
                    return false;
                }
            });
        }

        private void down() {
            pressed = true;
            animate().scaleX(0.93f).scaleY(0.93f).alpha(0.85f)
                    .setDuration(Theme.DUR_FAST)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }

        private void up() {
            if (!pressed) {
                return;
            }
            pressed = false;
            animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(Theme.DUR)
                    .setInterpolator(new AccelerateDecelerateInterpolator()).start();
        }

        private void cancel() {
            pressed = false;
            animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(Theme.DUR_FAST).start();
        }

        void setOnTap(Runnable r) {
            onTap = r;
        }

        void setOnHold(Runnable r) {
            onHold = r;
        }

        private float stroke(float dp) {
            return Theme.dp(dp);
        }

        void applyState(final String s, boolean animateColor) {
            int next = colorOf(s);
            long dur = durationOf(s);
            ring.setStrokeWidth(stroke(THINKING.equals(s) ? 2.2f : 1.8f));
            arc.setStrokeWidth(stroke(2.4f));
            if (animateColor) {
                ValueAnimator ca = ValueAnimator.ofObject(new ArgbEvaluator(), color, next);
                ca.setDuration(Theme.DUR_SLOW);
                ca.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                    @Override
                    public void onAnimationUpdate(ValueAnimator a) {
                        color = (Integer) a.getAnimatedValue();
                        invalidate();
                    }
                });
                ca.start();
            } else {
                color = next;
            }
            state = s;
            startBreath(dur);
        }

        private void startBreath(long dur) {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(dur);
            anim.setRepeatCount(ValueAnimator.INFINITE);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator a) {
                    phase = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            anim.start();
        }

        void release() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
        }

        private static int colorOf(String s) {
            if (LISTENING.equals(s)) {
                return Theme.mix(Theme.ACCENT, Theme.TEXT, 0.18f);
            }
            if (WAKED.equals(s)) {
                return Theme.ACCENT;
            }
            if (THINKING.equals(s)) {
                return Theme.PURPLE;
            }
            if (SPEAKING.equals(s)) {
                return Theme.GREEN;
            }
            if (FOLLOWUP.equals(s)) {
                return Theme.mix(Theme.ACCENT, Theme.TEXT_DIM, 0.25f);
            }
            // sleep：冷灰蓝
            return Theme.mix(Theme.ACCENT, Theme.TEXT_FAINT, 0.68f);
        }

        private static long durationOf(String s) {
            if (LISTENING.equals(s)) {
                return 1500L;
            }
            if (WAKED.equals(s)) {
                return 2400L;
            }
            if (THINKING.equals(s)) {
                return 2000L;
            }
            if (SPEAKING.equals(s)) {
                return 1200L;
            }
            if (FOLLOWUP.equals(s)) {
                return 2200L;
            }
            return 5200L;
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
            float maxR = Math.min(w, h) / 2f;
            boolean thinking = THINKING.equals(state);
            boolean speaking = SPEAKING.equals(state);
            float ringBoost = thinking || speaking ? 0.55f : 1f;

            // 三层同心圆环：相位错开做「向外扩散的呼吸」
            for (int i = 0; i < 3; i++) {
                float p = (phase + i / 3f) % 1f;
                float r = maxR * (0.34f + 0.60f * p);
                int a = Math.round(255 * (1f - p) * (1f - p) * 0.55f * ringBoost);
                ring.setColor(Theme.alpha(color, a / 255f));
                canvas.drawCircle(cx, cy, r, ring);
            }

            // 内核柔光
            dot.setColor(Theme.alpha(color, 0.16f));
            canvas.drawCircle(cx, cy, maxR * 0.30f, dot);
            // 内核实点
            dot.setColor(color);
            canvas.drawCircle(cx, cy, maxR * 0.105f, dot);

            if (thinking) {
                // 旋转弧线
                float r = maxR * 0.60f;
                oval.set(cx - r, cy - r, cx + r, cy + r);
                arc.setColor(Theme.alpha(color, 0.85f));
                float start = phase * 360f;
                canvas.drawArc(oval, start, 78f, false, arc);
                arc.setColor(Theme.alpha(color, 0.28f));
                canvas.drawArc(oval, start + 150f, 40f, false, arc);
            }

            if (speaking) {
                // 波形律动：7 根竖条
                int n = 7;
                float gap = maxR * 0.115f;
                float barW = Math.max(Theme.dp(2f), maxR * 0.052f);
                float baseY = cy;
                for (int i = 0; i < n; i++) {
                    float t = (float) (phase * 2f * Math.PI * 2f + i * 0.85f);
                    float amp = (float) Math.abs(Math.sin(t));
                    float bh = maxR * (0.10f + 0.42f * amp);
                    float x = cx + (i - (n - 1) / 2f) * gap;
                    bar.setColor(Theme.alpha(color, 0.55f + 0.45f * amp));
                    canvas.drawRoundRect(new RectF(x - barW / 2f, baseY - bh, x + barW / 2f, baseY + bh),
                            barW, barW, bar);
                }
            }
        }
    }
}
