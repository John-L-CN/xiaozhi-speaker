package com.tangbao.speaker.ui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** {@link ScreenSwipeGesture} 区域划分（左右各 1/3）与亮度/音量换算单元测试。 */
public class ScreenSwipeGestureTest {

    @Test
    public void classifiesLeftMiddleRightThirds() {
        int width = 900;
        // 左侧 1/3: [0, 300)
        assertEquals(ScreenSwipeGesture.ZONE_BRIGHTNESS, ScreenSwipeGesture.classifyZone(0f, width));
        assertEquals(ScreenSwipeGesture.ZONE_BRIGHTNESS, ScreenSwipeGesture.classifyZone(150f, width));
        assertEquals(ScreenSwipeGesture.ZONE_BRIGHTNESS, ScreenSwipeGesture.classifyZone(299.9f, width));

        // 中间 1/3: [300, 600]
        assertEquals(ScreenSwipeGesture.ZONE_NONE, ScreenSwipeGesture.classifyZone(300f, width));
        assertEquals(ScreenSwipeGesture.ZONE_NONE, ScreenSwipeGesture.classifyZone(450f, width));
        assertEquals(ScreenSwipeGesture.ZONE_NONE, ScreenSwipeGesture.classifyZone(600f, width));

        // 右侧 1/3: (600, 900]
        assertEquals(ScreenSwipeGesture.ZONE_VOLUME, ScreenSwipeGesture.classifyZone(600.1f, width));
        assertEquals(ScreenSwipeGesture.ZONE_VOLUME, ScreenSwipeGesture.classifyZone(750f, width));
        assertEquals(ScreenSwipeGesture.ZONE_VOLUME, ScreenSwipeGesture.classifyZone(900f, width));
    }

    @Test
    public void rejectsInvalidWidthAndOutOfBoundsX() {
        assertEquals(ScreenSwipeGesture.ZONE_NONE, ScreenSwipeGesture.classifyZone(100f, 0));
        assertEquals(ScreenSwipeGesture.ZONE_NONE, ScreenSwipeGesture.classifyZone(100f, -200));
        assertEquals(ScreenSwipeGesture.ZONE_NONE, ScreenSwipeGesture.classifyZone(-1f, 900));
        assertEquals(ScreenSwipeGesture.ZONE_NONE, ScreenSwipeGesture.classifyZone(901f, 900));
    }

    @Test
    public void computesBrightnessUpDownAndClamps() {
        int height = 1000;
        float fullSpan = height * ScreenSwipeGesture.FULL_RANGE_HEIGHT_FRACTION;

        // 零位移保持不变
        assertEquals(0.50f, ScreenSwipeGesture.computeBrightness(0.50f, 0f, height), 0.0001f);
        // 上滑（deltaY > 0）增加亮度，满量程到达 1.0
        assertEquals(1.0f, ScreenSwipeGesture.computeBrightness(0.05f, fullSpan, height), 0.0001f);
        // 超过上界钳制到 1.0
        assertEquals(1.0f, ScreenSwipeGesture.computeBrightness(0.80f, fullSpan, height), 0.0001f);
        // 下滑（deltaY < 0）降低亮度，满量程到达 0.05
        assertEquals(0.05f, ScreenSwipeGesture.computeBrightness(1.0f, -fullSpan, height), 0.0001f);
        // 超过下界钳制到 0.05
        assertEquals(0.05f, ScreenSwipeGesture.computeBrightness(0.20f, -fullSpan, height), 0.0001f);
        // 半程上滑增加约一半量程
        assertEquals(0.525f, ScreenSwipeGesture.computeBrightness(0.05f, fullSpan * 0.5f, height), 0.001f);
    }

    @Test
    public void computesVolumeUpDownAndClamps() {
        int height = 1000;
        int maxVol = 15;
        float fullSpan = height * ScreenSwipeGesture.FULL_RANGE_HEIGHT_FRACTION;

        // 零位移保持不变
        assertEquals(7, ScreenSwipeGesture.computeVolume(7, maxVol, 0f, height));
        // 上滑（deltaY > 0）增大音量至最大
        assertEquals(15, ScreenSwipeGesture.computeVolume(0, maxVol, fullSpan, height));
        // 超过最大值钳制
        assertEquals(15, ScreenSwipeGesture.computeVolume(10, maxVol, fullSpan, height));
        // 下滑（deltaY < 0）减小音量至 0
        assertEquals(0, ScreenSwipeGesture.computeVolume(15, maxVol, -fullSpan, height));
        // 低于 0 钳制
        assertEquals(0, ScreenSwipeGesture.computeVolume(3, maxVol, -fullSpan, height));
        // 异常高度时保持起滑音量
        assertEquals(8, ScreenSwipeGesture.computeVolume(8, maxVol, 200f, 0));
    }
}
