package com.tangbao.speaker.shizuku;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class PrivilegedPolicyTest {

    @Test
    public void fixedActionMappingsRejectUnknownActions() {
        assertEquals(4, PrivilegedPolicy.navKeycode("back"));
        assertEquals(3, PrivilegedPolicy.navKeycode("HOME"));
        assertEquals(187, PrivilegedPolicy.navKeycode("recents"));
        assertEquals(-1, PrivilegedPolicy.navKeycode("shell id"));

        assertEquals(85, PrivilegedPolicy.mediaKeycode("play_pause"));
        assertEquals(87, PrivilegedPolicy.mediaKeycode("next"));
        assertEquals(88, PrivilegedPolicy.mediaKeycode("prev"));
        assertEquals(-1, PrivilegedPolicy.mediaKeycode("26"));

        assertEquals(24, PrivilegedPolicy.volumeKeycode("volume_up"));
        assertEquals(25, PrivilegedPolicy.volumeKeycode("volume_down"));
        assertEquals(164, PrivilegedPolicy.volumeKeycode("volume_mute"));
        assertEquals(-1, PrivilegedPolicy.volumeKeycode("999"));

        assertTrue(PrivilegedPolicy.isPowerAction("sleep"));
        assertTrue(PrivilegedPolicy.isPowerAction("lock"));
        assertFalse(PrivilegedPolicy.isPowerAction("off"));
        assertFalse(PrivilegedPolicy.isPowerAction(null));
    }

    @Test
    public void genericKeyExecutorNeverAcceptsPowerOrSleepKeycodes() {
        assertTrue(PrivilegedPolicy.isKeycodeAllowedForService(4));
        assertTrue(PrivilegedPolicy.isKeycodeAllowedForService(187));
        assertFalse(PrivilegedPolicy.isKeycodeAllowedForService(26));
        assertFalse(PrivilegedPolicy.isKeycodeAllowedForService(223));
        assertFalse(PrivilegedPolicy.isKeycodeAllowedForService(0));
    }

    @Test
    public void packageAllowlistRejectsShellInjectionAndPartialNames() {
        assertFalse(PrivilegedPolicy.isValidPackageName("com.foo; id"));
        assertFalse(PrivilegedPolicy.isValidPackageName("com.foo && input keyevent 3"));
        assertFalse(PrivilegedPolicy.isValidPackageName("settings"));
        assertFalse(PrivilegedPolicy.isValidPackageName("1com.foo"));
        assertTrue(PrivilegedPolicy.isValidPackageName("com.android.settings"));

        String csv = PrivilegedPolicy.addPackageToCsv("", "com.android.settings");
        csv = PrivilegedPolicy.addPackageToCsv(csv, "com.android.settings");
        assertEquals("com.android.settings", csv);
        assertTrue(PrivilegedPolicy.isPackageAllowed("com.android.settings", csv));
        assertFalse(PrivilegedPolicy.isPackageAllowed("com.android", csv));
        assertFalse(PrivilegedPolicy.isPackageAllowed("com.android.settings.extra", csv));
        assertFalse(PrivilegedPolicy.isPackageAllowed("com.android.settings", ""));
    }

    @Test
    public void capabilityGateRequiresMasterCapabilityAndShizukuReady() {
        assertNotNull(PrivilegedPolicy.denyReason(false, true, true, "电源"));
        assertNotNull(PrivilegedPolicy.denyReason(true, false, true, "电源"));
        assertNotNull(PrivilegedPolicy.denyReason(true, true, false, "电源"));
        assertNull(PrivilegedPolicy.denyReason(true, true, true, "电源"));
    }
}
