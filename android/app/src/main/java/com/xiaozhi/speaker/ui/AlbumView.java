package com.xiaozhi.speaker.ui;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

import com.xiaozhi.speaker.data.PhotoStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.Theme;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 主页背景：相册轮播（双层 Bitmap 交叉淡入 + Ken Burns 缓慢推拉）。
 *
 * <p>无相册 / 文件夹为空 / 加载失败时整体退化为「深色竖向渐变 + 径向呼吸光晕」，
 * 保证门面永远是完整的画面而不是黑屏。解码一律在后台线程，结果 post 回主线程。
 */
public class AlbumView extends FrameLayout {

    private static final long FADE_MS = 1100L;
    private static final int MIN_INTERVAL_MS = 4000;

    private final ImageView layerA;
    private final ImageView layerB;
    private final Glow glow;
    private final Backdrop backdrop;
    private android.graphics.Bitmap bmpA;
    private android.graphics.Bitmap bmpB;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable advance = new Runnable() {
        @Override
        public void run() {
            advanceNow();
        }
    };

    private HandlerThread workerThread;
    private Handler worker;

    private final List<String> paths = new ArrayList<String>();
    private ImageView front;
    private ObjectAnimator kenBurns;
    private int index = -1;
    private int gen;
    private boolean resumed;
    private boolean released;

    private int intervalSec = 20;
    private boolean shuffle = true;
    private boolean kenBurnsOn = true;
    private boolean albumOn = true;
    private float dim = 0.35f;
    private String folder = "";

    public AlbumView(Context c) {
        this(c, null);
    }

    public AlbumView(Context c, AttributeSet a) {
        super(c, a);
        setClipChildren(true);
        setClipToPadding(true);
        setBackgroundColor(Theme.BG);

        glow = new Glow(c);
        addView(glow, full());

        layerA = imageLayer(c);
        layerB = imageLayer(c);
        addView(layerA, full());
        addView(layerB, full());

        backdrop = new Backdrop(c);
        addView(backdrop, full());
    }

    private static ViewGroup.LayoutParams full() {
        return new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private static ImageView imageLayer(Context c) {
        ImageView v = new ImageView(c);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        v.setAlpha(0f);
        return v;
    }

    // ---- 生命周期（由 Activity 调用） ----

    /** 进入前台：读配置并开始轮播。 */
    public void resume() {
        if (released) {
            return;
        }
        resumed = true;
        applyConfig();
        refreshList(true);
    }

    /** 进入后台：暂停轮播，保留当前画面。 */
    public void pause() {
        resumed = false;
        ui.removeCallbacks(advance);
        stopKenBurns();
    }

    /** 配置变化后重新应用（相册开关/文件夹/间隔/随机/Ken Burns/暗化）。 */
    public void onConfigChanged() {
        if (released) {
            return;
        }
        applyConfig();
        if (resumed) {
            refreshList(true);
        } else {
            backdrop.setDim(dim);
        }
    }

    /** 是否已经有可用照片（供 Activity 判断空态）。 */
    public boolean hasPhotos() {
        return !paths.isEmpty();
    }

    /** Activity 销毁时调用：停线程、取消动画、回收位图。 */
    public void release() {
        if (released) {
            return;
        }
        released = true;
        resumed = false;
        gen++;
        ui.removeCallbacksAndMessages(null);
        stopKenBurns();
        glow.stop();
        HandlerThread wt = workerThread;
        workerThread = null;
        worker = null;
        if (wt != null) {
            try {
                wt.quit();
            } catch (Throwable ignored) {
            }
        }
        layerA.setImageDrawable(null);
        layerB.setImageDrawable(null);
        front = null;
        recycleForce(bmpA);
        recycleForce(bmpB);
        bmpA = null;
        bmpB = null;
        PhotoStore.clearCache();
        paths.clear();
    }

    // ---- 配置 ----

    private void applyConfig() {
        Context c = getContext();
        albumOn = Prefs.getBool(c, "album.enabled", true);
        folder = Prefs.getString(c, "album.folder", "");
        intervalSec = Prefs.getInt(c, "album.intervalSec", 20);
        shuffle = Prefs.getBool(c, "album.shuffle", true);
        kenBurnsOn = Prefs.getBool(c, "album.kenBurns", true);
        dim = Prefs.getFloat(c, "album.dim", 0.35f);
        backdrop.setDim(dim);
    }

    private long intervalMs() {
        return Math.max(MIN_INTERVAL_MS, intervalSec * 1000L);
    }

    private void ensureWorker() {
        if (worker != null) {
            return;
        }
        workerThread = new HandlerThread("album-decode");
        workerThread.setPriority(Thread.MIN_PRIORITY);
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    // ---- 列表 ----

    private void refreshList(final boolean resetIndex) {
        ensureWorker();
        final int g = ++gen;
        final String f = folder;
        final boolean allowed = albumOn;
        final Handler w = worker;
        if (w == null) {
            showGlow(true);
            return;
        }
        w.post(new Runnable() {
            @Override
            public void run() {
                List<String> found;
                try {
                    found = allowed ? PhotoStore.list(getContext(), f) : new ArrayList<String>();
                } catch (Throwable t) {
                    found = new ArrayList<String>();
                }
                final List<String> snapshot = new ArrayList<String>(found);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (g == gen) {
                            onList(snapshot, resetIndex);
                        }
                    }
                });
            }
        });
    }

    private void onList(List<String> list, boolean resetIndex) {
        if (released) {
            return;
        }
        paths.clear();
        paths.addAll(list);
        if (shuffle) {
            Collections.shuffle(paths);
        }
        if (resetIndex) {
            index = -1;
        }
        ui.removeCallbacks(advance);
        if (paths.isEmpty()) {
            // 文件夹为空 / 相册关闭：淡出旧图，露出兜底光晕
            showGlow(true);
            fadeLayers();
            front = null;
            return;
        }
        advanceNow();
    }

    private void advanceNow() {
        if (released || !resumed) {
            return;
        }
        ui.removeCallbacks(advance);
        if (!albumOn || paths.isEmpty()) {
            showGlow(true);
            return;
        }
        if (paths.size() == 1) {
            // 只有一张：不重复淡入，只重新推拉一次
            if (front != null) {
                startKenBurns(front, index);
            } else {
                index = 0;
                loadInto(nextLayer(), paths.get(0), 0);
            }
            ui.postDelayed(advance, intervalMs());
            return;
        }
        index = (index + 1) % paths.size();
        loadInto(nextLayer(), paths.get(index), index);
        ui.postDelayed(advance, intervalMs());
    }

    private ImageView nextLayer() {
        return front == layerA ? layerB : layerA;
    }

    private void loadInto(final ImageView target, final String path, final int idx) {
        ensureWorker();
        final Handler w = worker;
        final int g = gen;
        if (w == null) {
            return;
        }
        final DisplayMetrics dm = getResources().getDisplayMetrics();
        final int maxW = Math.max(1, dm.widthPixels);
        final int maxH = Math.max(1, dm.heightPixels);
        w.post(new Runnable() {
            @Override
            public void run() {
                final android.graphics.Bitmap bmp;
                try {
                    bmp = PhotoStore.load(path, maxW, maxH);
                } catch (Throwable t) {
                    return;
                }
                if (bmp == null) {
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (g != gen || released) {
                            return;
                        }
                        show(target, bmp, idx);
                    }
                });
            }
        });
    }

    private void show(ImageView target, android.graphics.Bitmap bmp, int idx) {
        if (target == layerA) {
            recycle(bmpA, bmp);
            bmpA = bmp;
        } else {
            recycle(bmpB, bmp);
            bmpB = bmp;
        }
        // 让入场层压住另一层，但始终在暗化遮罩之下
        removeView(target);
        addView(target, Math.max(0, getChildCount() - 1));
        if (glow.getVisibility() == VISIBLE) {
            fadeGlowOut();
        }
        target.animate().cancel();
        target.setImageBitmap(bmp);
        target.setAlpha(0f);
        stopKenBurns();
        resetTransform(target);
        target.animate().alpha(1f).setDuration(FADE_MS)
                .setInterpolator(new AccelerateDecelerateInterpolator()).start();
        front = target;
        startKenBurns(target, idx);
    }

    private void resetTransform(View v) {
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.setTranslationX(0f);
        v.setTranslationY(0f);
    }

    /** Ken Burns：8~30s 内 1.0→1.08 的缩放 + 轻微平移，方向按索引交替。 */
    private void startKenBurns(ImageView v, int idx) {
        stopKenBurns();
        if (!kenBurnsOn || v == null || v.getDrawable() == null) {
            return;
        }
        long dur = Math.min(30000L, Math.max(8000L, intervalSec * 1000L + 3000L));
        float dirX = (idx % 2 == 0) ? -1f : 1f;
        float dirY = (idx % 3 == 0) ? 1f : -1f;
        float dx = Theme.dp(12f) * dirX;
        float dy = Theme.dp(7f) * dirY;
        PropertyValuesHolder px = PropertyValuesHolder.ofFloat("scaleX", 1f, 1.08f);
        PropertyValuesHolder py = PropertyValuesHolder.ofFloat("scaleY", 1f, 1.08f);
        PropertyValuesHolder tx = PropertyValuesHolder.ofFloat("translationX", 0f, dx);
        PropertyValuesHolder ty = PropertyValuesHolder.ofFloat("translationY", 0f, dy);
        ObjectAnimator oa = ObjectAnimator.ofPropertyValuesHolder(v, px, py, tx, ty);
        oa.setDuration(dur);
        oa.setInterpolator(new AccelerateDecelerateInterpolator());
        oa.start();
        kenBurns = oa;
    }

    private void stopKenBurns() {
        if (kenBurns != null) {
            kenBurns.cancel();
            kenBurns = null;
        }
    }

    private void recycleForce(android.graphics.Bitmap b) {
        if (b == null || b.isRecycled()) {
            return;
        }
        try {
            b.recycle();
        } catch (Throwable ignored) {
        }
    }

    /** 回收被替换下来的位图（仍被另一层或新图引用时跳过）。 */
    private void recycle(android.graphics.Bitmap old, android.graphics.Bitmap keep) {
        if (old == null || old == keep || old == bmpA || old == bmpB || old.isRecycled()) {
            return;
        }
        try {
            old.recycle();
        } catch (Throwable ignored) {
        }
    }

    /** 相册被清空/关闭时，把两层图淡出，露出兜底光晕。 */
    private void fadeLayers() {
        stopKenBurns();
        layerA.animate().alpha(0f).setDuration(800).start();
        layerB.animate().alpha(0f).setDuration(800).start();
    }

    private void showGlow(boolean visible) {
        if (visible) {
            glow.setVisibility(VISIBLE);
            glow.animate().alpha(1f).setDuration(600).start();
        }
    }

    private void fadeGlowOut() {
        glow.animate().alpha(0f).setDuration(900).withEndAction(new Runnable() {
            @Override
            public void run() {
                glow.setVisibility(GONE);
            }
        }).start();
    }

    // ---- 兜底背景：深色渐变 + 呼吸光晕 ----

    private final class Glow extends View {

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final ValueAnimator pulseAnim;
        private Shader base;
        private Shader halo;
        private Shader halo2;
        private float pulse = 0.5f;

        Glow(Context c) {
            super(c);
            pulseAnim = ValueAnimator.ofFloat(0f, 1f);
            pulseAnim.setDuration(6400);
            pulseAnim.setRepeatCount(ValueAnimator.INFINITE);
            pulseAnim.setRepeatMode(ValueAnimator.REVERSE);
            pulseAnim.setInterpolator(new AccelerateDecelerateInterpolator());
            pulseAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator a) {
                    pulse = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            pulseAnim.start();
        }

        void stop() {
            pulseAnim.cancel();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w <= 0 || h <= 0) {
                return;
            }
            base = new LinearGradient(0, 0, 0, h,
                    Theme.mix(Theme.BG_ELEV, Theme.BG, 0.15f), Theme.BG, Shader.TileMode.CLAMP);
            float r = Math.min(w, h) * 0.95f;
            halo = new RadialGradient(w * 0.68f, h * 0.42f, r,
                    Theme.alpha(Theme.ACCENT, 0.26f), Theme.alpha(Theme.ACCENT, 0f),
                    Shader.TileMode.CLAMP);
            halo2 = new RadialGradient(w * 0.18f, h * 0.86f, r * 0.85f,
                    Theme.alpha(Theme.PURPLE, 0.13f), Theme.alpha(Theme.PURPLE, 0f),
                    Shader.TileMode.CLAMP);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            p.setStyle(Paint.Style.FILL);
            p.setAlpha(255);
            if (base == null) {
                p.setShader(null);
                p.setColor(Theme.BG);
                canvas.drawRect(0, 0, w, h, p);
                return;
            }
            p.setShader(base);
            canvas.drawRect(0, 0, w, h, p);
            p.setShader(halo);
            p.setAlpha(Math.round(255 * (0.42f + 0.58f * pulse)));
            canvas.drawRect(0, 0, w, h, p);
            p.setShader(halo2);
            p.setAlpha(Math.round(255 * (0.30f + 0.55f * (1f - pulse))));
            canvas.drawRect(0, 0, w, h, p);
            p.setShader(null);
            p.setAlpha(255);
        }
    }

    // ---- 暗化遮罩 + 上下渐隐（保证白色文字在任意照片上可读） ----

    private final class Backdrop extends View {

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Shader top;
        private Shader bottom;
        private float dim = 0.35f;

        Backdrop(Context c) {
            super(c);
        }

        void setDim(float d) {
            this.dim = Math.max(0f, Math.min(0.9f, d));
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w <= 0 || h <= 0) {
                return;
            }
            float t = h * 0.30f;
            float b = h * 0.74f;
            top = new LinearGradient(0, 0, 0, t,
                    Theme.alpha(Theme.BG, 0.62f), Theme.alpha(Theme.BG, 0f), Shader.TileMode.CLAMP);
            bottom = new LinearGradient(0, b, 0, h,
                    Theme.alpha(Theme.BG, 0f), Theme.alpha(Theme.BG, 0.80f), Shader.TileMode.CLAMP);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            p.setStyle(Paint.Style.FILL);
            p.setAlpha(255);
            p.setShader(null);
            p.setColor(Theme.alpha(Theme.BG, dim));
            canvas.drawRect(0, 0, w, h, p);
            if (top != null) {
                p.setShader(top);
                canvas.drawRect(0, 0, w, h * 0.30f + 1f, p);
                p.setShader(bottom);
                canvas.drawRect(0, h * 0.74f, w, h, p);
                p.setShader(null);
            }
        }
    }
}
