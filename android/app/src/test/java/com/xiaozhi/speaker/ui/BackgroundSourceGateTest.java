package com.xiaozhi.speaker.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class BackgroundSourceGateTest {

    @Test
    public void changeWhilePausedStaysPendingUntilLoaded() {
        BackgroundSourceGate gate = new BackgroundSourceGate();
        assertTrue(gate.update("html|A"));
        gate.markLoaded();
        assertFalse(gate.needsReload());

        // 主页退到设置页期间配置变了，但还没加载新来源
        assertTrue(gate.update("video|B"));
        assertTrue(gate.needsReload());

        // 回到主页真正发起加载后才算生效
        gate.markLoaded();
        assertFalse(gate.needsReload());
    }

    @Test
    public void changeAndChangeBackWhilePausedNeedsNoReload() {
        BackgroundSourceGate gate = new BackgroundSourceGate();
        gate.update("html|A");
        gate.markLoaded();

        gate.update("video|B");
        assertTrue(gate.needsReload());
        assertFalse(gate.update("html|A"));
        assertFalse(gate.needsReload());
    }
}
