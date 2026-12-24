package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toolbar;
import com.tangbao.speaker.ui.kit.Ui;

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
    private LoginEngineHost engine;
    private TextView tip;
    private boolean done;

    private final Runnable tokenTick = new Runnable() {
        @Override
        public void run() {
            if (done || engine == null || !engine.isWebView()) {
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
                if (engine != null) {
                    engine.reload();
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

        FrameLayout webHost = new FrameLayout(this);
        root.addView(webHost, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        engine = new LoginEngineHost(this, webHost, tip, SIGN_IN_URL,
                "当前系统 WebView 过旧，已启用内置 GeckoView 内核渲染官方登录页；登录成功后自动保存 Token。",
                new LoginEngineHost.Callback() {
                    @Override
                    public void onEngineMessage(String json) {
                        onGeckoMessage(json);
                    }

                    @Override
                    public void onPageFinished(String url) {
                        readToken();
                    }

                    @Override
                    public void onLoadError(String description) {
                        tip.setText("登录页加载失败：" + description
                                + "。可点右上角「刷新」重试，或改用官方 API / 其他服务商。");
                    }
                });
        engine.start();
    }

    private void onGeckoMessage(String json) {
        if (done || engine == null || engine.page() == null) {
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

    private void readToken() {
        if (engine == null || !engine.isWebView()) {
            return;
        }
        LoginPage page = engine.page();
        if (page == null) {
            return;
        }
        page.evaluateJavascript(TOKEN_JS, new ValueCallback<String>() {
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

        // 不保留内置浏览器的登录 Cookie / localStorage，下次打开仍是登录页，也能换账号。
        if (engine != null) {
            engine.clearStorage(
                    "try{localStorage.removeItem('userToken');localStorage.removeItem('__appKit_userInfo');}catch(e){}");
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
        if (engine != null && engine.canGoBack()) {
            engine.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tokenTick);
        if (engine != null) {
            engine.destroy();
            engine = null;
        }
        super.onDestroy();
    }
}
