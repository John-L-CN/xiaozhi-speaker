package com.tangbao.remote;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toolbar;
import com.tangbao.remote.ui.kit.Ui;

/** 全屏网页后台兜底：WebView 占满工具栏以下全部区域，并自动同步遥控器深浅色主题。 */
public class RemoteWebActivity extends Activity {

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);

        String host = getIntent().getStringExtra(RemoteBaseActivity.EXTRA_HOST);
        int port = getIntent().getIntExtra(RemoteBaseActivity.EXTRA_PORT, RemoteSession.targetPort(this));
        if (host == null || host.isEmpty()) host = RemoteSession.targetHost(this);
        final String url = "http://" + host + ":" + port + "/";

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
        CookieManager.getInstance().setAcceptCookie(true);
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
        web.setWebChromeClient(new WebChromeClient());
        wrap.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(wrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        web.loadUrl(url);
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
        if (web != null) {
            try {
                ((ViewGroup) web.getParent()).removeView(web);
                web.destroy();
            } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }
}
