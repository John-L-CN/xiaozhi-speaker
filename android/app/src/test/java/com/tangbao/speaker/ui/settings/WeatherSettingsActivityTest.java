package com.tangbao.speaker.ui.settings;

import org.junit.Test;

import static com.tangbao.speaker.ui.settings.WeatherSettingsActivity.usableFix;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WeatherSettingsActivityTest {
    @Test
    public void acceptsRecentCityLevelFixesAndRejectsStaleOrInvalidCoordinates() {
        assertTrue(usableFix(37.65, 120.52, 25, 500));
        assertTrue(usableFix(37.65, 120.52, 10000, 120000));
        assertFalse(usableFix(37.65, 120.52, 25, 120001));
        assertFalse(usableFix(37.65, 120.52, 25, -6000));
        assertFalse(usableFix(37.65, 120.52, 10001, 100));
        assertFalse(usableFix(37.65, 120.52, 0, 100));
        assertFalse(usableFix(0, 0, 10, 100));
        assertFalse(usableFix(Double.NaN, 120.52, 10, 100));
        assertFalse(usableFix(37.65, 181, 10, 100));
    }
}
