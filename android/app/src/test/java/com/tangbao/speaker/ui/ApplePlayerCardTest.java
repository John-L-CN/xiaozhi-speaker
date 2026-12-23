package com.tangbao.speaker.ui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@link ApplePlayerCard} 时间格式化与窄栏按钮自适应缩放单元测试。 */
public class ApplePlayerCardTest {

    @Test
    public void formatsMillisecondsAsPlayerTimestamps() {
        assertEquals("00:00", ApplePlayerCard.formatTime(-500));
        assertEquals("00:00", ApplePlayerCard.formatTime(0));
        assertEquals("00:09", ApplePlayerCard.formatTime(9_200));
        assertEquals("01:05", ApplePlayerCard.formatTime(65_000));
        assertEquals("12:34", ApplePlayerCard.formatTime(754_000));
        assertEquals("1:01:01", ApplePlayerCard.formatTime(3_661_000));
    }

    @Test
    public void scaledControlsNeverExceedNarrowWidth() {
        int[] desiredSizes = {34, 36, 38, 46, 38, 36};
        int[] desiredGaps = {8, 8, 12, 12, 8};
        for (int availW : new int[]{140, 180, 220, 250, 320}) {
            int[] packed = ApplePlayerCard.computeScaledSizes(availW, desiredSizes, desiredGaps);
            int sum = 0;
            for (int v : packed) {
                assertTrue(v > 0);
                sum += v;
            }
            assertTrue("availW=" + availW + " got sum=" + sum, sum <= availW);
        }
    }
}
