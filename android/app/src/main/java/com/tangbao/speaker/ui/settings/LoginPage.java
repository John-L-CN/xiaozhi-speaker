package com.tangbao.speaker.ui.settings;

import android.view.View;
import android.webkit.ValueCallback;
/**
 * 登录页内置浏览器的最小接口。
 *
 * <p>系统 WebView 与内置 GeckoView 都实现该接口；登录凭据的读取仍由各引擎自己的
 * 通道完成（WebView 用 CookieManager / evaluateJavascript，GeckoView 用内置扩展消息）。
 */
public interface LoginPage {

    View view();

    void loadUrl(String url);

    void reload();

    void destroy();

    /** 在页面上下文执行脚本；GeckoView 路径可空实现，以扩展回传凭据为准。 */
    void evaluateJavascript(String script, ValueCallback<String> callback);

    boolean canGoBack();

    void goBack();
}
