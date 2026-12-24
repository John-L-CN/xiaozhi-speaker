package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.tangbao.speaker.util.WebViewSupport;

/**
 * 登录页宿主：按运行时能力选择并创建 WebView / GeckoView 引擎，统一挂载、刷新、
 * 回退与销毁。Activity 只关心业务凭据的读取与保存。
 *
 * <p>Gecko 类型只在 {@link GeckoLoginBridge} 内按需反射加载，API 19 路径不触碰。
 */
final class LoginEngineHost {

    interface Callback {
        /** 内置扩展回传的 JSON（豆包 Cookie 列表 / DeepSeek Token），已切回主线程。 */
        void onEngineMessage(String json);

        void onPageFinished(String url);

        void onLoadError(String description);
    }

    private final Activity activity;
    private final FrameLayout container;
    private final TextView tip;
    private final String loginUrl;
    private final String geckoReadyTip;
    private final Callback callback;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private LoginPage page;
    private GeckoLoginBridge.Listener geckoListener;
    private boolean usedGecko;
    private boolean destroyed;

    LoginEngineHost(Activity activity, FrameLayout container, TextView tip, String loginUrl,
                    String geckoReadyTip, Callback callback) {
        this.activity = activity;
        this.container = container;
        this.tip = tip;
        this.loginUrl = loginUrl;
        this.geckoReadyTip = geckoReadyTip;
        this.callback = callback;
    }

    void start() {
        if (destroyed || page != null) {
            return;
        }
        if (LoginEngineSelector.select(activity) == LoginEngineSelector.Engine.GECKO) {
            startGecko();
        } else {
            startWebView();
        }
    }

    private void startGecko() {
        usedGecko = true;
        tip.setText("正在启动内置 GeckoView 内核（首次启动较慢，请稍候）…");
        geckoListener = new GeckoLoginBridge.Listener() {
            @Override
            public void onExtensionMessage(final String json) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed) {
                            callback.onEngineMessage(json);
                        }
                    }
                });
            }
        };
        GeckoLoginBridge.setListener(geckoListener);
        GeckoLoginBridge.createPage(activity, new GeckoLoginBridge.ReadyCallback() {
            @Override
            public void onReady(LoginPage created) {
                if (destroyed || activity.isFinishing() || activity.isDestroyed()) {
                    created.destroy();
                    return;
                }
                tip.setText(geckoReadyTip);
                attach(created);
                created.loadUrl(loginUrl);
            }

            @Override
            public void onError(String message) {
                if (destroyed || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                GeckoLoginBridge.clearListener(geckoListener);
                tip.setText("内置浏览器内核启动失败（" + message + "），已回退系统 WebView。");
                startWebView();
            }
        });
    }

    private void startWebView() {
        if (destroyed || page != null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        WebViewLoginPage created = new WebViewLoginPage(activity, new WebViewLoginPage.Listener() {
            @Override
            public void onPageFinished(String url) {
                if (!destroyed) {
                    callback.onPageFinished(url);
                }
            }

            @Override
            public void onLoadError(String description) {
                if (!destroyed) {
                    callback.onLoadError(description);
                }
            }
        });
        String oldTip = WebViewSupport.oldWebViewTip(created.webView());
        if (!oldTip.isEmpty()) {
            tip.setText(tip.getText() + "\n" + oldTip);
        }
        attach(created);
        created.loadUrl(loginUrl);
    }

    private void attach(LoginPage created) {
        page = created;
        container.removeAllViews();
        container.addView(created.view(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    LoginPage page() {
        return page;
    }

    /** 当前页面是否由系统 WebView 承载（凭据轮询只在 WebView 路径启用）。 */
    boolean isWebView() {
        return page instanceof WebViewLoginPage;
    }

    void reload() {
        if (page != null) {
            page.reload();
        }
    }

    boolean canGoBack() {
        return page != null && page.canGoBack();
    }

    void goBack() {
        if (page != null) {
            page.goBack();
        }
    }

    /** 清理页面本地存储、系统 WebView Cookie 与 Gecko 站点数据（换号/成功后调用）。 */
    @SuppressWarnings("deprecation")
    void clearStorage(String cleanupScript) {
        LoginPage current = page;
        if (current != null && cleanupScript != null) {
            current.evaluateJavascript(cleanupScript, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                }
            });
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
        if (usedGecko) {
            GeckoLoginBridge.clearData();
        }
    }

    void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        if (geckoListener != null) {
            GeckoLoginBridge.clearListener(geckoListener);
            geckoListener = null;
        }
        if (page != null) {
            try {
                page.destroy();
            } catch (Throwable ignored) {
            }
            page = null;
        }
        container.removeAllViews();
    }
}
