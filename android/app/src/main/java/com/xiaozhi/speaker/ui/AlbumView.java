package com.xiaozhi.speaker.ui;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;

import com.xiaozhi.speaker.data.PhotoStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.util.Logs;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 主页壁纸背景引擎：支持 4 种模式 ——
 * <ul>
 *   <li>{@code html}：动态 HTML/WebGL 网页壁纸（默认内置梵高《星月夜》，自动按比例缩放适配屏幕）；</li>
 *   <li>{@code video}：静音循环视频壁纸（{@link TextureView} + {@link MediaPlayer}，CENTER_CROP 铺满）；</li>
 *   <li>{@code photos}：本地相册双层交叉淡入 + Ken Burns 缓慢推拉；</li>
 *   <li>{@code none}：纯色低功耗背景。</li>
 * </ul>
 *
 * <p><b>注意</b>：HTML 模式停用/退后台时只调用 {@code webView.onPause()}，绝不调用
 * {@code pauseTimers()}，以免全局冻结 {@code LxScriptEngine} 中的洛雪 JS 音源计时器。
 */
public class AlbumView extends FrameLayout {

    private static final String TAG = "XZAlbum";
    private static final long FADE_MS = 1100L;
    private static final int MIN_INTERVAL_MS = 4000;
    private static final String ASSET_STARRY_NIGHT = "file:///android_asset/backgrounds/starry_night.html";

    /**
     * 注入任意 HTML 壁纸的自动等比缩放与无滚动条脚本：
     * 已自带全屏响应式画布（如星月夜）时保持 1:1，桌面固定尺寸页面按视口比例居中缩放到适合屏幕。
     */
    private static final String AUTO_FIT_JS = "(function(){"
            + "var d=document.documentElement,b=document.body;"
            + "if(!d||!b)return;"
            + "if(!document.getElementById('__xz_bg_fit_css')){"
            + "var s=document.createElement('style');"
            + "s.id='__xz_bg_fit_css';"
            + "s.textContent='html,body{overflow:hidden!important;scrollbar-width:none!important;}"
            + "::-webkit-scrollbar{display:none!important;}';"
            + "(document.head||d).appendChild(s);"
            + "}"
            + "function fit(){"
            + "if(document.getElementById('wallpaper-canvas'))return;"
            + "var vw=window.innerWidth||d.clientWidth||1,vh=window.innerHeight||d.clientHeight||1;"
            + "b.style.transform='';b.style.transformOrigin='';"
            + "var rw=Math.max(b.scrollWidth||0,b.offsetWidth||0);"
            + "var rh=Math.max(b.scrollHeight||0,b.offsetHeight||0);"
            + "if(rw<=0||rh<=0)return;"
            + "if(Math.abs(rw-vw)>12||Math.abs(rh-vh)>12){"
            + "var sc=Math.min(vw/rw,vh/rh);"
            + "if(sc>0.05&&sc<10&&(sc<0.98||rw<vw*0.85||rh<vh*0.85)){"
            + "var tx=Math.max(0,(vw-rw*sc)*0.5),ty=Math.max(0,(vh-rh*sc)*0.5);"
            + "b.style.transformOrigin='0 0';"
            + "b.style.transform='translate('+tx+'px,'+ty+'px) scale('+sc+')';"
            + "}}}"
            + "if(!window.__xzBgFitBound){window.__xzBgFitBound=true;window.addEventListener('resize',fit);}"
            + "setTimeout(fit,120);setTimeout(fit,600);"
            + "})();";

    private final ImageView layerA;
    private final ImageView layerB;
    private final Backdrop backdrop;
    private WallpaperWebView webView;
    private TextureView videoView;
    private MediaPlayer videoPlayer;
    private Surface videoSurface;
    private SurfaceTexture videoSurfaceTexture;

    private Bitmap bmpA;
    private Bitmap bmpB;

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
    private int videoGen;
    private boolean videoPrepared;
    private int videoW;
    private int videoH;
    private boolean resumed;
    private boolean released;

    private boolean albumOn = true;
    private String mode = "html";
    private String htmlSource = "builtin://starry_night";
    private String videoSource = "";
    private String loadedHtmlUri = "";
    private String loadedVideoUri = "";

    private int intervalSec = 20;
    private boolean shuffle = true;
    private boolean kenBurnsOn = true;
    private float dim = 0.22f;
    private String folder = "";

    public AlbumView(Context c) {
        this(c, null);
    }

    public AlbumView(Context c, AttributeSet a) {
        super(c, a);
        setClipChildren(true);
        setClipToPadding(true);
        setBackgroundColor(Theme.BG);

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
        v.setVisibility(View.GONE);
        return v;
    }

    // ---- 生命周期（由 Activity 调用） ----

    /** 进入前台：读配置并激活对应背景模式。 */
    public void resume() {
        if (released) {
            return;
        }
        resumed = true;
        applyConfig();
        activateCurrentMode(true);
    }

    /** 进入后台：暂停轮播、视频与网页渲染，不冻结进程级 JS 计时器。 */
    public void pause() {
        resumed = false;
        ui.removeCallbacks(advance);
        stopKenBurns();
        if (webView != null) {
            try {
                webView.onPause();
            } catch (Throwable ignored) {
            }
        }
        if (videoPlayer != null && videoPrepared) {
            try {
                if (videoPlayer.isPlaying()) {
                    videoPlayer.pause();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 配置变化后重新应用。 */
    public void onConfigChanged() {
        setBackgroundColor(Theme.BG);
        backdrop.rebuildShaders(getWidth(), getHeight());
        if (released) {
            return;
        }
        applyConfig();
        if (resumed) {
            activateCurrentMode(true);
        } else {
            backdrop.setDim(dim);
        }
    }

    /** 是否有本地照片可用。 */
    public boolean hasPhotos() {
        return !paths.isEmpty();
    }

    /** 当前是否展示可视化壁纸（HTML / 视频 / 照片），供首页时钟切换高清对比度。 */
    public boolean hasVisualBackground() {
        if (!albumOn) {
            return false;
        }
        if ("html".equals(mode)) {
            return true;
        }
        if ("video".equals(mode)) {
            return resolveMediaUri(videoSource).length() > 0;
        }
        if ("photos".equals(mode)) {
            return !paths.isEmpty();
        }
        return false;
    }

    /** Activity 销毁时调用：释放线程、动画、WebView、MediaPlayer 与位图。 */
    public void release() {
        if (released) {
            return;
        }
        released = true;
        resumed = false;
        gen++;
        videoGen++;
        ui.removeCallbacksAndMessages(null);
        stopKenBurns();
        stopVideo();
        destroyWebView();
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

    // ---- 配置解析与模式调度 ----

    private void applyConfig() {
        Context c = getContext();
        albumOn = Prefs.getBool(c, "album.enabled", true);
        folder = Prefs.getString(c, "album.folder", "").trim();
        htmlSource = Prefs.getString(c, "album.htmlSource", "builtin://starry_night").trim();
        if (htmlSource.length() == 0) {
            htmlSource = "builtin://starry_night";
        }
        videoSource = Prefs.getString(c, "album.videoSource", "").trim();

        String rawMode = Prefs.getString(c, "album.mode", "").trim().toLowerCase();
        if (!albumOn || "none".equals(rawMode)) {
            mode = "none";
        } else if ("html".equals(rawMode) || "video".equals(rawMode) || "photos".equals(rawMode)) {
            mode = rawMode;
        } else {
            mode = folder.length() > 0 ? "photos" : "html";
        }

        intervalSec = Prefs.getInt(c, "album.intervalSec", 20);
        shuffle = Prefs.getBool(c, "album.shuffle", true);
        kenBurnsOn = Prefs.getBool(c, "album.kenBurns", true);
        dim = Prefs.getFloat(c, "album.dim", 0.22f);
        backdrop.setDim(dim);
    }

    private void activateCurrentMode(boolean resetPhotoIndex) {
        if ("html".equals(mode)) {
            pausePhotoLayers();
            stopVideo();
            showHtmlLayer();
        } else if ("video".equals(mode)) {
            pausePhotoLayers();
            hideHtmlLayer();
            showVideoLayer();
        } else if ("photos".equals(mode)) {
            hideHtmlLayer();
            stopVideo();
            layerA.setVisibility(View.VISIBLE);
            layerB.setVisibility(View.VISIBLE);
            refreshList(resetPhotoIndex);
        } else {
            pausePhotoLayers();
            hideHtmlLayer();
            stopVideo();
        }
        backdrop.invalidate();
    }

    // ---- HTML 动态网页壁纸 ----

    private void showHtmlLayer() {
        String uri = resolveHtmlUri(htmlSource);
        ensureWebView();
        webView.setVisibility(View.VISIBLE);
        try {
            webView.onResume();
        } catch (Throwable ignored) {
        }
        if (!uri.equals(loadedHtmlUri)) {
            loadedHtmlUri = uri;
            webView.loadUrl(uri);
        }
    }

    private void hideHtmlLayer() {
        if (webView == null) {
            return;
        }
        try {
            webView.onPause();
            webView.stopLoading();
            webView.loadUrl("about:blank");
        } catch (Throwable ignored) {
        }
        loadedHtmlUri = "";
        webView.setVisibility(View.GONE);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureWebView() {
        if (webView != null) {
            return;
        }
        WallpaperWebView wv = new WallpaperWebView(getContext());
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        wv.setBackgroundColor(0xFF0A1226);
        wv.setVerticalScrollBarEnabled(false);
        wv.setHorizontalScrollBarEnabled(false);
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (released || view == null || "about:blank".equals(url)) {
                    return;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                    view.evaluateJavascript(AUTO_FIT_JS, null);
                } else {
                    view.loadUrl("javascript:" + AUTO_FIT_JS);
                }
            }
        });
        int idx = Math.max(0, indexOfChild(backdrop));
        addView(wv, idx, full());
        webView = wv;
    }

    private void destroyWebView() {
        WallpaperWebView wv = webView;
        webView = null;
        loadedHtmlUri = "";
        if (wv == null) {
            return;
        }
        try {
            removeView(wv);
            wv.stopLoading();
            wv.loadUrl("about:blank");
            wv.destroy();
        } catch (Throwable ignored) {
        }
    }

    private String resolveHtmlUri(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() == 0 || "builtin://starry_night".equalsIgnoreCase(s)) {
            return ASSET_STARRY_NIGHT;
        }
        String resolved = resolveMediaUri(s);
        return resolved.length() > 0 ? resolved : ASSET_STARRY_NIGHT;
    }

    private String resolveMediaUri(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() == 0) {
            return "";
        }
        if (s.startsWith("local://")) {
            String name = s.substring("local://".length()).trim();
            if (name.length() == 0 || name.contains("/") || name.contains("\\") || name.contains("..")) {
                return "";
            }
            File f = new File(new File(getContext().getFilesDir(), "backgrounds"), name);
            return f.isFile() ? Uri.fromFile(f).toString() : "";
        }
        if (s.startsWith("/")) {
            File f = new File(s);
            return f.isFile() ? Uri.fromFile(f).toString() : "";
        }
        return s;
    }

    /** 不消费任何触摸事件的壁纸 WebView，确保点击/双击直接穿透到主界面手势层。 */
    private static final class WallpaperWebView extends WebView {
        WallpaperWebView(Context c) {
            super(c);
            setClickable(false);
            setLongClickable(false);
            setFocusable(false);
            setFocusableInTouchMode(false);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            return false;
        }

        @Override
        @SuppressLint("ClickableViewAccessibility")
        public boolean onTouchEvent(MotionEvent event) {
            return false;
        }
    }

    // ---- 视频壁纸 ----

    private void showVideoLayer() {
        String uri = resolveMediaUri(videoSource);
        if (uri.length() == 0) {
            stopVideo();
            return;
        }
        ensureVideoView();
        videoView.setVisibility(View.VISIBLE);
        if (videoSurfaceTexture == null) {
            return;
        }
        if (!uri.equals(loadedVideoUri) || videoPlayer == null) {
            startVideoPlayback(uri);
        } else if (videoPrepared && resumed) {
            try {
                if (!videoPlayer.isPlaying()) {
                    videoPlayer.start();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void ensureVideoView() {
        if (videoView != null) {
            return;
        }
        TextureView tv = new TextureView(getContext());
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                videoSurfaceTexture = surface;
                if (!released && "video".equals(mode)) {
                    String uri = resolveMediaUri(videoSource);
                    if (uri.length() > 0) {
                        startVideoPlayback(uri);
                    }
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                applyVideoCrop();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                releaseVideoPlayer();
                videoSurfaceTexture = null;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {
            }
        });
        int idx = Math.max(0, indexOfChild(backdrop));
        addView(tv, idx, full());
        videoView = tv;
    }

    private void startVideoPlayback(String uri) {
        if (videoSurfaceTexture == null || uri.length() == 0) {
            return;
        }
        releaseVideoPlayer();
        loadedVideoUri = uri;
        final int g = ++videoGen;
        videoPrepared = false;
        videoW = 0;
        videoH = 0;

        MediaPlayer mp = new MediaPlayer();
        try {
            Surface s = new Surface(videoSurfaceTexture);
            videoSurface = s;
            mp.setSurface(s);
            mp.setVolume(0f, 0f);
            mp.setLooping(true);
            mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(MediaPlayer player, int width, int height) {
                    if (g != videoGen) {
                        return;
                    }
                    videoW = width;
                    videoH = height;
                    applyVideoCrop();
                }
            });
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer player) {
                    if (g != videoGen) {
                        return;
                    }
                    videoPrepared = true;
                    videoW = player.getVideoWidth();
                    videoH = player.getVideoHeight();
                    applyVideoCrop();
                    if (resumed) {
                        try {
                            player.start();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer player, int what, int extra) {
                    Logs.w(TAG, "video wallpaper error what=" + what + " extra=" + extra);
                    releaseVideoPlayer();
                    return true;
                }
            });
            mp.setDataSource(getContext(), Uri.parse(uri));
            videoPlayer = mp;
            mp.prepareAsync();
        } catch (Throwable t) {
            Logs.w(TAG, "open video wallpaper failed", t);
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
            releaseVideoPlayer();
        }
    }

    private void applyVideoCrop() {
        TextureView tv = videoView;
        if (tv == null || videoW <= 0 || videoH <= 0) {
            return;
        }
        int viewW = tv.getWidth();
        int viewH = tv.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            return;
        }
        float vidRatio = (float) videoW / (float) videoH;
        float viewRatio = (float) viewW / (float) viewH;
        float sx = 1f;
        float sy = 1f;
        if (vidRatio > viewRatio) {
            sx = vidRatio / viewRatio;
        } else if (viewRatio > vidRatio) {
            sy = viewRatio / vidRatio;
        }
        Matrix m = new Matrix();
        m.setScale(sx, sy, viewW * 0.5f, viewH * 0.5f);
        tv.setTransform(m);
    }

    private void stopVideo() {
        loadedVideoUri = "";
        videoGen++;
        releaseVideoPlayer();
        if (videoView != null) {
            videoView.setVisibility(View.GONE);
        }
    }

    private void releaseVideoPlayer() {
        videoPrepared = false;
        MediaPlayer mp = videoPlayer;
        videoPlayer = null;
        if (mp != null) {
            try {
                if (mp.isPlaying()) {
                    mp.stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                mp.reset();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
        Surface s = videoSurface;
        videoSurface = null;
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---- 本地相册轮播 ----

    private void pausePhotoLayers() {
        gen++;
        ui.removeCallbacks(advance);
        stopKenBurns();
        layerA.animate().cancel();
        layerB.animate().cancel();
        layerA.setAlpha(0f);
        layerB.setAlpha(0f);
        layerA.setVisibility(View.GONE);
        layerB.setVisibility(View.GONE);
        front = null;
        paths.clear();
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

    private void refreshList(final boolean resetIndex) {
        ensureWorker();
        final int g = ++gen;
        final String f = folder;
        final boolean allowed = albumOn && "photos".equals(mode);
        final Handler w = worker;
        if (w == null) {
            backdrop.invalidate();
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
        if (!albumOn || !"photos".equals(mode) || paths.isEmpty()) {
            backdrop.invalidate();
            return;
        }
        if (paths.size() == 1) {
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
                final Bitmap bmp;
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

    private void show(ImageView target, Bitmap bmp, int idx) {
        if (target == layerA) {
            recycle(bmpA, bmp);
            bmpA = bmp;
        } else {
            recycle(bmpB, bmp);
            bmpB = bmp;
        }
        // 保持相册层在暗化遮罩（backdrop）之下
        removeView(target);
        int bgIdx = Math.max(0, indexOfChild(backdrop));
        addView(target, bgIdx);
        target.setVisibility(View.VISIBLE);
        backdrop.invalidate();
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

    private void recycleForce(Bitmap b) {
        if (b == null || b.isRecycled()) {
            return;
        }
        try {
            b.recycle();
        } catch (Throwable ignored) {
        }
    }

    private void recycle(Bitmap old, Bitmap keep) {
        if (old == null || old == keep || old == bmpA || old == bmpB || old.isRecycled()) {
            return;
        }
        try {
            old.recycle();
        } catch (Throwable ignored) {
        }
    }

    private void fadeLayers() {
        stopKenBurns();
        layerA.animate().alpha(0f).setDuration(800).start();
        layerB.animate().alpha(0f).setDuration(800).start();
        backdrop.invalidate();
    }

    // ---- 暗化遮罩 + 上下渐隐 ----

    private final class Backdrop extends View {

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Shader top;
        private Shader bottom;
        private float dim = 0.22f;

        Backdrop(Context c) {
            super(c);
        }

        void setDim(float d) {
            this.dim = Math.max(0f, Math.min(0.9f, d));
            invalidate();
        }

        void rebuildShaders(int w, int h) {
            if (w <= 0 || h <= 0) {
                return;
            }
            float t = h * 0.28f;
            float b = h * 0.74f;
            int scrimColor = 0xFF000000;
            top = new LinearGradient(0, 0, 0, t,
                    Theme.alpha(scrimColor, 0.56f), Theme.alpha(scrimColor, 0f), Shader.TileMode.CLAMP);
            bottom = new LinearGradient(0, b, 0, h,
                    Theme.alpha(scrimColor, 0f), Theme.alpha(scrimColor, 0.72f), Shader.TileMode.CLAMP);
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            rebuildShaders(w, h);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!hasVisualBackground()) {
                return;
            }
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            p.setStyle(Paint.Style.FILL);
            p.setAlpha(255);
            p.setShader(null);
            p.setColor(Theme.alpha(0xFF000000, dim));
            canvas.drawRect(0, 0, w, h, p);
            if (top != null) {
                p.setShader(top);
                canvas.drawRect(0, 0, w, h * 0.28f + 1f, p);
                p.setShader(bottom);
                canvas.drawRect(0, h * 0.74f, w, h, p);
                p.setShader(null);
            }
        }
    }
}
