package com.tangbao.speaker.ui;

import android.view.MotionEvent;

/**
 * 主屏左右边缘（各占 1/3 屏宽）上下滑动手势识别器：
 * <ul>
 *   <li>左侧 1/3 屏幕：上滑增加亮度、下滑降低亮度；</li>
 *   <li>中间 1/3 屏幕：不拦截，保留原有交互；</li>
 *   <li>右侧 1/3 屏幕：上滑增大音量、下滑减小音量。</li>
 * </ul>
 *
 * <p>纯坐标与状态机计算与系统 View 解耦，便于单测覆盖边界条件。</p>
 */
public final class ScreenSwipeGesture {

    public static final int ZONE_NONE = 0;
    public static final int ZONE_BRIGHTNESS = 1;
    public static final int ZONE_VOLUME = 2;

    /** 有效触发区占总屏宽的比例（左 1/3 亮度，右 1/3 音量）。 */
    public static final float ZONE_FRACTION = 1f / 3f;
    /** 滑动满量程（0% -> 100%）对应的屏幕高度占比。 */
    public static final float FULL_RANGE_HEIGHT_FRACTION = 0.65f;
    /** 亮度最小值（与 DeviceControl.MIN_BRIGHTNESS 保持一致）。 */
    public static final float MIN_BRIGHTNESS = 0.05f;
    /** 亮度最大值。 */
    public static final float MAX_BRIGHTNESS = 1.0f;
    /** 竖向位移相对横向位移的最小倍数，防止水平拖进度条误触。 */
    private static final float VERTICAL_DOMINANCE_RATIO = 1.2f;

    public interface Callback {
        boolean isGestureEnabled();

        void onDragStart(int zone);

        /**
         * @param zone   {@link #ZONE_BRIGHTNESS} 或 {@link #ZONE_VOLUME}
         * @param deltaY 相对起滑点的纵向位移（像素，上滑为正、下滑为负）
         * @param height 容器高度（像素）
         */
        void onDragMove(int zone, float deltaY, int height);

        void onDragEnd(int zone);
    }

    private final float touchSlop;
    private final Callback callback;

    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private int zone = ZONE_NONE;
    private float downX;
    private float downY;
    private float anchorY;
    private boolean dragging;
    private boolean rejected;

    public ScreenSwipeGesture(float touchSlop, Callback callback) {
        this.touchSlop = Math.max(1f, touchSlop);
        this.callback = callback;
    }

    /** 根据落点横坐标与容器宽度划分区域：左 1/3 亮度、中 1/3 无手势、右 1/3 音量。 */
    public static int classifyZone(float x, int width) {
        if (width <= 0 || x < 0f || x > width) {
            return ZONE_NONE;
        }
        float band = width * ZONE_FRACTION;
        if (x < band) {
            return ZONE_BRIGHTNESS;
        }
        if (x > width - band) {
            return ZONE_VOLUME;
        }
        return ZONE_NONE;
    }

    /** 根据起滑亮度与纵向位移（上滑为正）计算目标亮度 [0.05, 1.0]。 */
    public static float computeBrightness(float startBrightness, float deltaY, int height) {
        float clampedStart = clamp(startBrightness, MIN_BRIGHTNESS, MAX_BRIGHTNESS);
        if (height <= 0 || deltaY == 0f) {
            return clampedStart;
        }
        float span = Math.max(height * FULL_RANGE_HEIGHT_FRACTION, 1f);
        float delta = (deltaY / span) * (MAX_BRIGHTNESS - MIN_BRIGHTNESS);
        return clamp(clampedStart + delta, MIN_BRIGHTNESS, MAX_BRIGHTNESS);
    }

    /** 根据起滑音量与纵向位移（上滑为正）计算目标媒体音量 [0, maxVol]。 */
    public static int computeVolume(int startVol, int maxVol, float deltaY, int height) {
        int safeMax = Math.max(1, maxVol);
        int clampedStart = Math.max(0, Math.min(safeMax, startVol));
        if (height <= 0 || deltaY == 0f) {
            return clampedStart;
        }
        float span = Math.max(height * FULL_RANGE_HEIGHT_FRACTION, 1f);
        int target = Math.round(clampedStart + (deltaY / span) * safeMax);
        return Math.max(0, Math.min(safeMax, target));
    }

    public boolean isDragging() {
        return dragging;
    }

    /** 供根容器 onInterceptTouchEvent 调用：仅在确认左右 1/3 区域竖向拖动时返回 true 拦截子视图。 */
    public boolean onInterceptTouchEvent(MotionEvent e, int width, int height) {
        if (e == null || callback == null || !callback.isGestureEnabled()) {
            cancelIfDragging();
            return false;
        }
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                reset();
                activePointerId = e.getPointerId(0);
                downX = e.getX();
                downY = e.getY();
                zone = classifyZone(downX, width);
                return false;

            case MotionEvent.ACTION_POINTER_DOWN:
                rejected = true;
                return false;

            case MotionEvent.ACTION_MOVE:
                if (dragging) {
                    return true;
                }
                if (rejected || zone == ZONE_NONE) {
                    return false;
                }
                int idx = e.findPointerIndex(activePointerId);
                if (idx < 0) {
                    return false;
                }
                return tryStartDrag(e.getX(idx), e.getY(idx));

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                reset();
                return false;

            default:
                return false;
        }
    }

    /**
     * 供根容器 onTouchEvent 调用。
     *
     * @return true 表示本次事件已被亮度/音量滑动消费，调用方不应再交给单击/双击手势。
     */
    public boolean onTouchEvent(MotionEvent e, int width, int height) {
        if (e == null || callback == null) {
            return false;
        }
        if (!callback.isGestureEnabled()) {
            cancelIfDragging();
            return false;
        }
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    reset();
                    activePointerId = e.getPointerId(0);
                    downX = e.getX();
                    downY = e.getY();
                    zone = classifyZone(downX, width);
                }
                return false;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (dragging) {
                    finishDrag();
                    rejected = true;
                    return true;
                }
                rejected = true;
                return false;

            case MotionEvent.ACTION_MOVE: {
                int idx = e.findPointerIndex(activePointerId);
                if (idx < 0) {
                    return dragging;
                }
                float x = e.getX(idx);
                float y = e.getY(idx);
                if (!dragging) {
                    if (rejected || zone == ZONE_NONE) {
                        return false;
                    }
                    if (!tryStartDrag(x, y)) {
                        return false;
                    }
                }
                callback.onDragMove(zone, anchorY - y, height);
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean wasDragging = dragging;
                if (wasDragging) {
                    finishDrag();
                } else {
                    reset();
                }
                return wasDragging;
            }

            default:
                return dragging;
        }
    }

    private boolean tryStartDrag(float x, float y) {
        float dx = Math.abs(x - downX);
        float dy = Math.abs(y - downY);
        if (dx > touchSlop && dx >= dy) {
            rejected = true;
            return false;
        }
        if (dy > touchSlop && dy > dx * VERTICAL_DOMINANCE_RATIO) {
            dragging = true;
            anchorY = y;
            callback.onDragStart(zone);
            return true;
        }
        return false;
    }

    private void finishDrag() {
        int finishedZone = zone;
        reset();
        if (callback != null && finishedZone != ZONE_NONE) {
            callback.onDragEnd(finishedZone);
        }
    }

    private void cancelIfDragging() {
        if (dragging) {
            finishDrag();
        } else {
            reset();
        }
    }

    private void reset() {
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        zone = ZONE_NONE;
        dragging = false;
        rejected = false;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
