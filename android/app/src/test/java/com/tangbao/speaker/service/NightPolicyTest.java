package com.tangbao.speaker.service;

import org.junit.Test;
import static org.junit.Assert.*;

public class NightPolicyTest {
    @Test public void boundariesUseLocalHour() {
        assertFalse(NightPolicy.atHour(21));
        assertTrue(NightPolicy.atHour(22));
        assertTrue(NightPolicy.atHour(0));
        assertTrue(NightPolicy.atHour(6));
        assertFalse(NightPolicy.atHour(7));
    }

    @Test public void dimmingNeverRaisesBrightnessAndDayResetsGain() {
        assertEquals(0.1f, NightPolicy.brightness(0.1f, true), 0f);
        assertEquals(0.15f, NightPolicy.brightness(0.9f, true), 0f);
        assertEquals(0.9f, NightPolicy.brightness(0.9f, false), 0f);
        assertEquals(0.35f, NightPolicy.gain(true), 0f);
        assertEquals(1f, NightPolicy.gain(false), 0f);
    }
}
