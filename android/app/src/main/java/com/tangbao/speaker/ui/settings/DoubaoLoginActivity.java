package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toolbar;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.util.WebViewSupport;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 豆包网页版内置登录页（官方登录页 + 自动提取 Cookie）。
 *
 * <p>旧的原生扫码流程遇到 2046（account_flow=verify）二次认证时纯 HTTP 无法继续；
 * 这里直接加载官方 {@code www.doubao.com/login}，手机号验证码 / 扫码 / 抖音授权以及
 * 二次认证都在官方页面里完成，随后从 WebView CookieManager 汇总豆包登录 Cookie，
 * 通过 {@code doubao_tts_set_cookie} 写入与豆包语音、豆包网页 LLM 共用的凭据。
 */
public class DoubaoLoginActivity extends Activity {

    public static final String EXTRA_ACCOUNT_HINT = "accountHint";

    private static final String LOGIN_URL = "https://www.doubao.com/login";
    private static final String[] COOKIE_URLS = {
            "https://www.doubao.com/chat/",
            "https://www.doubao.com/",
            "https://www.doubao.com/login",
            "https://doubao.com/"
    };
    private static final String[] AUTH_KEYS = {
            "sessionid", "sessionid_ss", "sid_tt", "sid_guard", "uid_tt", "uid_tt_ss"
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private FrameLayout webHost;
    private WebView web;
    private LoginPage gecko;
    private TextView tip;
    private boolean done;
    private boolean saving;
    private String pendingCookie = "";
    private String failedCookie = "";

    /** GeckoView 内置扩展开关消息 → 主线程处理。 */
    private final GeckoLoginSupport.Listener geckoListener = new GeckoLoginSupport.Listener() {
        @Override
        public void onExtensionMessage(final String json) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    onGeckoMessage(json);
                }
            });
        }
    };

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            if (done || saving || web == null) {
                return;
            }
            String cookie = collectCookie();
            if (!hasLoginCookie(cookie)) {
                pendingCookie = "";
                ui.postDelayed(this, 1200);
                return;
            }
            if (cookie.equals(failedCookie)) {
                ui.postDelayed(this, 1500);
                return;
            }
            if (!cookie.equals(pendingCookie)) {
                pendingCookie = cookie;
                ui.postDelayed(this, 900);
                return;
            }
            saveCookie(cookie);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Theme.BG);

        Toolbar bar = new Toolbar(this, "登录豆包网页版");
        bar.action("刷新", new Runnable() {
            @Override
            public void run() {
                if (gecko != null) {
                    gecko.reload();
                } else if (web != null) {
                    web.reload();
                }
            }
        });
        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(52)));

        tip = Ui.text(this,
                "点页面右上角「登录」，用手机号验证码、扫码或抖音授权登录；遇到二次认证也在这里完成，登录成功后自动保存豆包凭据。",
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        tip.setLineSpacing(Ui.dp(3), 1f);
        tip.setPadding(Ui.dp(16), Ui.dp(8), Ui.dp(16), Ui.dp(8));
        root.addView(tip, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        webHost = new FrameLayout(this);
        root.addView(webHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        if (GeckoLoginSupport.useGecko(this)) {
            // 系统 WebView 过旧：使用内置 GeckoView 渲染官方登录页（不依赖系统 WebView）
            tip.setText("正在启动内置 GeckoView 内核（首次启动较慢，请稍候）…");
            GeckoLoginSupport.setListener(geckoListener);
            GeckoLoginSupport.createPage(this, new GeckoLoginSupport.ReadyCallback() {
                @Override
                public void onReady(LoginPage page) {
                    if (isFinishing() || isDestroyed()) {
                        page.destroy();
                        return;
                    }
                    gecko = page;
                    webHost.addView(page.view(), new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT));
                    tip.setText("当前系统 WebView 过旧，已启用内置 GeckoView 内核渲染官方登录页；登录成功后自动保存豆包凭据。");
                    page.loadUrl(LOGIN_URL);
                }

                @Override
                public void onError(String message) {
                    GeckoLoginSupport.clearListener(geckoListener);
                    tip.setText("内置浏览器内核启动失败（" + message + "），已回退系统 WebView。");
                    startSystemWebView();
                }
            });
        } else {
            startSystemWebView();
        }
    }

    /** 系统 WebView 路径（新设备默认；或是 Gecko 初始化失败后的回退）。 */
    @SuppressWarnings("deprecation")
    private void startSystemWebView() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        web = new WebView(this);
        webHost.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        configureWebView();
        String oldTip = WebViewSupport.oldWebViewTip(web);
        if (!oldTip.isEmpty()) {
            tip.setText(tip.getText() + "\n" + oldTip);
        }
        web.loadUrl(LOGIN_URL);
    }

    /** 内置 GeckoView 的扩展消息（豆包 Cookie 列表）→ 组装 Cookie 文本并保存。 */
    private void onGeckoMessage(String json) {
        if (done || saving || gecko == null) {
            return;
        }
        try {
            JSONObject o = new JSONObject(json);
            if (!"doubao_cookies".equals(o.optString("type", ""))) {
                return;
            }
            JSONArray arr = o.optJSONArray("cookies");
            if (arr == null) {
                return;
            }
            Map<String, String> jar = new TreeMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c == null) {
                    continue;
                }
                String k = c.optString("name", "").trim();
                String v = c.optString("value", "").trim();
                if (k.isEmpty() || v.isEmpty() || "null".equalsIgnoreCase(v)) {
                    continue;
                }
                jar.put(k, v);
            }
            if (jar.isEmpty()) {
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : jar.entrySet()) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            String cookie = sb.toString();
            if (hasLoginCookie(cookie) && !cookie.equals(failedCookie)) {
                saveCookie(cookie);
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void configureWebView() {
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
                ui.removeCallbacks(pollTick);
                ui.post(pollTick);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (Build.VERSION.SDK_INT >= 23 && request != null && request.isForMainFrame()) {
                    String desc = error != null ? String.valueOf(error.getDescription()) : "网络错误";
                    tip.setText("登录页加载失败：" + desc + "。可点右上角「刷新」重试，或在电脑浏览器登录后在 Web 后台粘贴 Cookie。");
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
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** 汇总 doubao.com 各入口 URL 下的 Cookie（含 HttpOnly），按 key 去重排序。 */
    private String collectCookie() {
        CookieManager cm = CookieManager.getInstance();
        Map<String, String> jar = new TreeMap<>();
        for (String url : COOKIE_URLS) {
            String raw = null;
            try {
                raw = cm.getCookie(url);
            } catch (Throwable ignored) {
            }
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            for (String part : raw.split(";")) {
                int eq = part.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = part.substring(0, eq).trim();
                String v = part.substring(eq + 1).trim();
                if (k.isEmpty() || v.isEmpty() || "null".equalsIgnoreCase(v)) {
                    continue;
                }
                jar.put(k, v);
            }
        }
        if (jar.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static boolean hasLoginCookie(String cookie) {
        if (cookie == null || cookie.isEmpty()) {
            return false;
        }
        for (String part : cookie.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = part.substring(0, eq).trim();
            for (String auth : AUTH_KEYS) {
                if (auth.equals(k)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void saveCookie(final String cookie) {
        if (saving || done) {
            return;
        }
        saving = true;
        tip.setTextColor(Theme.TEXT_DIM);
        tip.setText("登录成功，正在保存豆包登录态…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String hint = "";
                String err = "";
                try {
                    CoreBridge.get().ensureInit(getApplicationContext());
                    JSONObject req = new JSONObject();
                    req.put("cmd", "doubao_tts_set_cookie");
                    req.put("cookie", cookie);
                    String resp = CoreBridge.request(req.toString());
                    JSONObject o = new JSONObject(resp);
                    if (o.optBoolean("ok", false)) {
                        hint = o.optString("accountHint", "");
                    } else {
                        err = o.optString("msg", "保存失败");
                    }
                } catch (Throwable t) {
                    err = "保存异常：" + t.getClass().getSimpleName();
                }
                final String fHint = hint;
                final String fErr = err;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!fErr.isEmpty()) {
                            onSaveFailed(cookie, fErr);
                        } else {
                            onSaved(fHint);
                        }
                    }
                });
            }
        });
    }

    private void onSaved(String accountHint) {
        done = true;
        saving = false;
        ui.removeCallbacks(pollTick);
        Intent out = new Intent();
        out.putExtra(EXTRA_ACCOUNT_HINT, accountHint);
        setResult(RESULT_OK, out);

        // 成功提取 Cookie 后清掉 WebView 的登录态，下次打开仍是干净登录页，也能换账号。
        try {
            if (web != null) {
                web.evaluateJavascript(
                        "try{localStorage.clear();sessionStorage.clear();}catch(e){}",
                        new ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String value) {
                            }
                        });
            }
        } catch (Throwable ignored) {
        }
        try {
            CookieManager cm = CookieManager.getInstance();
            if (Build.VERSION.SDK_INT >= 21) {
                cm.removeAllCookies(null);
                cm.flush();
            } else {
                cm.removeAllCookie();
            }
        } catch (Throwable ignored) {
        }
        if (gecko != null) {
            // 清掉内置 GeckoView 的 Cookie / localStorage，下次打开仍是干净登录页
            GeckoLoginSupport.clearData();
            GeckoLoginSupport.clearListener(geckoListener);
        }
        finish();
    }

    private void onSaveFailed(String cookie, String msg) {
        saving = false;
        failedCookie = cookie;
        pendingCookie = "";
        tip.setTextColor(Theme.RED);
        tip.setText("保存失败：" + msg + "。可刷新后重新登录，或改用「粘贴 Cookie」");
        ui.removeCallbacks(pollTick);
        ui.postDelayed(pollTick, 1500);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!done) {
            ui.removeCallbacks(pollTick);
            ui.postDelayed(pollTick, 800);
        }
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(pollTick);
        super.onPause();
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
        bg.shutdownNow();
        GeckoLoginSupport.clearListener(geckoListener);
        if (gecko != null) {
            try {
                gecko.destroy();
            } catch (Throwable ignored) {
            }
            gecko = null;
        }
        if (web != null) {
            try {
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
