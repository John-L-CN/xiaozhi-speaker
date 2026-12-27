package com.tangbao.speaker.data;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class PrefsListenerCountTest {

    @Test
    public void addAndRemoveListenerAreIdempotentAndCounted() {
        Prefs.Listener a = cfg -> { };
        Prefs.Listener b = cfg -> { };
        int base = Prefs.listenerCount();
        Prefs.addListener(a);
        Prefs.addListener(a);
        Prefs.addListener(b);
        assertEquals(base + 2, Prefs.listenerCount());
        Prefs.removeListener(a);
        Prefs.removeListener(a);
        assertEquals(base + 1, Prefs.listenerCount());
        Prefs.removeListener(b);
        assertEquals(base, Prefs.listenerCount());
    }
}
