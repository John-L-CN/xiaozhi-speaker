package com.xiaozhi.speaker.util;

import android.os.SystemClock;

/**
 * 播放期性能诊断（零依赖、开销极小）：壁纸视频帧节奏 + 播放音乐时主线程掉帧。
 *
 * <p>只做累计计数，不分配、不打日志；由 Web 后台 {@code /api/diag} 或停止时的一条
 * summary 日志读出。用来区分「视频解码/送帧卡」与「主线程卡住导致画面冻结」。
 */
public final class PerfDiag {

    private PerfDiag() {
    }

    // ---- 壁纸视频帧节奏（AlbumView.onSurfaceTextureUpdated 调用） ----

    private static volatile long vfFirstMs;
    private static volatile long vfLastMs;
    private static volatile long vfMaxGapMs;
    private static volatile int vfFrames;
    private static volatile int vfOver50;
    private static volatile String lastVideo = "";

    /** 新视频开始播放时调用：清零统计。 */
    public static synchronized void resetVideo() {
        vfFirstMs = 0L;
        vfLastMs = 0L;
        vfMaxGapMs = 0L;
        vfFrames = 0;
        vfOver50 = 0;
    }

    /** 每来一帧视频调用一次（只记录时间戳差，不做 IO/日志）。 */
    public static void videoFrame() {
        long now = SystemClock.uptimeMillis();
        long last = vfLastMs;
        if (vfFirstMs == 0L) {
            vfFirstMs = now;
        }
        if (last > 0L) {
            long gap = now - last;
            if (gap < 0L) {
                gap = 0L;
            }
            vfFrames++;
            if (gap > vfMaxGapMs) {
                vfMaxGapMs = gap;
            }
            if (gap > 50L) {
                vfOver50++;
            }
        }
        vfLastMs = now;
    }

    /** 停止/切换视频时调用：存下最后一次摘要。 */
    public static void stopVideo() {
        String s = videoSummary();
        if (!"none".equals(s)) {
            lastVideo = s;
        }
    }

    public static String videoSummary() {
        int frames = vfFrames;
        long first = vfFirstMs;
        long last = vfLastMs;
        if (frames <= 0 || first <= 0L || last <= first) {
            return "none";
        }
        long span = last - first;
        double fps = frames * 1000.0 / span;
        return String.format(java.util.Locale.US,
                "frames=%d span=%dms avgFps=%.1f maxGap=%dms over50ms=%d",
                frames, span, fps, vfMaxGapMs, vfOver50);
    }

    public static String lastVideoSummary() {
        return lastVideo.length() > 0 ? lastVideo : videoSummary();
    }

    // ---- 主线程掉帧（播放音乐期间由 HomeActivity 的 Choreographer 回调喂） ----

    private static volatile boolean uiOn;
    private static volatile long uiStartNs;
    private static volatile long uiLastNs;
    private static volatile long uiMaxGapMs;
    private static volatile long uiPeriodNs = 16_666_667L;
    private static volatile int uiFrames;
    private static volatile int uiDropped;
    private static volatile String lastUi = "";

    public static synchronized void startUiMonitor(float refreshHz) {
        uiPeriodNs = (long) (1_000_000_000.0 / Math.max(30f, refreshHz > 0f ? refreshHz : 60f));
        uiStartNs = 0L;
        uiLastNs = 0L;
        uiMaxGapMs = 0L;
        uiFrames = 0;
        uiDropped = 0;
        uiOn = true;
    }

    /** Choreographer 每帧回调一次。 */
    public static void uiFrame(long frameTimeNanos) {
        if (!uiOn) {
            return;
        }
        long last = uiLastNs;
        if (uiStartNs == 0L) {
            uiStartNs = frameTimeNanos;
        }
        if (last > 0L) {
            long gap = frameTimeNanos - last;
            if (gap < 0L) {
                gap = 0L;
            }
            uiFrames++;
            long gapMs = gap / 1_000_000L;
            if (gapMs > uiMaxGapMs) {
                uiMaxGapMs = gapMs;
            }
            if (gap > uiPeriodNs + uiPeriodNs / 2L) {
                uiDropped++;
            }
        }
        uiLastNs = frameTimeNanos;
    }

    public static void stopUiMonitor() {
        if (!uiOn) {
            return;
        }
        uiOn = false;
        String s = uiSummary();
        if (!"none".equals(s)) {
            lastUi = s;
        }
    }

    public static String uiSummary() {
        int frames = uiFrames;
        long start = uiStartNs;
        long last = uiLastNs;
        if (frames <= 0 || start <= 0L || last <= start) {
            return "none";
        }
        long spanMs = (last - start) / 1_000_000L;
        return String.format(java.util.Locale.US,
                "frames=%d span=%dms maxGap=%dms dropped=%d refresh=%.0fHz",
                frames, spanMs, uiMaxGapMs, uiDropped,
                1_000_000_000.0 / Math.max(1L, uiPeriodNs));
    }

    public static String lastUiSummary() {
        return lastUi.length() > 0 ? lastUi : uiSummary();
    }
}
