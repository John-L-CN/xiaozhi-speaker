package com.tangbao.speaker.service;

import org.junit.Test;
import static org.junit.Assert.*;

public class WakeEvidenceTest {
    private final WakeEvidence history = new WakeEvidence();

    private void add(int amplitude, int count) {
        short[] pcm = new short[320];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (i % 2 == 0 ? amplitude : -amplitude);
        for (int i = 0; i < count; i++) history.push(pcm, pcm.length);
    }

    @Test public void rejectsSilenceSteadyNoiseAndSingleImpulse() {
        add(0, 70);
        assertFalse(history.supportsHit(true));
        add(140, 70);
        add(12000, 1);
        assertFalse(history.supportsHit(true));
    }

    @Test public void weakChangingSignalExpiresAndResets() {
        add(3, 40);
        add(12, 10);
        assertTrue(history.supportsHit(false));
        add(3, 70);
        assertFalse(history.supportsHit(false));
        add(24, 9);
        history.clear();
        assertFalse(history.supportsHit(true));
    }

    @Test public void sensitiveAllowsLowerContrast() {
        add(100, 50);
        add(140, 15);
        assertTrue(history.supportsHit(true));
        assertFalse(history.supportsHit(false));
    }
}
