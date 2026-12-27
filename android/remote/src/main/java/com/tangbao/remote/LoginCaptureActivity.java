package com.tangbao.remote;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;
import com.tangbao.remote.ui.kit.Toolbar;
import com.tangbao.remote.ui.kit.Ui;

import java.util.Map;
import java.util.TreeMap;

/**
 * 系统 WebView 打开豆包 / DeepSeek 官方登录页，登录后自动提取 Cookie / userToken 返回。
 * 视觉与音箱本体的极简苹果风一致（Toolbar + 蓝色胶囊主按钮 + 圆角卡片容器）。
 */
public class LoginCaptureActivity extends Activity {

    public static final String EXTRA_KIND = "kind";
    public static final String EXTRA_CREDENTIAL = "credential";
    public static final String KIND_DOUBAO = "doubao";
    public static final String KIND_DEEPSEEK = "deepseek";

    private static final String DOUBAO_LOGIN_URL = "https://www.doubao.com/login";
    private static final String DEEPSEEK_LOGIN_URL = "https://chat.deepseek.com/sign_in";
    private static final String[] DOUBAO_COOKIE_URLS = {
            "https://www.doubao.com/chat/",
            "https://www.doubao.com/",
            "https://www.doubao.com/login",
            "https://doubao.com/"
    };
    private static final String TOKEN_JS =
            "(function(){try{"
                    + "var r=localStorage.getItem('userToken');if(!r)return '';"
                    + "try{var o=JSON.parse(r);"
                    + "if(o&&typeof o==='object'&&o.value)return String(o.value);"
                    + "if(typeof o==='string')return o;"
                    + "}catch(e){}"
                    + "return String(r);"
                    + "}catch(e){return '';}})()";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private Toolbar bar;
    private TextView tip;
    private String kind = KIND_DOUBAO;
    private String pageState = "";
    private boolean done;
    private boolean loadFailed;
    private long lastAutoRetryMs;
    private String candidateCookie = "";
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private boolean networkCallbackRegistered;

    private final Runnable networkRecoveryTick = new Runnable() {
        @Override
        public void run() {
            if (done || !loadFailed || web == null) return;
            long now = System.currentTimeMillis();
            if (!LoginPagePolicy.shouldAutoRetry(loadFailed, now, lastAutoRetryMs)) {
                ui.postDelayed(this, LoginPagePolicy.NETWORK_SETTLE_DELAY_MS);
                return;
            }
            lastAutoRetryMs = now;
            retryLoad();
        }
    };

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            if (done || web == null) return;
            if (KIND_DEEPSEEK.equals(kind)) {
                readDeepSeekToken(false);
            } else {
                pollDoubao(false);
            }
            ui.postDelayed(this, 1200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String k = getIntent().getStringExtra(EXTRA_KIND);
        if (KIND_DEEPSEEK.equals(k)) kind = KIND_DEEPSEEK;

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Theme.BG);

        bar = new Toolbar(this, KIND_DEEPSEEK.equals(kind) ? "登录 DeepSeek 取 Token" : "登录豆包取 Cookie");
        bar.action("清空换号", new Runnable() {
            @Override
            public void run() {
                clearLoginState();
                candidateCookie = "";
                Toast2.show(LoginCaptureActivity.this, "已清空登录态，请重新登录");
                loadStartUrl();
            }
        });
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(52)));

        tip = Ui.text(this,
                KIND_DEEPSEEK.equals(kind)
                        ? "在官方页用手机号验证码或密码登录，抓到 Token 后自动返回并推送给音箱。"
                        : "点页面里的「登录」完成手机号/扫码/抖音登录，抓到 Cookie 后自动返回并推送给音箱。",
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        tip.setLineSpacing(Ui.dp(3), 1f);
        Ui.pad(tip, Theme.PAGE_PAD, Ui.dp(10), Theme.PAGE_PAD, Ui.dp(10));
        root.addView(tip);

        // 主操作行：「重试加载」保留会话仅刷新页面 + 「我已完成登录，立即读取」蓝色胶囊
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView retryBtn = Ui.text(this, "重试加载", Theme.T_BODY, Theme.TEXT, Theme.medium());
        retryBtn.setGravity(Gravity.CENTER);
        retryBtn.setPadding(0, Ui.dp(13), 0, Ui.dp(13));
        Ui.pressable(retryBtn, 14, Theme.CARD, Theme.mix(Theme.CARD, 0xFF000000, 0.08f));
        Ui.clickable(retryBtn, new Runnable() {
            @Override
            public void run() {
                retryLoad();
            }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.3f);
        rlp.rightMargin = Ui.dp(10);
        btnRow.addView(retryBtn, rlp);

        TextView manualBtn = Ui.text(this, "我已完成登录，立即读取", Theme.T_BODY, 0xFFFFFFFF, Theme.medium());
        manualBtn.setGravity(Gravity.CENTER);
        manualBtn.setPadding(0, Ui.dp(13), 0, Ui.dp(13));
        Ui.pressable(manualBtn, 14, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
        Ui.clickable(manualBtn, new Runnable() {
            @Override
            public void run() {
                if (KIND_DEEPSEEK.equals(kind)) {
                    readDeepSeekToken(true);
                } else {
                    pollDoubao(true);
                }
            }
        });
        btnRow.addView(manualBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f));

        LinearLayout.LayoutParams blp = Ui.llp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = Ui.dp(Theme.PAGE_PAD);
        blp.rightMargin = Ui.dp(Theme.PAGE_PAD);
        blp.bottomMargin = Ui.dp(12);
        root.addView(btnRow, blp);

        FrameLayout webCard = new FrameLayout(this);
        webCard.setBackground(Ui.round(Theme.CARD, Theme.R_CARD));
        webCard.setClipToOutline(true);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        wlp.leftMargin = Ui.dp(Theme.PAGE_PAD);
        wlp.rightMargin = Ui.dp(Theme.PAGE_PAD);
        wlp.bottomMargin = Ui.dp(12);
        root.addView(webCard, wlp);

        setContentView(root);
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        initWebView(webCard);
        // 保留上次 WebView 登录态：Cookie 落盘持久化，localStorage(userToken) 不清空；只有用户主动点「清空换号」才清当前平台。
        if (savedInstanceState == null) {
            try {
                CookieManager.getInstance().flush();
            } catch (Throwable ignored) {
            }
            tip.setText(LoginPagePolicy.loadingTip(KIND_DEEPSEEK.equals(kind))
                    + "（若上次登录仍有效会自动读取返回；换号点右上角「清空换号」）");
        }
        loadStartUrl();
    }

    private void initWebView(FrameLayout parent) {
        WebView.setWebContentsDebuggingEnabled(true);
        web = new WebView(this);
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
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                Uri uri = Uri.parse(url);
                String scheme = uri.getScheme();
                if (scheme == null || "http".equalsIgnoreCase(scheme)
                        || "https".equalsIgnoreCase(scheme) || "about".equalsIgnoreCase(scheme)) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException | SecurityException ignored) {
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (loadFailed) loadFailed = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (done) return;
                if (loadFailed || LoginPagePolicy.isErrorPageUrl(url)) {
                    loadFailed = true;
                    return;
                }
                pageState = "已加载：" + url + "（" + view.getTitle() + "）";
                tip.setText(LoginPagePolicy.loadedTip(KIND_DEEPSEEK.equals(kind), url, view.getTitle()));
                if (KIND_DEEPSEEK.equals(kind)) {
                    readDeepSeekToken(false);
                } else {
                    pollDoubao(false);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (Build.VERSION.SDK_INT >= 23 && request != null && !request.isForMainFrame()) return;
                loadFailed = true;
                String desc = error != null ? String.valueOf(error.getDescription()) : "网络错误";
                pageState = "加载异常：" + desc;
                tip.setText(LoginPagePolicy.errorTip(KIND_DEEPSEEK.equals(kind), desc));
            }
        });
        web.setWebChromeClient(new WebChromeClient());
        parent.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String k = intent != null ? intent.getStringExtra(EXTRA_KIND) : null;
        if (done || k == null || k.equals(kind)) return;
        if (!KIND_DEEPSEEK.equals(k) && !KIND_DOUBAO.equals(k)) return;
        kind = k;
        bar.title(KIND_DEEPSEEK.equals(kind) ? "登录 DeepSeek 取 Token" : "登录豆包取 Cookie");
        candidateCookie = "";
        try {
            CookieManager.getInstance().flush();
        } catch (Throwable ignored) {
        }
        loadStartUrl();
    }

    private void loadStartUrl() {
        if (web != null) {
            tip.setText(LoginPagePolicy.loadingTip(KIND_DEEPSEEK.equals(kind)));
            web.loadUrl(KIND_DEEPSEEK.equals(kind) ? DEEPSEEK_LOGIN_URL : DOUBAO_LOGIN_URL);
        }
    }

    private void retryLoad() {
        if (done || web == null) return;
        loadFailed = false;
        web.stopLoading();
        loadStartUrl();
    }

    private void scheduleNetworkRecoveryRetry() {
        ui.removeCallbacks(networkRecoveryTick);
        if (!loadFailed) return;
        ui.postDelayed(networkRecoveryTick, LoginPagePolicy.NETWORK_SETTLE_DELAY_MS);
    }

    private String collectDoubaoCookie() {
        CookieManager cm = CookieManager.getInstance();
        Map<String, String> jar = new TreeMap<>();
        for (String u : DOUBAO_COOKIE_URLS) {
            try {
                CredentialParser.mergeCookieJar(jar, cm.getCookie(u));
            } catch (Throwable ignored) {
            }
        }
        String curUrl = web != null ? web.getUrl() : null;
        if (curUrl != null && curUrl.contains("doubao.com")) {
            try {
                CredentialParser.mergeCookieJar(jar, cm.getCookie(curUrl));
            } catch (Throwable ignored) {
            }
        }
        return CredentialParser.formatCookieJar(jar);
    }

    private void pollDoubao(boolean immediate) {
        if (done) return;
        String cookie = collectDoubaoCookie();
        if (!CredentialParser.hasDoubaoAuthCookie(cookie)) {
            candidateCookie = "";
            return;
        }
        if (immediate || cookie.equals(candidateCookie)) {
            finishWithCredential(cookie);
        } else {
            candidateCookie = cookie;
        }
    }

    private void readDeepSeekToken(final boolean immediate) {
        if (done || web == null) return;
        web.evaluateJavascript(TOKEN_JS, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if (done) return;
                String token = CredentialParser.parseDeepSeekToken(value);
                if (!token.isEmpty()) {
                    finishWithCredential(token);
                } else if (immediate) {
                    Toast2.show(LoginCaptureActivity.this, "还没读到 userToken，请确认页面已完成登录");
                }
            }
        });
    }

    private void finishWithCredential(String credential) {
        if (done) return;
        done = true;
        ui.removeCallbacks(pollTick);
        Intent out = new Intent();
        out.putExtra(EXTRA_KIND, kind);
        out.putExtra(EXTRA_CREDENTIAL, credential);
        setResult(RESULT_OK, out);
        try {
            // 抓到凭据后保留并落盘 WebView Cookie / localStorage，下次打开可直接复用登录态。
            CookieManager.getInstance().flush();
        } catch (Throwable ignored) {
        }
        if (KIND_DEEPSEEK.equals(kind)) {
            RemoteSession.setCapturedToken(this, CredentialParser.parseDeepSeekToken(credential));
        } else {
            RemoteSession.setCapturedCookie(this, CredentialParser.extractDoubaoCookie(credential));
        }
        finish();
    }

    /** 只清除当前 kind 对应平台的 Cookie/Token，不影响另一个平台已保存的登录态。 */
    private void clearLoginState() {
        candidateCookie = "";
        try {
            CookieManager cm = CookieManager.getInstance();
            String[] urls = KIND_DEEPSEEK.equals(kind)
                    ? new String[]{"https://chat.deepseek.com/", "https://www.deepseek.com/"}
                    : DOUBAO_COOKIE_URLS;
            for (String u : urls) {
                String c = cm.getCookie(u);
                for (String h : CredentialParser.expiredCookieHeaders(c)) {
                    cm.setCookie(u, h);
                }
            }
            if (KIND_DEEPSEEK.equals(kind) && web != null) {
                web.evaluateJavascript("try{localStorage.removeItem('userToken');}catch(e){}", null);
            }
            cm.flush();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerNetworkCallback();
        if (loadFailed) scheduleNetworkRecoveryRetry();
        ui.removeCallbacks(pollTick);
        ui.postDelayed(pollTick, 1500);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(pollTick);
        ui.removeCallbacks(networkRecoveryTick);
        unregisterNetworkCallback();
        super.onPause();
    }

    private void registerNetworkCallback() {
        if (networkCallbackRegistered || connectivityManager == null) return;
        if (networkCallback == null) {
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    scheduleNetworkRecoveryRetry();
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                    if (capabilities != null
                            && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        scheduleNetworkRecoveryRetry();
                    }
                }

                @Override
                public void onBlockedStatusChanged(Network network, boolean blocked) {
                    if (!blocked) scheduleNetworkRecoveryRetry();
                }
            };
        }
        try {
            connectivityManager.registerNetworkCallback(
                    new android.net.NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .build(), networkCallback, ui);
            networkCallbackRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    private void unregisterNetworkCallback() {
        if (!networkCallbackRegistered || connectivityManager == null) return;
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback);
        } catch (Throwable ignored) {
        }
        networkCallbackRegistered = false;
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(pollTick);
        ui.removeCallbacks(networkRecoveryTick);
        unregisterNetworkCallback();
        if (web != null) {
            try {
                ViewGroup p = (ViewGroup) web.getParent();
                if (p != null) p.removeView(web);
                web.stopLoading();
                web.setWebViewClient(new WebViewClient());
                web.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
        }
        super.onDestroy();
    }
}
