package com.tangbao.speaker.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

/** {@link WebViewSupport} 对 WebView UA 的 Chromium 版本解析与过旧提示单测。 */
public class WebViewSupportTest {

    private static final String OLD_UA = "Mozilla/5.0 (Linux; Android 7.0; LGT31 Build/NRD90U; wv) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/55.0.2883.91 Mobile Safari/537.36";
    private static final String NEW_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.6045.193 Mobile Safari/537.36";

    @Test
    public void parsesChromiumMajorVersion() {
        assertEquals(55, WebViewSupport.chromiumMajor(OLD_UA));
        assertEquals(119, WebViewSupport.chromiumMajor(NEW_UA));
        assertEquals(0, WebViewSupport.chromiumMajor((String) null));
        assertEquals(0, WebViewSupport.chromiumMajor("Mozilla/5.0 no chromium token"));
    }

    @Test
    public void warnsOnlyOnOldWebView() {
        String oldTip = WebViewSupport.oldWebViewTip(55);
        assertTrue(oldTip.contains("Chromium 55"));
        assertTrue(WebViewSupport.oldWebViewTip(79).length() > 0);
        assertEquals("", WebViewSupport.oldWebViewTip(80));
        assertEquals("", WebViewSupport.oldWebViewTip(119));
        // 无法解析版本时不误报
        assertEquals("", WebViewSupport.oldWebViewTip(0));
    }
}
