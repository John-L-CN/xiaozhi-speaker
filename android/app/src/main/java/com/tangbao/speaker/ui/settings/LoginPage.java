package com.tangbao.speaker.ui.settings;

import android.view.View;

/**
 * 登录页内嵌浏览器的最小接口。
 *
 * <p>系统 WebView 路径保持原有 {@code android.webkit.WebView} 实现；老设备（系统 WebView
 * 过旧）走 {@link GeckoLoginPage}，内置 Mozilla GeckoView 内核渲染官方登录页。
 */
public interface LoginPage {

    View view();

    void loadUrl(String url);

    void reload();

    void destroy();
}
