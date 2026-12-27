package com.tangbao.speaker.shizuku;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ShizukuPolicyTest {

    private static ShizukuPolicy.Facts baseReady() {
        ShizukuPolicy.Facts f = new ShizukuPolicy.Facts();
        f.enabled = true;
        f.sdkInt = 35;
        f.binderAlive = true;
        f.preV11 = false;
        f.permissionGranted = true;
        f.uid = 2000;
        f.apiVersion = 13;
        return f;
    }

    @Test
    public void disabledByDefaultNeverUsableEvenWhenGranted() {
        ShizukuPolicy.Facts f = baseReady();
        f.enabled = false;
        ShizukuPolicy.Result r = ShizukuPolicy.evaluate(f);
        assertEquals(ShizukuPolicy.OFF, r.code);
        assertFalse(r.usable);
        assertFalse(r.canRequestPermission);
        assertEquals("adb", r.privilege);
        assertTrue(r.label.contains("默认"));
    }

    @Test
    public void serviceUnavailableDoesNotAllowRequestOrUse() {
        ShizukuPolicy.Facts f = baseReady();
        f.binderAlive = false;
        f.permissionGranted = false;
        ShizukuPolicy.Result r = ShizukuPolicy.evaluate(f);
        assertEquals(ShizukuPolicy.SERVICE_UNAVAILABLE, r.code);
        assertFalse(r.serviceAvailable);
        assertFalse(r.canRequestPermission);
        assertFalse(r.usable);
        assertFalse(r.canOpenRevoke);
        assertTrue(r.detail.contains("启动 Shizuku"));
    }

    @Test
    public void oldSdkAndPreV11AreUnsupported() {
        ShizukuPolicy.Facts sdk23 = baseReady();
        sdk23.sdkInt = 23;
        ShizukuPolicy.Result r1 = ShizukuPolicy.evaluate(sdk23);
        assertEquals(ShizukuPolicy.UNSUPPORTED_SDK, r1.code);
        assertFalse(r1.usable);

        ShizukuPolicy.Facts preV11 = baseReady();
        preV11.preV11 = true;
        preV11.permissionGranted = false;
        ShizukuPolicy.Result r2 = ShizukuPolicy.evaluate(preV11);
        assertEquals(ShizukuPolicy.UNSUPPORTED_PRE_V11, r2.code);
        assertFalse(r2.usable);
        assertFalse(r2.canRequestPermission);
    }

    @Test
    public void firstRequestAndRevokedOrDeniedStatesAreDistinct() {
        ShizukuPolicy.Facts neverAsked = baseReady();
        neverAsked.permissionGranted = false;
        neverAsked.shouldShowRationale = false;
        neverAsked.requestedOnce = false;
        ShizukuPolicy.Result r1 = ShizukuPolicy.evaluate(neverAsked);
        assertEquals(ShizukuPolicy.NEED_PERMISSION, r1.code);
        assertTrue(r1.canRequestPermission);

        ShizukuPolicy.Facts firstDeny = baseReady();
        firstDeny.permissionGranted = false;
        firstDeny.shouldShowRationale = true;
        firstDeny.requestedOnce = true;
        ShizukuPolicy.Result r2 = ShizukuPolicy.evaluate(firstDeny);
        assertEquals(ShizukuPolicy.NEED_PERMISSION, r2.code);
        assertTrue(r2.canRequestPermission);

        ShizukuPolicy.Facts dontAskAgain = baseReady();
        dontAskAgain.permissionGranted = false;
        dontAskAgain.shouldShowRationale = false;
        dontAskAgain.requestedOnce = true;
        ShizukuPolicy.Result r3 = ShizukuPolicy.evaluate(dontAskAgain);
        assertEquals(ShizukuPolicy.PERMISSION_DENIED, r3.code);
        assertTrue(r3.canRequestPermission);
        assertTrue(r3.canOpenRevoke);
        assertFalse(r3.usable);
    }

    @Test
    public void rootAndOtherUidLabelsAreExplicit() {
        ShizukuPolicy.Facts root = baseReady();
        root.uid = 0;
        ShizukuPolicy.Result rRoot = ShizukuPolicy.evaluate(root);
        assertEquals("root", rRoot.privilege);
        assertTrue(rRoot.identityLabel.contains("UID 0"));
        assertTrue(rRoot.usable);

        ShizukuPolicy.Facts other = baseReady();
        other.uid = 10123;
        ShizukuPolicy.Result rOther = ShizukuPolicy.evaluate(other);
        assertEquals("app", rOther.privilege);
        assertEquals("UID 10123", rOther.identityLabel);
    }
}
