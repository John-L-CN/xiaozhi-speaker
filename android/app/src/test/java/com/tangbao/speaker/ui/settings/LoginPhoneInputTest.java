package com.tangbao.speaker.ui.settings;

import static org.junit.Assert.assertArrayEquals;

import org.junit.Test;

public class LoginPhoneInputTest {

    @Test
    public void parsesPlainMainlandNumber() {
        assertArrayEquals(new String[]{"+86", "16634258988"},
                LoginPhoneInput.parse("16634258988"));
        assertArrayEquals(new String[]{"+86", "16634258988"},
                LoginPhoneInput.parse(" 166-3425-8988 "));
    }

    @Test
    public void parsesMainlandNumberWithPrefix() {
        assertArrayEquals(new String[]{"+86", "16634258988"},
                LoginPhoneInput.parse("+86 16634258988"));
        assertArrayEquals(new String[]{"+86", "16634258988"},
                LoginPhoneInput.parse("+8616634258988"));
        assertArrayEquals(new String[]{"+86", "16634258988"},
                LoginPhoneInput.parse("+86-166-3425-8988"));
    }

    @Test
    public void parsesInternationalNumberWithSpace() {
        assertArrayEquals(new String[]{"+1", "4155552671"},
                LoginPhoneInput.parse("+1 4155552671"));
    }

    @Test
    public void handlesEmptyInput() {
        assertArrayEquals(new String[]{"+86", ""}, LoginPhoneInput.parse(""));
        assertArrayEquals(new String[]{"+86", ""}, LoginPhoneInput.parse(null));
    }
}
