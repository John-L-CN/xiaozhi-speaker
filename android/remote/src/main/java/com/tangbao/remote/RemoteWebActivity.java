package com.tangbao.remote;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toolbar;
import com.tangbao.remote.ui.kit.Ui;

/** 全屏网页后台兜底：WebView 占满工具栏以下全部区域，自动同步主题、后台会话与文件上传。 */
public class RemoteWebActivity extends Activity {

    private static final int REQ_FILE_CHOOSER = 4201;

    private WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);

        String host = getIntent().getStringExtra(RemoteBaseActivity.EXTRA_HOST);
        int port = getIntent().getIntExtra(RemoteBaseActivity.EXTRA_PORT, RemoteSession.targetPort(this));
        if (host == null || host.isEmpty()) host = RemoteSession.targetHost(this);
        String pin = getIntent().getStringExtra(RemoteBaseActivity.EXTRA_PIN);
        if (pin == null) pin = RemoteSession.targetPin(this);
        final String finalHost = host;
        final int finalPort = port;
        final String origin = "http://" + host + ":" + port;
        final String url = origin + "/";
        final String finalPin = pin == null ? "" : pin;

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Theme.BG);
        Toolbar bar = new Toolbar(this, "音箱网页后台");
        bar.action("刷新", new Runnable() {
            @Override
            public void run() {
                if (web != null) {
                    applyThemeJs();
                    web.reload();
                }
            }
        });
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(52)));

        FrameLayout wrap = new FrameLayout(this);
        web = new WebView(this);
        WebView.setWebContentsDebuggingEnabled(true);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url1) {
                super.onPageFinished(view, url1);
                applyThemeJs();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String u) {
                if (u != null && (u.startsWith("http://") || u.startsWith("https://"))) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u))); } catch (Throwable ignored) {}
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams fileChooserParams) {
                clearFileCallback();
                fileCallback = callback;
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(pick, "选择音源或配置文件（.js / .json）"),
                            REQ_FILE_CHOOSER);
                    return true;
                } catch (Throwable t) {
                    clearFileCallback();
                    return false;
                }
            }
        });
        wrap.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(wrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        if (finalPin.isEmpty()) {
            web.loadUrl(url);
        } else {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String cookie = new LanSpeakerApi(finalHost, finalPort, finalPin)
                            .loginForSessionCookie();
                    if (!cookie.isEmpty()) {
                        try {
                            cm.setCookie(origin, cookie);
                            cm.flush();
                        } catch (Throwable ignored) {}
                    }
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (web != null && !isFinishing() && !isDestroyed()) web.loadUrl(url);
                        }
                    });
                }
            }, "web-pin-login").start();
        }
    }

    private void clearFileCallback() {
        if (fileCallback != null) {
            try { fileCallback.onReceiveValue(null); } catch (Throwable ignored) {}
            fileCallback = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            ValueCallback<Uri[]> cb = fileCallback;
            fileCallback = null;
            if (cb != null) {
                Uri[] result = resultCode == RESULT_OK
                        ? WebChromeClient.FileChooserParams.parseResult(resultCode, data) : null;
                cb.onReceiveValue(result);
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void applyThemeJs() {
        if (web == null) return;
        String theme = Theme.isDark() ? "dark" : "light";
        String js = "(function(){try{localStorage.setItem('tangbao_web_theme','" + theme
                + "');document.documentElement.setAttribute('data-theme','" + theme + "');}catch(e){}})()";
        web.evaluateJavascript(js, null);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        clearFileCallback();
        if (web != null) {
            try {
                ((ViewGroup) web.getParent()).removeView(web);
                web.destroy();
            } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }
}
