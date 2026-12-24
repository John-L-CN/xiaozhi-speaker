package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** 系统 WebView 的登录页实现，封装页面设置、Cookie 开关与 URL scheme 跳转。 */
final class WebViewLoginPage implements LoginPage {

    interface Listener {
        void onPageFinished(String url);

        void onLoadError(String description);
    }

    private final Activity activity;
    private final Listener listener;
    private final WebView web;
    private boolean destroyed;

    @SuppressWarnings("deprecation")
    WebViewLoginPage(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        this.web = new WebView(activity);
        configure();
    }

    @SuppressWarnings("deprecation")
    private void configure() {
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setJavaScriptCanOpenWindowsAutomatically(true);
        ws.setSupportMultipleWindows(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        if (Build.VERSION.SDK_INT >= 21) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= 21) {
            cm.setAcceptThirdPartyCookies(web, true);
        }

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openExternalScheme(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (!destroyed) {
                    listener.onPageFinished(url);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (!destroyed && Build.VERSION.SDK_INT >= 23 && request != null
                        && request.isForMainFrame()) {
                    String desc = error != null ? String.valueOf(error.getDescription()) : "网络错误";
                    listener.onLoadError(desc);
                }
            }
        });
        web.setWebChromeClient(new WebChromeClient());
    }

    /** 仅 http/https 交给 WebView；抖音/SSO 等外部 scheme 尝试交给系统应用。 */
    private boolean openExternalScheme(String url) {
        if (url == null) {
            return false;
        }
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (scheme == null) {
            return false;
        }
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)
                || "about".equalsIgnoreCase(scheme)) {
            return false;
        }
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
        return true;
    }

    @Override
    public View view() {
        return web;
    }

    @Override
    public void loadUrl(String url) {
        if (!destroyed) {
            web.loadUrl(url);
        }
    }

    @Override
    public void reload() {
        if (!destroyed) {
            web.reload();
        }
    }

    @Override
    public void evaluateJavascript(String script, ValueCallback<String> callback) {
        if (!destroyed) {
            web.evaluateJavascript(script, callback);
        } else if (callback != null) {
            callback.onReceiveValue("");
        }
    }

    @Override
    public boolean canGoBack() {
        return !destroyed && web.canGoBack();
    }

    @Override
    public void goBack() {
        if (!destroyed) {
            web.goBack();
        }
    }

    @Override
    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        try {
            web.stopLoading();
            web.setWebViewClient(new WebViewClient());
            web.destroy();
        } catch (Throwable ignored) {
        }
    }

    /** 供旧版 WebView 提示读取 UA。 */
    WebView webView() {
        return web;
    }
}
