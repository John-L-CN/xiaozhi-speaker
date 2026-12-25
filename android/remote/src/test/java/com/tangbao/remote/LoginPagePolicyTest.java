package com.tangbao.remote;

import org.junit.Test;

import static org.junit.Assert.*;

public class LoginPagePolicyTest {

    @Test
    public void detectsChromiumErrorPages() {
        assertTrue(LoginPagePolicy.isErrorPageUrl("chrome-error://chromewebdata/"));
        assertTrue(LoginPagePolicy.isErrorPageUrl("CHROME-ERROR://chromewebdata"));
        assertFalse(LoginPagePolicy.isErrorPageUrl("https://www.doubao.com/login"));
        assertFalse(LoginPagePolicy.isErrorPageUrl(null));
    }

    @Test
    public void errorTipKeepsDescriptionAndExplainsOfflineState() {
        String offline = LoginPagePolicy.errorTip(false, "net::ERR_INTERNET_DISCONNECTED");
        assertTrue(offline.contains("net::ERR_INTERNET_DISCONNECTED"));
        assertTrue(offline.contains("重试加载"));
        assertTrue(offline.contains("省电"));
        assertFalse(offline.contains("下拉刷新"));

        String generic = LoginPagePolicy.errorTip(true, "net::ERR_SSL_PROTOCOL_ERROR");
        assertTrue(generic.contains("net::ERR_SSL_PROTOCOL_ERROR"));
        assertTrue(generic.contains("重试加载"));

        assertTrue(LoginPagePolicy.errorTip(true, null).contains("网络异常"));
    }

    @Test
    public void loadedTipDoesNotKeepOldErrorLine() {
        String loaded = LoginPagePolicy.loadedTip(false, "https://www.doubao.com/chat/", "豆包");
        assertFalse(loaded.contains("登录页加载异常"));
        assertTrue(loaded.startsWith(LoginPagePolicy.baseTip(false)));
        assertTrue(loaded.contains("已加载：https://www.doubao.com/chat/（豆包）"));
    }

    @Test
    public void autoRetryOnlyWhenFailedAndThrottled() {
        assertFalse(LoginPagePolicy.shouldAutoRetry(false, 100000L, 0L));
        assertTrue(LoginPagePolicy.shouldAutoRetry(true, 100000L, 0L));
        long now = 100000L;
        assertFalse(LoginPagePolicy.shouldAutoRetry(true, now, now - 1000L));
        assertTrue(LoginPagePolicy.shouldAutoRetry(true, now, now - LoginPagePolicy.MIN_AUTO_RETRY_INTERVAL_MS));
    }
}
