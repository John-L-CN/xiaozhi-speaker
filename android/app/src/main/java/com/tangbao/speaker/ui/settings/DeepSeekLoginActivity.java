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

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toolbar;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.util.WebViewSupport;

import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * DeepSeek 网页版内置登录页。
 *
 * <p>直接加载官方 {@code chat.deepseek.com/sign_in}，用户在官方页面完成手机号验证码 /
 * 密码 / 扫码登录后，本 Activity 从同源 {@code localStorage.userToken} 读出 Token，
 * 自动写入 {@code llm.apiKey} 并切到 {@code deepseek_web}。
 *
 * <p>不自行实现 DeepSeek 的短信或验证码接口：官方登录依赖页面脚本与风控挑战，
 * 直接复用官方登录页更稳定，也把普通用户的操作降为「登录一次」。</p>
 */
public class DeepSeekLoginActivity extends Activity {

    public static final String EXTRA_TOKEN = "token";

    private static final String SIGN_IN_URL = "https://chat.deepseek.com/sign_in";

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
    private FrameLayout webHost;
    private WebView web;
    private LoginPage gecko;
    private TextView tip;
    private boolean done;

    /** GeckoView 内置扩展消息（DeepSeek Token）→ 主线程处理。 */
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

    private final Runnable tokenTick = new Runnable() {
        @Override
        public void run() {
            if (done || web == null) {
                return;
            }
            readToken();
            ui.postDelayed(this, 1200);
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

        Toolbar bar = new Toolbar(this, "登录 DeepSeek 网页版");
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
                "支持手机号验证码、密码或页面上的扫码登录；登录成功后自动保存 Token，无需手动复制。",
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
                    tip.setText("当前系统 WebView 过旧，已启用内置 GeckoView 内核渲染官方登录页；登录成功后自动保存 Token。");
                    page.loadUrl(SIGN_IN_URL);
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
        web.loadUrl(SIGN_IN_URL);
    }

    private void onGeckoMessage(String json) {
        if (done || gecko == null) {
            return;
        }
        try {
            JSONObject o = new JSONObject(json);
            if (!"deepseek_token".equals(o.optString("type", ""))) {
                return;
            }
            String token = o.optString("token", "").trim();
            if (!token.isEmpty()) {
                onToken(token);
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
                readToken();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (Build.VERSION.SDK_INT >= 23 && request != null && request.isForMainFrame() && tip != null) {
                    String desc = error != null ? String.valueOf(error.getDescription()) : "网络错误";
                    tip.setText("登录页加载失败：" + desc + "。可点右上角「刷新」重试，或改用官方 API / 其他服务商。");
                }
            }
        });
        web.setWebChromeClient(new WebChromeClient());
    }

    /** 仅 http/https 交给 WebView；weixin:// 等外部 scheme 尝试交给系统应用。 */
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

    private void readToken() {
        if (web == null) {
            return;
        }
        web.evaluateJavascript(TOKEN_JS, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                String token = parseToken(value);
                if (!token.isEmpty()) {
                    onToken(token);
                }
            }
        });
    }

    /** 解析 evaluateJavascript 的返回值：JSON 字符串 / userToken JSON / Bearer 前缀都兼容。 */
    private static String parseToken(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty() || "null".equals(s) || "\"\"".equals(s)) {
            return "";
        }
        for (int i = 0; i < 3; i++) {
            if (s.startsWith("\"")) {
                try {
                    Object v = new JSONTokener(s).nextValue();
                    if (v instanceof String) {
                        s = ((String) v).trim();
                        continue;
                    }
                } catch (Throwable ignored) {
                }
                break;
            }
            if (s.startsWith("{")) {
                try {
                    String v = new JSONObject(s).optString("value", "").trim();
                    if (!v.isEmpty()) {
                        s = v;
                        continue;
                    }
                } catch (Throwable ignored) {
                }
                break;
            }
            break;
        }
        if (s.regionMatches(true, 0, "Bearer ", 0, 7)) {
            s = s.substring(7).trim();
        }
        return s.isEmpty() || "null".equals(s) ? "" : s;
    }

    private void onToken(String token) {
        if (done) {
            return;
        }
        done = true;
        ui.removeCallbacks(tokenTick);
        try {
            JSONObject llm = new JSONObject();
            llm.put("provider", "deepseek_web");
            llm.put("endpoint", "");
            llm.put("model", "deepseek-web");
            llm.put("apiKey", token);
            Prefs.patch(this, new JSONObject().put("llm", llm));
        } catch (Throwable ignored) {
        }
        setResult(RESULT_OK, new Intent().putExtra(EXTRA_TOKEN, token));

        // 不在 WebView 里保留登录 Cookie / localStorage，下次打开仍是登录页，也能换账号。
        try {
            if (web != null) {
                web.evaluateJavascript(
                        "try{localStorage.removeItem('userToken');localStorage.removeItem('__appKit_userInfo');}catch(e){}",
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

    @Override
    protected void onResume() {
        super.onResume();
        if (!done) {
            ui.removeCallbacks(tokenTick);
            ui.postDelayed(tokenTick, 800);
        }
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tokenTick);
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
        ui.removeCallbacks(tokenTick);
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
