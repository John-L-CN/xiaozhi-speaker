package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.view.View;
import android.webkit.ValueCallback;

import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;

/**
 * 基于 GeckoView（内置 Firefox 内核）的登录页浏览器。
 *
 * <p>只在系统 WebView 过旧（Chromium &lt; 80）的 armeabi-v7a 设备上使用，
 * 不依赖系统 WebView 就能渲染豆包 / DeepSeek 的官方登录页。
 * 登录态的读取由内置 WebExtension 完成（见 assets/geckologin 与 {@link GeckoLoginSupport}）。
 */
final class GeckoLoginPage implements LoginPage {

    /** 以现代 Chrome Android UA 访问，避免官网把 GeckoView 当成旧浏览器。 */
    private static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/119.0.0.0 Mobile Safari/537.36";

    private final GeckoView view;
    private final GeckoSession session;
    private boolean destroyed;

    GeckoLoginPage(Activity activity, GeckoRuntime runtime) {
        GeckoSessionSettings settings = new GeckoSessionSettings.Builder()
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
                .userAgentOverride(MOBILE_UA)
                .allowJavascript(true)
                .useTrackingProtection(false)
                .build();
        session = new GeckoSession(settings);
        session.open(runtime);
        view = new GeckoView(activity);
        view.setBackgroundColor(0xFFFFFFFF);
        view.setSession(session);
    }

    @Override
    public View view() {
        return view;
    }

    @Override
    public void loadUrl(String url) {
        if (!destroyed) {
            session.loadUri(url);
        }
    }

    @Override
    public void reload() {
        if (!destroyed) {
            session.reload();
        }
    }

    @Override
    public void evaluateJavascript(String script, ValueCallback<String> callback) {
        // 登录凭据由内置 WebExtension 回传；这里不做页面脚本注入。
        if (callback != null) {
            callback.onReceiveValue("");
        }
    }

    @Override
    public boolean canGoBack() {
        return false;
    }

    @Override
    public void goBack() {
        // GeckoView 登录页当前不接管系统返回键的站内后退。
    }

    @Override
    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        try {
            view.releaseSession();
        } catch (Throwable ignored) {
        }
        try {
            session.close();
        } catch (Throwable ignored) {
        }
    }
}
