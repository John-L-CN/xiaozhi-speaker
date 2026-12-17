package com.xiaozhi.speaker.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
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
import android.view.animation.DecelerateInterpolator;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;

import com.xiaozhi.speaker.data.PhotoStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.util.Logs;
import com.xiaozhi.speaker.util.PerfDiag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 主页统一壁纸背景引擎：支持 HTML 网页、视频、本地/SD 卡相册混合轮播与纯色背景；
 * 支持裁剪铺满（{@code cover}）、模糊填充（{@code fit_blur}，主体居中+放大模糊衬底）与完整居中（{@code contain}）；
 * 支持多种切换特效与画面自身动态特效。
 *
 * <p><b>注意</b>：HTML 停用/退后台时只调用 {@code webView.onPause()}，绝不调用
 * {@code pauseTimers()}，以免全局冻结 {@code LxScriptEngine} 中的洛雪 JS 音源计时器。
 */
public class AlbumView extends FrameLayout {

    private static final String TAG = "XZAlbum";
    private static final long TRANS_FADE_MS = 1000L;
    private static final long TRANS_SLIDE_MS = 750L;
    private static final long TRANS_PUSH_MS = 650L;
    private static final int MIN_INTERVAL_MS = 4000;
    private static final int MAX_HTML_CONTENT_BYTES = 8 * 1024 * 1024;
    /** setDataSource 卡在 binder 里的判定上限；超时即放弃本次视频并兜底回退。 */
    private static final long VIDEO_OPEN_TIMEOUT_MS = 8000L;
    private static final String[] TRANS_CHOICES = {"fade", "slide", "zoom_fade", "push"};
    private static final String[] MOTION_CHOICES = {"ken_burns", "zoom_in", "zoom_out", "float"};

    private final PhotoSlide slideA;
    private final PhotoSlide slideB;
    private final FrameLayout videoLayer;
    private final ImageView videoBlurBg;
    private final TextureView videoView;
    private final Backdrop backdrop;
    private WallpaperWebView webView;

    private volatile MediaPlayer videoPlayer;
    private volatile Surface videoSurface;
    private SurfaceTexture videoSurfaceTexture;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable advance = new Runnable() {
        @Override
        public void run() {
            advanceNow();
        }
    };

    private HandlerThread workerThread;
    private Handler worker;

    /** 视频 setDataSource/prepare 专用线程：卡死时只烧掉这一条，绝不阻塞主线程与解码线程。 */
    private HandlerThread videoThread;
    private Handler videoHandler;

    private final List<PhotoStore.MediaItem> playlist = new ArrayList<PhotoStore.MediaItem>();
    private PhotoSlide frontSlide;
    private ObjectAnimator motionAnim;
    private int index = -1;
    private int currentKind = 0;
    private int gen;
    private volatile int videoGen;
    private volatile boolean videoPrepared;
    private int videoW;
    private int videoH;
    private volatile boolean resumed;
    private volatile boolean released;

    private boolean albumOn = true;
    private String rawMode = "video";
    private String folder = "";
    private String htmlSource = "builtin://starry_night";
    private String videoSource = PhotoStore.BUILTIN_DEFAULT_VIDEO;
    private String scaleMode = "cover";
    private String transition = "fade";
    private String motion = "ken_burns";
    private int intervalSec = 20;
    private boolean shuffle = true;
    private float dim = 0.22f;

    private final BackgroundSourceGate sourceGate = new BackgroundSourceGate();
    private String activeVideoUri = "";
    private boolean activeVideoLoop = true;
    private String loadedHtmlKey = "";

    public AlbumView(Context c) {
        this(c, null);
    }

    public AlbumView(Context c, AttributeSet a) {
        super(c, a);
        setClipChildren(true);
        setClipToPadding(true);
        setBackgroundColor(Theme.BG);

        slideA = new PhotoSlide(c);
        slideB = new PhotoSlide(c);
        addView(slideA, full());
        addView(slideB, full());

        videoLayer = new FrameLayout(c);
        videoLayer.setVisibility(View.GONE);
        videoLayer.setAlpha(0f);
        videoBlurBg = new ImageView(c);
        videoBlurBg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        videoBlurBg.setScaleX(1.12f);
        videoBlurBg.setScaleY(1.12f);
        videoBlurBg.setVisibility(View.GONE);
        videoLayer.addView(videoBlurBg, full());

        videoView = new TextureView(c);
        videoView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                videoSurfaceTexture = surface;
                if (!released && currentKind == PhotoStore.KIND_VIDEO && activeVideoUri.length() > 0) {
                    startVideoPlayback(activeVideoUri, activeVideoLoop);
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                applyVideoTransform();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                releaseVideoPlayer();
                videoSurfaceTexture = null;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {
                // 诊断：逐帧记录间隔（无分配、无 IO），/api/diag 可读
                PerfDiag.videoFrame();
            }
        });
        videoLayer.addView(videoView, full());
        addView(videoLayer, full());

        backdrop = new Backdrop(c);
        addView(backdrop, full());
    }

    private static ViewGroup.LayoutParams full() {
        return new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    // ---- 生命周期（由 Activity 调用） ----

    public void resume() {
        if (released) {
            return;
        }
        resumed = true;
        boolean sourceChanged = applyConfig();
        if (sourceChanged || (playlist.isEmpty() && !"none".equals(rawMode) && albumOn)) {
            loadPlaylistAsync(true);
        } else {
            applyVisualOptionsInPlace();
            if (currentKind == 0 && !playlist.isEmpty()) {
                // 首次进入时若权限弹窗把 Activity 暂停，异步清单会在 paused 状态到达，
                // advanceNow() 因 !resumed 直接返回；权限授予回来 resume() 时清单已非空、
                // 来源也标记为已加载，必须在这里补一次展示，否则背景会一直空着。
                advanceNow();
                return;
            }
            if (currentKind == PhotoStore.KIND_HTML && webView != null) {
                try {
                    webView.onResume();
                } catch (Throwable ignored) {
                }
            } else if (currentKind == PhotoStore.KIND_VIDEO && videoPlayer != null && videoPrepared) {
                final MediaPlayer mp = videoPlayer;
                postVideoPlayerOp(new Runnable() {
                    @Override
                    public void run() {
                        if (mp != videoPlayer || released || !resumed) {
                            return;
                        }
                        try {
                            if (!mp.isPlaying()) {
                                mp.start();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } else if (currentKind == PhotoStore.KIND_IMAGE && frontSlide != null) {
                startMotion(frontSlide.fg, index);
                if (playlist.size() > 1) {
                    ui.removeCallbacks(advance);
                    ui.postDelayed(advance, intervalMs());
                }
            }
        }
    }

    /** 退后台：暂停轮播、视频与网页渲染，不冻结进程级 JS 计时器。 */
    public void pause() {
        resumed = false;
        ui.removeCallbacks(advance);
        stopMotion();
        if (webView != null) {
            try {
                webView.onPause();
            } catch (Throwable ignored) {
            }
        }
        final MediaPlayer mp = videoPlayer;
        if (mp != null && videoPrepared) {
            postVideoPlayerOp(new Runnable() {
                @Override
                public void run() {
                    if (mp != videoPlayer) {
                        return;
                    }
                    try {
                        if (mp.isPlaying()) {
                            mp.pause();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    }

    public void onConfigChanged() {
        setBackgroundColor(Theme.BG);
        backdrop.rebuildShaders(getWidth(), getHeight());
        if (released) {
            return;
        }
        boolean sourceChanged = applyConfig();
        if (resumed) {
            if (sourceChanged) {
                loadPlaylistAsync(true);
            } else {
                applyVisualOptionsInPlace();
            }
        } else {
            backdrop.setDim(dim);
        }
    }

    public boolean hasPhotos() {
        return !playlist.isEmpty();
    }

    public boolean hasVisualBackground() {
        if (!albumOn || "none".equals(rawMode)) {
            return false;
        }
        if ("html".equals(rawMode)) {
            return true;
        }
        if ("video".equals(rawMode)) {
            return videoSource.length() > 0 || !playlist.isEmpty();
        }
        return !playlist.isEmpty() || folder.length() > 0;
    }

    public void release() {
        if (released) {
            return;
        }
        released = true;
        resumed = false;
        gen++;
        videoGen++;
        ui.removeCallbacksAndMessages(null);
        stopMotion();
        stopVideoLayer(true);
        destroyWebView();
        slideA.clear();
        slideB.clear();
        frontSlide = null;
        HandlerThread wt = workerThread;
        workerThread = null;
        worker = null;
        if (wt != null) {
            try {
                wt.quit();
            } catch (Throwable ignored) {
            }
        }
        HandlerThread vt = videoThread;
        videoThread = null;
        videoHandler = null;
        if (vt != null) {
            try {
                // stopVideoLayer 刚把 release 排到该线程，quitSafely 会先跑完已到期任务再退出。
                vt.quitSafely();
            } catch (Throwable ignored) {
            }
        }
        PhotoStore.clearCache();
        playlist.clear();
    }

    // ---- 配置解析与统一播放清单 ----

    private boolean applyConfig() {
        Context c = getContext();
        albumOn = Prefs.getBool(c, "album.enabled", true);
        folder = Prefs.getString(c, "album.folder", "").trim();
        htmlSource = Prefs.getString(c, "album.htmlSource", PhotoStore.BUILTIN_STARRY_NIGHT).trim();
        if (htmlSource.length() == 0) {
            htmlSource = PhotoStore.BUILTIN_STARRY_NIGHT;
        }
        videoSource = Prefs.getString(c, "album.videoSource", PhotoStore.BUILTIN_DEFAULT_VIDEO).trim();

        String m = Prefs.getString(c, "album.mode", "").trim().toLowerCase();
        if (!albumOn || "none".equals(m)) {
            rawMode = "none";
        } else if ("html".equals(m) || "video".equals(m) || "photos".equals(m) || "auto".equals(m)) {
            rawMode = m;
        } else {
            rawMode = folder.length() > 0 ? "photos" : "video";
        }
        if ("video".equals(rawMode) && videoSource.length() == 0) {
            videoSource = PhotoStore.BUILTIN_DEFAULT_VIDEO;
        }

        String sm = Prefs.getString(c, "album.scaleMode", "cover").trim().toLowerCase();
        if (!"fit_blur".equals(sm) && !"contain".equals(sm)) {
            sm = "cover";
        }
        scaleMode = sm;

        String tr = Prefs.getString(c, "album.transition", "fade").trim().toLowerCase();
        if (!"slide".equals(tr) && !"zoom_fade".equals(tr) && !"push".equals(tr)
                && !"random".equals(tr) && !"none".equals(tr)) {
            tr = "fade";
        }
        transition = tr;

        String mo = Prefs.getString(c, "album.motion", "").trim().toLowerCase();
        if (mo.length() == 0) {
            mo = Prefs.getBool(c, "album.kenBurns", true) ? "ken_burns" : "none";
        } else if (!"ken_burns".equals(mo) && !"zoom_in".equals(mo) && !"zoom_out".equals(mo)
                && !"float".equals(mo) && !"random".equals(mo) && !"none".equals(mo)) {
            mo = "ken_burns";
        }
        motion = mo;

        intervalSec = Prefs.getInt(c, "album.intervalSec", 20);
        boolean nextShuffle = Prefs.getBool(c, "album.shuffle", true);
        dim = Prefs.getFloat(c, "album.dim", 0.22f);
        backdrop.setDim(dim);

        String sig = albumOn + "|" + rawMode + "|" + folder + "|" + htmlSource + "|" + videoSource + "|" + nextShuffle;
        shuffle = nextShuffle;
        return sourceGate.update(sig);
    }

    private void applyVisualOptionsInPlace() {
        slideA.applyScaleMode(scaleMode);
        slideB.applyScaleMode(scaleMode);
        videoBlurBg.setVisibility("fit_blur".equals(scaleMode) && videoBlurBg.getDrawable() != null
                ? View.VISIBLE : View.GONE);
        applyVideoTransform();
        if (currentKind == PhotoStore.KIND_HTML && webView != null && webView.getVisibility() == View.VISIBLE) {
            injectAutoFitJs(webView, scaleMode);
        }
        if (currentKind == PhotoStore.KIND_IMAGE && frontSlide != null && resumed) {
            startMotion(frontSlide.fg, Math.max(0, index));
        }
        backdrop.invalidate();
    }

    private void loadPlaylistAsync(final boolean resetIndex) {
        sourceGate.markLoaded();
        if (!albumOn || "none".equals(rawMode)) {
            gen++;
            playlist.clear();
            stopAllLayers();
            backdrop.invalidate();
            return;
        }
        ensureWorker();
        final int g = ++gen;
        final String modeSnap = rawMode;
        final String folderSnap = folder;
        final String htmlSnap = htmlSource;
        final String videoSnap = videoSource;
        final Handler w = worker;
        if (w == null) {
            return;
        }
        w.post(new Runnable() {
            @Override
            public void run() {
                List<PhotoStore.MediaItem> found = resolveSourceMedia(
                        getContext(), modeSnap, folderSnap, htmlSnap, videoSnap);
                final List<PhotoStore.MediaItem> snapshot = new ArrayList<PhotoStore.MediaItem>(found);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (g == gen && !released) {
                            onPlaylistReady(snapshot, resetIndex);
                        }
                    }
                });
            }
        });
    }

    private static List<PhotoStore.MediaItem> resolveSourceMedia(
            Context c, String mode, String folderPath, String htmlSrc, String videoSrc) {
        if ("html".equals(mode)) {
            List<PhotoStore.MediaItem> items = PhotoStore.listMedia(c, htmlSrc);
            if (!items.isEmpty()) {
                return items;
            }
            if (htmlSrc.startsWith("http://") || htmlSrc.startsWith("https://")) {
                List<PhotoStore.MediaItem> one = new ArrayList<PhotoStore.MediaItem>();
                one.add(new PhotoStore.MediaItem(htmlSrc, htmlSrc, PhotoStore.KIND_HTML));
                return one;
            }
            return PhotoStore.listMedia(c, PhotoStore.BUILTIN_STARRY_NIGHT);
        }
        if ("video".equals(mode)) {
            List<PhotoStore.MediaItem> items = PhotoStore.listMedia(c, videoSrc);
            if (!items.isEmpty()) {
                return items;
            }
            if (videoSrc.startsWith("http://") || videoSrc.startsWith("https://")) {
                List<PhotoStore.MediaItem> one = new ArrayList<PhotoStore.MediaItem>();
                one.add(new PhotoStore.MediaItem(videoSrc, videoSrc, PhotoStore.KIND_VIDEO));
                return one;
            }
            return items;
        }
        return PhotoStore.listMedia(c, folderPath);
    }

    private void onPlaylistReady(List<PhotoStore.MediaItem> items, boolean resetIndex) {
        playlist.clear();
        playlist.addAll(items);
        if (shuffle && playlist.size() > 1) {
            Collections.shuffle(playlist);
        }
        if (resetIndex) {
            index = -1;
        }
        ui.removeCallbacks(advance);
        if (playlist.isEmpty()) {
            Logs.w(TAG, "background media list is empty: enabled=" + albumOn + " mode=" + rawMode
                    + " folder=" + folder + " html=" + htmlSource + " video=" + videoSource);
            stopAllLayers();
            backdrop.invalidate();
            return;
        }
        advanceNow();
    }

    private void advanceNow() {
        if (released || !resumed) {
            return;
        }
        ui.removeCallbacks(advance);
        if (!albumOn || "none".equals(rawMode) || playlist.isEmpty()) {
            stopAllLayers();
            backdrop.invalidate();
            return;
        }
        if (playlist.size() == 1) {
            index = 0;
            PhotoStore.MediaItem sole = playlist.get(0);
            if (currentKind == sole.kind && isSingleItemAlreadyShowing(sole)) {
                if (sole.kind == PhotoStore.KIND_IMAGE && frontSlide != null) {
                    startMotion(frontSlide.fg, 0);
                    ui.postDelayed(advance, intervalMs());
                }
                return;
            }
            showMediaItem(sole, 0, true);
            if (sole.kind == PhotoStore.KIND_IMAGE) {
                ui.postDelayed(advance, intervalMs());
            }
            return;
        }

        index = (index + 1) % playlist.size();
        PhotoStore.MediaItem item = playlist.get(index);
        showMediaItem(item, index, false);
        if (item.kind == PhotoStore.KIND_IMAGE || item.kind == PhotoStore.KIND_HTML) {
            ui.postDelayed(advance, intervalMs());
        }
    }

    private boolean isSingleItemAlreadyShowing(PhotoStore.MediaItem sole) {
        if (sole.kind == PhotoStore.KIND_IMAGE) {
            return frontSlide != null && frontSlide.getVisibility() == View.VISIBLE;
        }
        if (sole.kind == PhotoStore.KIND_VIDEO) {
            return videoLayer.getVisibility() == View.VISIBLE && sole.uri.equals(activeVideoUri);
        }
        if (sole.kind == PhotoStore.KIND_HTML) {
            return webView != null && webView.getVisibility() == View.VISIBLE && sole.uri.equals(loadedHtmlKey);
        }
        return false;
    }

    private void showMediaItem(PhotoStore.MediaItem item, int idx, boolean soleItem) {
        currentKind = item.kind;
        backdrop.invalidate();
        if (item.kind == PhotoStore.KIND_HTML) {
            showHtmlItem(item);
        } else if (item.kind == PhotoStore.KIND_VIDEO) {
            showVideoItem(item, soleItem);
        } else {
            showImageItem(item, idx);
        }
    }

    private void stopAllLayers() {
        currentKind = 0;
        ui.removeCallbacks(advance);
        stopMotion();
        hidePhotoSlides();
        stopVideoLayer(false);
        hideHtmlLayer();
    }

    // ---- HTML 动态网页壁纸 ----

    private void showHtmlItem(final PhotoStore.MediaItem item) {
        stopMotion();
        hidePhotoSlides();
        stopVideoLayer(false);
        ensureWebView();
        if (webView == null) {
            return;
        }
        bringBelowBackdrop(webView);
        webView.setVisibility(View.VISIBLE);
        try {
            webView.onResume();
        } catch (Throwable ignored) {
        }
        if (item.uri.equals(loadedHtmlKey)) {
            injectAutoFitJs(webView, scaleMode);
            return;
        }
        loadedHtmlKey = item.uri;
        if (item.uri.startsWith("content://")) {
            ensureWorker();
            final int g = gen;
            final Handler w = worker;
            if (w == null) {
                return;
            }
            w.post(new Runnable() {
                @Override
                public void run() {
                    final String html = PhotoStore.readUtf8Content(getContext(), item.uri, MAX_HTML_CONTENT_BYTES);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (g != gen || released || webView == null) {
                                return;
                            }
                            if (html != null && html.length() > 0) {
                                webView.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null);
                            } else if (playlist.size() > 1) {
                                advanceNow();
                            }
                        }
                    });
                }
            });
        } else {
            webView.loadUrl(item.uri);
        }
    }

    private void hideHtmlLayer() {
        if (webView == null) {
            return;
        }
        webView.setVisibility(View.GONE);
        try {
            webView.onPause();
            webView.stopLoading();
            webView.loadUrl("about:blank");
        } catch (Throwable ignored) {
        }
        loadedHtmlKey = "";
    }

    /**
     * HTML 壁纸加载失败时的兜底页：纯 CSS 星空渐变，零外部资源、零 JS。
     * 目的是让「页面挂了」时屏幕仍是夜空而不是黑屏。
     */
    private void showFallbackPage(WebView view) {
        if (view == null) {
            return;
        }
        try {
            view.setVisibility(View.VISIBLE);
            view.loadDataWithBaseURL("file:///android_asset/", FALLBACK_BG_HTML, "text/html", "UTF-8", null);
        } catch (Throwable t) {
            Logs.w(TAG, "load fallback wallpaper page failed", t);
        }
    }

    private static final String FALLBACK_BG_HTML =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
            + "<style>"
            + "html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#0a1226;"
            + "background-image:"
            + "radial-gradient(38% 46% at 86% 20%,rgba(255,224,110,.42),rgba(255,224,110,0) 70%),"
            + "radial-gradient(2px 2px at 12% 16%,rgba(255,246,200,.95),rgba(255,246,200,0) 100%),"
            + "radial-gradient(1.8px 1.8px at 27% 10%,rgba(255,238,160,.85),rgba(255,238,160,0) 100%),"
            + "radial-gradient(1.6px 1.6px at 41% 7%,rgba(255,246,200,.80),rgba(255,246,200,0) 100%),"
            + "radial-gradient(2px 2px at 56% 14%,rgba(255,238,160,.90),rgba(255,238,160,0) 100%),"
            + "radial-gradient(1.6px 1.6px at 68% 8%,rgba(255,246,200,.75),rgba(255,246,200,0) 100%),"
            + "radial-gradient(1.8px 1.8px at 34% 28%,rgba(255,238,160,.70),rgba(255,238,160,0) 100%),"
            + "radial-gradient(1.6px 1.6px at 17% 34%,rgba(255,246,200,.65),rgba(255,246,200,0) 100%),"
            + "linear-gradient(180deg,#091634 0%,#12305f 38%,#1f5090 62%,#16304f 78%,#0b1626 100%);"
            + "}"
            + "</style></head><body></body></html>";

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureWebView() {
        if (webView != null) {
            return;
        }
        try {
            WallpaperWebView wv = new WallpaperWebView(getContext());
            // ⚠️ 强制软件渲染：部分老设备（实测 XHF Android 8.1）GPU 硬件加速对全屏 WebView
            // 会有纹理损坏（整幅/整列花屏条纹，重启不复现消除）。壁纸只是渐变+星空 canvas，
            // 软件渲染完全够用，换来所有设备上确定性的正确显示。
            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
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
                    injectAutoFitJs(view, scaleMode);
                }

                @Override
                public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                    super.onReceivedError(view, errorCode, description, failingUrl);
                    if (released || view == null) {
                        return;
                    }
                    Logs.w(TAG, "wallpaper html error " + errorCode + " " + description + " url=" + failingUrl);
                    // 只有主文档失败才兜底（子资源失败不能把正常页面换掉）
                    if (failingUrl != null && failingUrl.equals(loadedHtmlKey)) {
                        showFallbackPage(view);
                    }
                }
            });
            int idx = Math.max(0, indexOfChild(backdrop));
            addView(wv, idx, full());
            webView = wv;
        } catch (Throwable t) {
            Logs.w(TAG, "init wallpaper webview failed", t);
            webView = null;
        }
    }

    private static void injectAutoFitJs(WebView view, String mode) {
        if (view == null) {
            return;
        }
        String modeNorm = ("contain".equals(mode) || "fit_blur".equals(mode)) ? "contain" : "cover";
        String js = "(function(mode){"
                + "var d=document.documentElement,b=document.body;"
                + "if(!d||!b)return;"
                + "if(!document.getElementById('__xz_bg_fit_css')){"
                + "var s=document.createElement('style');"
                + "s.id='__xz_bg_fit_css';"
                + "s.textContent='html,body{overflow:hidden!important;scrollbar-width:none!important;margin:0;}"
                + "::-webkit-scrollbar{display:none!important;}';"
                + "(document.head||d).appendChild(s);"
                + "}"
                + "window.__xzBgScaleMode=mode;"
                + "function fit(){"
                + "if(document.getElementById('wallpaper-canvas'))return;"
                + "var m=window.__xzBgScaleMode||'cover';"
                + "var vw=window.innerWidth||d.clientWidth||1,vh=window.innerHeight||d.clientHeight||1;"
                + "b.style.transform='';b.style.transformOrigin='';"
                + "var rw=Math.max(b.scrollWidth||0,b.offsetWidth||0);"
                + "var rh=Math.max(b.scrollHeight||0,b.offsetHeight||0);"
                + "if(rw<=0||rh<=0)return;"
                + "if(Math.abs(rw-vw)>12||Math.abs(rh-vh)>12){"
                + "var sc=(m==='contain')?Math.min(vw/rw,vh/rh):Math.max(vw/rw,vh/rh);"
                + "if(sc>0.05&&sc<10){"
                + "var tx=(vw-rw*sc)*0.5,ty=(vh-rh*sc)*0.5;"
                + "b.style.transformOrigin='0 0';"
                + "b.style.transform='translate('+tx+'px,'+ty+'px) scale('+sc+')';"
                + "}}}"
                + "if(!window.__xzBgFitBound){window.__xzBgFitBound=true;window.addEventListener('resize',fit);}"
                + "fit();setTimeout(fit,150);setTimeout(fit,600);"
                + "})('" + modeNorm + "');";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            view.evaluateJavascript(js, null);
        } else {
            view.loadUrl("javascript:" + js);
        }
    }

    private void destroyWebView() {
        WallpaperWebView wv = webView;
        webView = null;
        loadedHtmlKey = "";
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

    private void showVideoItem(final PhotoStore.MediaItem item, boolean soleItem) {
        stopMotion();
        hidePhotoSlides();
        hideHtmlLayer();

        activeVideoUri = item.uri;
        activeVideoLoop = soleItem;
        bringBelowBackdrop(videoLayer);
        videoLayer.setVisibility(View.VISIBLE);
        videoLayer.setAlpha(1f);

        loadVideoBlurFrameAsync(item.uri);
        PerfDiag.resetVideo();

        if (videoSurfaceTexture == null) {
            return;
        }
        startVideoPlayback(item.uri, soleItem);
    }

    private void loadVideoBlurFrameAsync(final String uri) {
        if (!"fit_blur".equals(scaleMode)) {
            videoBlurBg.setVisibility(View.GONE);
            return;
        }
        ensureWorker();
        final Handler w = worker;
        final int g = gen;
        if (w == null) {
            return;
        }
        w.post(new Runnable() {
            @Override
            public void run() {
                Bitmap frame = PhotoStore.loadVideoFrame(getContext(), uri);
                final Bitmap blur = PhotoStore.makeBlurred(frame);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (g != gen || released || !uri.equals(activeVideoUri)) {
                            return;
                        }
                        if (blur != null && "fit_blur".equals(scaleMode)) {
                            videoBlurBg.setImageBitmap(blur);
                            videoBlurBg.setVisibility(View.VISIBLE);
                        } else {
                            videoBlurBg.setVisibility(View.GONE);
                        }
                    }
                });
            }
        });
    }

    private void startVideoPlayback(final String uri, final boolean loop) {
        if (videoSurfaceTexture == null || uri == null || uri.length() == 0) {
            return;
        }
        releaseVideoPlayer();
        final int g = ++videoGen;
        videoPrepared = false;
        videoW = 0;
        videoH = 0;
        ensureVideoWorker();
        final Handler vh = videoHandler;
        if (vh == null) {
            return;
        }
        // Surface 归主线程创建与释放，工作线程只引用它去 setSurface。
        final Surface s = new Surface(videoSurfaceTexture);
        videoSurface = s;
        // ⚠️ setDataSource 是同步 binder 调用：实测部分老设备（XHF，Android 8.1）对内置 mp4
        // 会永不返回，主线程调用直接 ANR 卡死整个应用。创建/设源/prepare 全部挪到专用
        // 工作线程（卡死只烧掉这一条线程），主线程只做 UI；超过 VIDEO_OPEN_TIMEOUT_MS
        // 仍无 prepared 即判定失败，走兜底回退。
        vh.post(new Runnable() {
            @Override
            public void run() {
                if (g != videoGen || released) {
                    return;
                }
                final MediaPlayer mp = new MediaPlayer();
                AssetFileDescriptor afd = null;
                try {
                    mp.setSurface(s);
                    mp.setVolume(0f, 0f);
                    // 不用 MediaPlayer 自带循环：部分设备的 AWPlayer 在 EOS 后内部 restart 会报
                    // "invalid start() call" 并停在最后一帧（播完一遍就静止）。统一关闭框架循环，
                    // 由 OnCompletionListener 播完后重建 MediaPlayer 继续循环。
                    mp.setLooping(false);
                    mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                        @Override
                        public void onVideoSizeChanged(final MediaPlayer player, final int width, final int height) {
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (g != videoGen || released || player != videoPlayer) {
                                        return;
                                    }
                                    videoW = width;
                                    videoH = height;
                                    applyVideoTransform();
                                }
                            });
                        }
                    });
                    mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                        @Override
                        public void onPrepared(final MediaPlayer player) {
                            // 回调在 album-video-open 线程：getVideoWidth/start 都是 binder 调用，
                            // 留在工作线程执行，主线程只更新尺寸/画面变换。
                            if (g != videoGen || released || player != videoPlayer) {
                                return;
                            }
                            final int w = player.getVideoWidth();
                            final int h = player.getVideoHeight();
                            if (resumed) {
                                try {
                                    player.start();
                                } catch (Throwable ignored) {
                                }
                            }
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (g != videoGen || released || player != videoPlayer) {
                                        return;
                                    }
                                    videoPrepared = true;
                                    videoW = w;
                                    videoH = h;
                                    applyVideoTransform();
                                    if (resumed) {
                                        postVideoPlayerOp(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (player != videoPlayer || released || !resumed) {
                                                    return;
                                                }
                                                try {
                                                    if (!player.isPlaying()) {
                                                        player.start();
                                                    }
                                                } catch (Throwable ignored) {
                                                }
                                            }
                                        });
                                    }
                                }
                            });
                        }
                    });
                    mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                        @Override
                        public void onCompletion(final MediaPlayer player) {
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (g != videoGen || released || !resumed || player != videoPlayer) {
                                        return;
                                    }
                                    if (loop) {
                                        // 单条目循环：本机 AWPlayer 在 complete 状态调 start()/seekTo()+start() 都会报
                                        // invalid start() call 并停在最后一帧（且 Java 侧不抛异常，无法靠 catch 兜底）。
                                        // 唯一可靠的做法是播完后重建 MediaPlayer 从 0 开始播放。
                                        startVideoPlayback(uri, true);
                                        return;
                                    }
                                    if (playlist.size() > 1) {
                                        advanceNow();
                                    }
                                }
                            });
                        }
                    });
                    mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                        @Override
                        public boolean onError(final MediaPlayer player, final int what, final int extra) {
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (g != videoGen || released || player != videoPlayer) {
                                        return;
                                    }
                                    Logs.w(TAG, "video wallpaper error what=" + what + " extra=" + extra);
                                    releaseVideoPlayer();
                                    if (playlist.size() > 1 && resumed) {
                                        ui.postDelayed(advance, 400L);
                                    }
                                }
                            });
                            return true;
                        }
                    });
                    afd = PhotoStore.openBuiltinVideoAsset(getContext(), uri);
                    if (afd != null) {
                        mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                    } else {
                        mp.setDataSource(getContext(), Uri.parse(uri));
                    }
                    // 只有 setDataSource 成功后才交给主线程释放；卡在 setDataSource 里的实例
                    // 绝不共享字段——对它调 release 一样可能卡死，只能随线程一起废弃。
                    if (g == videoGen && !released) {
                        videoPlayer = mp;
                        mp.prepareAsync();
                    } else {
                        try {
                            mp.release();
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable t) {
                    Logs.w(TAG, "open video wallpaper failed", t);
                    try {
                        mp.release();
                    } catch (Throwable ignored) {
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            onVideoOpenFailed(g);
                        }
                    });
                } finally {
                    if (afd != null) {
                        try {
                            afd.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        });
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (g != videoGen || videoPrepared || released || !resumed) {
                    return;
                }
                Logs.w(TAG, "video wallpaper open timeout after " + VIDEO_OPEN_TIMEOUT_MS + "ms, fallback");
                onVideoOpenFailed(g);
            }
        }, VIDEO_OPEN_TIMEOUT_MS);
    }

    /** 视频打开失败（异常或 binder 卡死超时）的统一兜底：摘掉视频层，能轮换就轮换，否则退回纯色背景。 */
    private void onVideoOpenFailed(int g) {
        if (g != videoGen || released || !resumed) {
            return;
        }
        stopVideoLayer(false);
        if (playlist.size() > 1) {
            ui.postDelayed(advance, 400L);
        }
    }

    private void ensureVideoWorker() {
        if (videoHandler != null) {
            return;
        }
        videoThread = new HandlerThread("album-video-open");
        videoThread.setPriority(Thread.MIN_PRIORITY);
        videoThread.start();
        videoHandler = new Handler(videoThread.getLooper());
    }

    private void applyVideoTransform() {
        if (videoW <= 0 || videoH <= 0) {
            return;
        }
        int viewW = videoView.getWidth();
        int viewH = videoView.getHeight();
        if (viewW <= 0 || viewH <= 0) {
            return;
        }
        float vidRatio = (float) videoW / (float) videoH;
        float viewRatio = (float) viewW / (float) viewH;
        float sx = 1f;
        float sy = 1f;
        boolean cover = "cover".equals(scaleMode);
        if (cover) {
            if (vidRatio > viewRatio) {
                sx = vidRatio / viewRatio;
            } else if (viewRatio > vidRatio) {
                sy = viewRatio / vidRatio;
            }
        } else {
            if (vidRatio > viewRatio) {
                sy = viewRatio / vidRatio;
            } else if (viewRatio > vidRatio) {
                sx = vidRatio / viewRatio;
            }
        }
        Matrix m = new Matrix();
        m.setScale(sx, sy, viewW * 0.5f, viewH * 0.5f);
        videoView.setTransform(m);
    }

    private void stopVideoLayer(boolean keepUri) {
        if (!keepUri) {
            activeVideoUri = "";
        }
        PerfDiag.stopVideo();
        videoGen++;
        releaseVideoPlayer();
        videoBlurBg.setImageDrawable(null);
        videoBlurBg.setVisibility(View.GONE);
        videoLayer.setVisibility(View.GONE);
    }

    /** 把某个 MediaPlayer 操作排到视频工作线程；主线程不做任何同步 binder 调用。 */
    private void postVideoPlayerOp(Runnable op) {
        Handler vh = videoHandler;
        if (vh != null) {
            vh.post(op);
        } else {
            op.run();
        }
    }

    private void releaseVideoPlayer() {
        videoPrepared = false;
        final MediaPlayer mp = videoPlayer;
        videoPlayer = null;
        final Surface s = videoSurface;
        videoSurface = null;
        if (mp == null && s == null) {
            return;
        }
        postVideoPlayerOp(new Runnable() {
            @Override
            public void run() {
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
                if (s != null) {
                    try {
                        s.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    // ---- 照片轮播 + 模糊填充 + 切换特效 + 画面特效 ----

    private void showImageItem(final PhotoStore.MediaItem item, final int idx) {
        hideHtmlLayer();
        stopVideoLayer(false);
        ensureWorker();
        final Handler w = worker;
        final int g = gen;
        if (w == null) {
            return;
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        final int maxW = Math.max(1, dm.widthPixels);
        final int maxH = Math.max(1, dm.heightPixels);
        final PhotoSlide target = (frontSlide == slideA) ? slideB : slideA;
        w.post(new Runnable() {
            @Override
            public void run() {
                final Bitmap bmp = PhotoStore.loadBitmap(getContext(), item.uri, maxW, maxH);
                if (bmp == null) {
                    Logs.w(TAG, "background image decode failed: " + item.uri);
                    ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (g == gen && resumed && playlist.size() > 1) {
                                advanceNow();
                            }
                        }
                    }, 150L);
                    return;
                }
                final Bitmap blur = PhotoStore.makeBlurred(bmp);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (g != gen || released) {
                            return;
                        }
                        presentImageSlide(target, bmp, blur, idx);
                    }
                });
            }
        });
    }

    private void presentImageSlide(final PhotoSlide incoming, Bitmap fg, Bitmap blur, int idx) {
        final PhotoSlide outgoing = (frontSlide != null && frontSlide != incoming) ? frontSlide : null;
        bringBelowBackdrop(incoming);
        incoming.setBitmaps(fg, blur);
        incoming.applyScaleMode(scaleMode);
        incoming.setVisibility(View.VISIBLE);
        incoming.animate().cancel();
        if (outgoing != null) {
            outgoing.animate().cancel();
        }
        stopMotion();
        resetTransform(incoming);
        resetTransform(incoming.fg);

        animateTransition(incoming, outgoing, idx);
        frontSlide = incoming;
        startMotion(incoming.fg, idx);
    }

    private void animateTransition(final PhotoSlide inView, final PhotoSlide outView, int idx) {
        String eff = transition;
        if ("random".equals(eff)) {
            eff = TRANS_CHOICES[Math.abs(idx * 31 + 7) % TRANS_CHOICES.length];
        }
        int w = Math.max(getWidth(), getResources().getDisplayMetrics().widthPixels);

        if ("none".equals(eff)) {
            inView.setAlpha(1f);
            resetTransform(inView);
            if (outView != null) {
                outView.setAlpha(0f);
                outView.setVisibility(View.GONE);
            }
            return;
        }

        if ("slide".equals(eff)) {
            inView.setAlpha(0f);
            inView.setTranslationX(w * 0.28f);
            inView.animate().alpha(1f).translationX(0f).setDuration(TRANS_SLIDE_MS)
                    .setInterpolator(new DecelerateInterpolator(1.6f)).start();
            if (outView != null && outView.getVisibility() == View.VISIBLE) {
                outView.animate().alpha(0f).translationX(-w * 0.16f).setDuration(TRANS_SLIDE_MS)
                        .setListener(hideAfter(outView)).start();
            }
            return;
        }

        if ("zoom_fade".equals(eff)) {
            inView.setAlpha(0f);
            inView.setScaleX(1.12f);
            inView.setScaleY(1.12f);
            inView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(TRANS_FADE_MS)
                    .setInterpolator(new AccelerateDecelerateInterpolator()).start();
            if (outView != null && outView.getVisibility() == View.VISIBLE) {
                outView.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(TRANS_FADE_MS)
                        .setListener(hideAfter(outView)).start();
            }
            return;
        }

        if ("push".equals(eff)) {
            inView.setAlpha(1f);
            inView.setTranslationX(w);
            inView.animate().translationX(0f).setDuration(TRANS_PUSH_MS)
                    .setInterpolator(new DecelerateInterpolator(1.8f)).start();
            if (outView != null && outView.getVisibility() == View.VISIBLE) {
                outView.animate().translationX(-w * 0.45f).alpha(0.3f).setDuration(TRANS_PUSH_MS)
                        .setInterpolator(new DecelerateInterpolator(1.8f))
                        .setListener(hideAfter(outView)).start();
            }
            return;
        }

        // fade（默认淡入淡出）
        inView.setAlpha(0f);
        inView.animate().alpha(1f).setDuration(TRANS_FADE_MS)
                .setInterpolator(new AccelerateDecelerateInterpolator()).start();
        if (outView != null && outView.getVisibility() == View.VISIBLE) {
            outView.animate().alpha(0f).setDuration(TRANS_FADE_MS)
                    .setListener(hideAfter(outView)).start();
        }
    }

    private Animator.AnimatorListener hideAfter(final View v) {
        return new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (v != frontSlide) {
                    v.setVisibility(View.GONE);
                    resetTransform(v);
                }
            }
        };
    }

    private void startMotion(ImageView target, int idx) {
        stopMotion();
        if (target == null || target.getDrawable() == null) {
            return;
        }
        String eff = motion;
        if ("random".equals(eff)) {
            eff = MOTION_CHOICES[Math.abs(idx * 17 + 3) % MOTION_CHOICES.length];
        }
        if ("none".equals(eff)) {
            resetTransform(target);
            return;
        }
        long dur = Math.min(30000L, Math.max(6000L, intervalSec * 1000L + 2000L));
        resetTransform(target);

        ObjectAnimator oa = null;
        if ("zoom_in".equals(eff)) {
            oa = ObjectAnimator.ofPropertyValuesHolder(target,
                    PropertyValuesHolder.ofFloat("scaleX", 1f, 1.13f),
                    PropertyValuesHolder.ofFloat("scaleY", 1f, 1.13f));
        } else if ("zoom_out".equals(eff)) {
            oa = ObjectAnimator.ofPropertyValuesHolder(target,
                    PropertyValuesHolder.ofFloat("scaleX", 1.13f, 1f),
                    PropertyValuesHolder.ofFloat("scaleY", 1.13f, 1f));
        } else if ("float".equals(eff)) {
            float sxDir = (idx % 2 == 0) ? 1f : -1f;
            float syDir = (idx % 3 == 0) ? -1f : 1f;
            oa = ObjectAnimator.ofPropertyValuesHolder(target,
                    PropertyValuesHolder.ofFloat("scaleX", 1.03f, 1.06f),
                    PropertyValuesHolder.ofFloat("scaleY", 1.03f, 1.06f),
                    PropertyValuesHolder.ofFloat("translationX", 0f, Theme.dp(8f) * sxDir),
                    PropertyValuesHolder.ofFloat("translationY", 0f, Theme.dp(12f) * syDir));
        } else {
            // ken_burns
            float dirX = (idx % 2 == 0) ? -1f : 1f;
            float dirY = (idx % 3 == 0) ? 1f : -1f;
            oa = ObjectAnimator.ofPropertyValuesHolder(target,
                    PropertyValuesHolder.ofFloat("scaleX", 1f, 1.09f),
                    PropertyValuesHolder.ofFloat("scaleY", 1f, 1.09f),
                    PropertyValuesHolder.ofFloat("translationX", 0f, Theme.dp(12f) * dirX),
                    PropertyValuesHolder.ofFloat("translationY", 0f, Theme.dp(7f) * dirY));
        }
        oa.setDuration(dur);
        oa.setInterpolator(new AccelerateDecelerateInterpolator());
        oa.start();
        motionAnim = oa;
    }

    private void stopMotion() {
        if (motionAnim != null) {
            motionAnim.cancel();
            motionAnim = null;
        }
    }

    private void hidePhotoSlides() {
        slideA.animate().cancel();
        slideB.animate().cancel();
        slideA.setAlpha(0f);
        slideB.setAlpha(0f);
        slideA.setVisibility(View.GONE);
        slideB.setVisibility(View.GONE);
        frontSlide = null;
    }

    private void bringBelowBackdrop(View child) {
        if (child == null) {
            return;
        }
        int bgIdx = indexOfChild(backdrop);
        if (child.getParent() == this) {
            if (bgIdx > 0 && indexOfChild(child) == bgIdx - 1) {
                return;
            }
            removeView(child);
            bgIdx = indexOfChild(backdrop);
        }
        addView(child, Math.max(0, bgIdx), full());
    }

    private static void resetTransform(View v) {
        if (v == null) {
            return;
        }
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.setTranslationX(0f);
        v.setTranslationY(0f);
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

    // ---- 复合幻灯片层：下层模糊背景 + 上层前景图 ----

    private static final class PhotoSlide extends FrameLayout {
        final ImageView blurBg;
        final ImageView fg;

        PhotoSlide(Context c) {
            super(c);
            setClipChildren(true);
            setAlpha(0f);
            setVisibility(View.GONE);

            blurBg = new ImageView(c);
            blurBg.setScaleType(ImageView.ScaleType.CENTER_CROP);
            blurBg.setScaleX(1.14f);
            blurBg.setScaleY(1.14f);
            blurBg.setVisibility(View.GONE);
            addView(blurBg, full());

            fg = new ImageView(c);
            fg.setScaleType(ImageView.ScaleType.CENTER_CROP);
            addView(fg, full());
        }

        void setBitmaps(Bitmap fgBmp, Bitmap blurBmp) {
            fg.setImageBitmap(fgBmp);
            if (blurBmp != null) {
                blurBg.setImageBitmap(blurBmp);
            } else {
                blurBg.setImageDrawable(null);
            }
        }

        void applyScaleMode(String scaleMode) {
            if ("fit_blur".equals(scaleMode)) {
                fg.setScaleType(ImageView.ScaleType.FIT_CENTER);
                blurBg.setVisibility(blurBg.getDrawable() != null ? View.VISIBLE : View.GONE);
            } else if ("contain".equals(scaleMode)) {
                fg.setScaleType(ImageView.ScaleType.FIT_CENTER);
                blurBg.setVisibility(View.GONE);
            } else {
                fg.setScaleType(ImageView.ScaleType.CENTER_CROP);
                blurBg.setVisibility(View.GONE);
            }
        }

        void clear() {
            animate().cancel();
            fg.setImageDrawable(null);
            blurBg.setImageDrawable(null);
            blurBg.setVisibility(View.GONE);
            setVisibility(View.GONE);
        }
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
