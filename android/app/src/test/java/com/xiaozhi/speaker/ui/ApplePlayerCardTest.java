package com.xiaozhi.speaker.ui;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** {@link ApplePlayerCard} 时间格式化单元测试。 */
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
}
