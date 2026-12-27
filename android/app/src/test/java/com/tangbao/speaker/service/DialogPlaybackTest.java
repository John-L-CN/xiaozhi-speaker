package com.tangbao.speaker.service;

import org.junit.Test;
import static org.junit.Assert.*;

public class DialogPlaybackTest {
    @Test public void manualPauseNeverStartsMusic() {
        DialogPlayback d = new DialogPlayback();
        d.begin(1, false);
        d.begin(1, false);
        assertEquals(0.15f, d.gain(1), 0f);
        d.manualControl();
        assertFalse(d.finish(1, true));
        assertEquals(1f, d.gain(1), 0f);
    }

    @Test public void replacementTrackIsIndependent() {
        DialogPlayback d = new DialogPlayback();
        d.begin(1, false);
        assertEquals(1f, d.gain(2), 0f);
        assertFalse(d.finish(2, false));
        d.begin(2, true);
        assertFalse(d.finish(3, true));
    }

    @Test public void onlyVoicePausedBookResumesOnce() {
        DialogPlayback d = new DialogPlayback();
        d.begin(1, true);
        assertTrue(d.finish(1, true));
        assertFalse(d.finish(1, true));
        d.begin(1, true);
        d.manualControl();
        assertFalse(d.finish(1, true));
    }
}
