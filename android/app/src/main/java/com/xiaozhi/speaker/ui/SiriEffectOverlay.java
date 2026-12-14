package com.xiaozhi.speaker.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.LinearInterpolator;

import com.xiaozhi.speaker.ui.kit.Theme;

/**
 * 苹果 Siri / Apple Intelligence 风格语音动效叠加层（零触摸拦截、待机零绘制）：
 * <ul>
 *   <li>聆听 / 唤醒 / 追问 / 思考态：底部居中声纹驱动的多层彩色有机变形光球；</li>
 *   <li>说话态：全屏四周流光呼吸边框（旋转 SweepGradient 多层霓虹泛光）。</li>
 * </ul>
 */
public class SiriEffectOverlay extends View {

    private static final int MODE_NONE = 0;
    private static final int MODE_LISTEN = 1;
    private static final int MODE_SPEAK = 2;

    private static final int[] SPEAK_COLORS = {
            0xFF0A84FF, // Apple Blue
            0xFF5AC8FA, // Cyan
            0xFFBF5AF2, // Purple
            0xFFFF2D92, // Magenta
            0xFFFF9F0A, // Amber
            0xFF30D158, // Mint
            0xFF0A84FF
    };

    private static final int[] LISTEN_A_COLORS = {0xCC30D158, 0xCC0A84FF, 0xCCBF5AF2, 0xCC30D158};
    private static final int[] LISTEN_B_COLORS = {0xBBFF2D92, 0xBBFF9F0A, 0xBB5AC8FA, 0xBBFF2D92};
    private static final int[] LISTEN_C_COLORS = {0x995AC8FA, 0x99BF5AF2, 0x99FF2D92, 0x995AC8FA};

    private static final int BLOB_POINTS = 18;
    private final float[] px = new float[BLOB_POINTS];
    private final float[] py = new float[BLOB_POINTS];
    private final Path blobPath = new Path();
    private final RectF borderRect = new RectF();
    private final Matrix shaderMatrix = new Matrix();

    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private RadialGradient ambientGrad;
    private RadialGradient coreGrad;
    private SweepGradient speakGrad;
    private SweepGradient blobGradA;
    private SweepGradient blobGradB;
    private SweepGradient blobGradC;

    private int mode = MODE_NONE;
    private boolean effectsEnabled = true;
    private float targetLevel = 0.08f;
    private float level = 0.08f;
    private float phaseRad = 0f;
    private long lastTickMs = 0L;
    private ValueAnimator animator;

    public SiriEffectOverlay(Context c) {
        this(c, null);
    }

    public SiriEffectOverlay(Context c, AttributeSet attrs) {
        super(c, attrs);
        setClickable(false);
        setFocusable(false);
        setWillNotDraw(false);
        setVisibility(View.GONE);

        haloPaint.setStyle(Paint.Style.FILL);
        blobPaint.setStyle(Paint.Style.FILL);
        corePaint.setStyle(Paint.Style.FILL);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeCap(Paint.Cap.ROUND);
        borderPaint.setStrokeJoin(Paint.Join.ROUND);

        ambientGrad = new RadialGradient(
                0f, 0f, 1f,
                new int[]{0xAA5AC8FA, 0x66BF5AF2, 0x22FF2D92, 0x00000000},
                new float[]{0f, 0.42f, 0.72f, 1f},
                Shader.TileMode.CLAMP);
        coreGrad = new RadialGradient(
                0f, 0f, 1f,
                new int[]{0xEEFFFFFF, 0x88E5F3FF, 0x00FFFFFF},
                new float[]{0f, 0.45f, 1f},
                Shader.TileMode.CLAMP);
        blobGradA = new SweepGradient(0f, 0f, LISTEN_A_COLORS, null);
        blobGradB = new SweepGradient(0f, 0f, LISTEN_B_COLORS, null);
        blobGradC = new SweepGradient(0f, 0f, LISTEN_C_COLORS, null);
    }

    /** 开关动效（关闭后立即释放动画与不可见）。 */
    public void setEffectsEnabled(boolean enabled) {
        if (this.effectsEnabled == enabled) {
            return;
        }
        this.effectsEnabled = enabled;
        if (!enabled) {
            mode = MODE_NONE;
            stopAnim();
            setVisibility(View.GONE);
        }
    }

    /** 同步小智状态（StatusOrb 常量）。 */
    public void setState(String state) {
        int next = MODE_NONE;
        if (effectsEnabled && state != null) {
            if (StatusOrb.SPEAKING.equals(state)) {
                next = MODE_SPEAK;
            } else if (StatusOrb.WAKED.equals(state)
                    || StatusOrb.LISTENING.equals(state)
                    || StatusOrb.FOLLOWUP.equals(state)) {
                next = MODE_LISTEN;
            } else if (StatusOrb.THINKING.equals(state)) {
                next = MODE_LISTEN;
                targetLevel = 0.22f;
            }
        }
        if (next == mode) {
            return;
        }
        mode = next;
        if (mode == MODE_NONE) {
            stopAnim();
            setVisibility(View.GONE);
        } else {
            if (mode == MODE_LISTEN && StatusOrb.WAKED.equals(state)) {
                targetLevel = 0.35f;
            }
            setVisibility(View.VISIBLE);
            startAnim();
            invalidate();
        }
    }

    /** 传入实时麦克风电平（dBFS，建议 40~50ms 刷新一次）。 */
    public void setMicDb(float db) {
        // -62 dBFS 为环境静音基线，-14 dBFS 为满幅近场人声
        float norm = (db + 62f) / 48f;
        norm = Math.max(0.06f, Math.min(1f, norm));
        targetLevel = norm;
    }

    /** 暂停动效调度（Activity 退后台时调用）。 */
    public void pause() {
        stopAnim();
    }

    /** 恢复动效调度（仍在说话/聆听态时续播）。 */
    public void resume() {
        if (mode != MODE_NONE && effectsEnabled) {
            setVisibility(View.VISIBLE);
            startAnim();
            invalidate();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) {
            speakGrad = new SweepGradient(w * 0.5f, h * 0.5f, SPEAK_COLORS, null);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnim();
        super.onDetachedFromWindow();
    }

    private void startAnim() {
        if (animator != null) {
            return;
        }
        lastTickMs = SystemClock.uptimeMillis();
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(1000L);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setRepeatMode(ValueAnimator.RESTART);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                long now = SystemClock.uptimeMillis();
                float dt = Math.min(0.05f, Math.max(0.004f, (now - lastTickMs) / 1000f));
                lastTickMs = now;
                float speed = mode == MODE_SPEAK ? 1.8f : (2.1f + 2.2f * level);
                phaseRad += dt * speed;
                if (phaseRad > 628.3185f) {
                    phaseRad -= 628.3185f;
                }
                level += (targetLevel - level) * 0.24f;
                invalidate();
            }
        });
        animator.start();
    }

    private void stopAnim() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mode == MODE_NONE || !effectsEnabled) {
            return;
        }
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        if (mode == MODE_LISTEN) {
            drawListeningOrb(canvas, w, h);
        } else if (mode == MODE_SPEAK) {
            drawSpeakingBorder(canvas, w, h);
        }
    }

    private void drawListeningOrb(Canvas canvas, int w, int h) {
        float minDim = Math.min(w, h);
        float baseR = Math.max(Theme.dp(24f), Math.min(Theme.dp(42f), minDim * 0.082f));
        float r = baseR * (0.94f + 0.36f * level);
        float cx = w * 0.5f;
        float bottomInset = Math.max(Theme.dp(48f), Math.min(Theme.dp(74f), h * 0.13f));
        float cy = h - bottomInset - baseR * 0.55f;

        // 1) 外圈柔光光晕
        float haloR = r * (2.1f + 0.35f * level);
        shaderMatrix.reset();
        shaderMatrix.setScale(haloR, haloR);
        shaderMatrix.postTranslate(cx, cy);
        ambientGrad.setLocalMatrix(shaderMatrix);
        haloPaint.setShader(ambientGrad);
        haloPaint.setAlpha(Math.round(165 + 75 * level));
        canvas.drawCircle(cx, cy, haloR, haloPaint);

        // 2) 三层不同转速/谐波的有机变形彩色球面
        float deg = (float) Math.toDegrees(phaseRad);
        drawMorphBlob(canvas, cx, cy, r * 1.06f, 1.0f, phaseRad * 1.1f, deg * 1.3f,
                blobGradA, Math.round(190 + 50 * level), 0f, 0f);
        drawMorphBlob(canvas, cx, cy, r * 0.96f, 0.85f, -phaseRad * 1.45f + 1.2f, -deg * 1.7f,
                blobGradB, Math.round(170 + 60 * level),
                (float) Math.cos(phaseRad * 1.8f) * Theme.dp(2.5f),
                (float) Math.sin(phaseRad * 1.5f) * Theme.dp(2.0f));
        drawMorphBlob(canvas, cx, cy, r * 0.84f, 0.72f, phaseRad * 1.9f + 2.5f, deg * 2.1f,
                blobGradC, Math.round(165 + 70 * level),
                (float) Math.sin(phaseRad * 2.1f) * Theme.dp(2.0f),
                (float) Math.cos(phaseRad * 1.7f) * Theme.dp(2.0f));

        // 3) 中心晶莹高光内核
        float coreR = r * (0.58f + 0.14f * level);
        shaderMatrix.reset();
        shaderMatrix.setScale(coreR, coreR);
        shaderMatrix.postTranslate(cx, cy - r * 0.08f);
        coreGrad.setLocalMatrix(shaderMatrix);
        corePaint.setShader(coreGrad);
        corePaint.setAlpha(Math.round(175 + 65 * level));
        canvas.drawCircle(cx, cy - r * 0.08f, coreR, corePaint);
    }

    private void drawMorphBlob(
            Canvas canvas,
            float cx,
            float cy,
            float radius,
            float deformScale,
            float p,
            float rotDeg,
            SweepGradient grad,
            int alpha,
            float ox,
            float oy) {
        float amp1 = (0.07f + 0.16f * level) * deformScale;
        float amp2 = (0.05f + 0.12f * level) * deformScale;
        float amp3 = (0.03f + 0.06f * level) * deformScale;

        for (int i = 0; i < BLOB_POINTS; i++) {
            double theta = (2.0 * Math.PI * i) / BLOB_POINTS;
            double ripple = 1.0
                    + amp1 * Math.sin(3.0 * theta + p)
                    + amp2 * Math.cos(5.0 * theta - p * 1.6)
                    + amp3 * Math.sin(2.0 * theta + p * 0.7);
            float ri = (float) (radius * ripple);
            px[i] = cx + ox + (float) (Math.cos(theta) * ri);
            py[i] = cy + oy + (float) (Math.sin(theta) * ri);
        }

        blobPath.reset();
        float startX = (px[BLOB_POINTS - 1] + px[0]) * 0.5f;
        float startY = (py[BLOB_POINTS - 1] + py[0]) * 0.5f;
        blobPath.moveTo(startX, startY);
        for (int i = 0; i < BLOB_POINTS; i++) {
            int next = (i + 1) % BLOB_POINTS;
            float midX = (px[i] + px[next]) * 0.5f;
            float midY = (py[i] + py[next]) * 0.5f;
            blobPath.quadTo(px[i], py[i], midX, midY);
        }
        blobPath.close();

        shaderMatrix.reset();
        shaderMatrix.setRotate(rotDeg, 0f, 0f);
        shaderMatrix.postTranslate(cx + ox, cy + oy);
        grad.setLocalMatrix(shaderMatrix);
        blobPaint.setShader(grad);
        blobPaint.setAlpha(alpha);
        canvas.drawPath(blobPath, blobPaint);
    }

    private void drawSpeakingBorder(Canvas canvas, int w, int h) {
        if (speakGrad == null) {
            speakGrad = new SweepGradient(w * 0.5f, h * 0.5f, SPEAK_COLORS, null);
        }
        float deg = (float) (Math.toDegrees(phaseRad) * 0.85f);
        shaderMatrix.reset();
        shaderMatrix.setRotate(deg, w * 0.5f, h * 0.5f);
        speakGrad.setLocalMatrix(shaderMatrix);
        borderPaint.setShader(speakGrad);

        float pulse = 0.76f + 0.24f * (float) Math.sin(phaseRad * 2.2f);
        float corner = Theme.dp(22f);

        // 4 层渐进光晕边框（从外层漫射到核心彩色流光带）
        drawEdgeLayer(canvas, w, h, Theme.dp(26f), corner, Math.round(58 * pulse));
        drawEdgeLayer(canvas, w, h, Theme.dp(15f), corner, Math.round(115 * pulse));
        drawEdgeLayer(canvas, w, h, Theme.dp(7.5f), corner, Math.round(180 * pulse));
        drawEdgeLayer(canvas, w, h, Theme.dp(3.0f), corner, Math.round(240 * pulse));
    }

    private void drawEdgeLayer(Canvas canvas, int w, int h, float strokePx, float cornerR, int alpha) {
        float inset = strokePx * 0.42f;
        borderRect.set(inset, inset, w - inset, h - inset);
        borderPaint.setStrokeWidth(strokePx);
        borderPaint.setAlpha(alpha);
        canvas.drawRoundRect(borderRect, cornerR, cornerR, borderPaint);
    }
}
