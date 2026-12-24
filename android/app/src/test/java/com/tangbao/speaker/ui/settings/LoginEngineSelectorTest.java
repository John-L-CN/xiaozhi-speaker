package com.tangbao.speaker.ui.settings;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.tangbao.speaker.ui.settings.LoginEngineSelector.Engine;

public class LoginEngineSelectorTest {

    @Test
    public void modernWebViewUsesWebView() {
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(34, "arm64-v8a", true, 120));
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(34, "arm64-v8a", false, 80));
    }

    @Test
    public void oldWebViewOnFullV7UsesGecko() {
        assertEquals(Engine.GECKO, LoginEngineSelector.select(21, "armeabi-v7a", true, 55));
        assertEquals(Engine.GECKO, LoginEngineSelector.select(30, "armeabi-v7a", true, 79));
    }

    @Test
    public void oldWebViewOnLiteStaysOnWebView() {
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(30, "armeabi-v7a", false, 55));
    }

    @Test
    public void oldWebViewOnUnsupportedAbiStaysOnWebView() {
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(30, "arm64-v8a", true, 55));
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(30, "x86", true, 55));
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(30, null, true, 55));
    }

    @Test
    public void oldWebViewOnApi19StaysOnWebView() {
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(19, "armeabi-v7a", true, 33));
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(20, "armeabi-v7a", true, 33));
    }

    @Test
    public void unknownWebViewVersionUsesWebView() {
        assertEquals(Engine.WEBVIEW, LoginEngineSelector.select(34, "arm64-v8a", true, 0));
    }
}
