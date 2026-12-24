package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.Context;
import android.os.Build;

import com.tangbao.speaker.util.Logs;
import com.tangbao.speaker.util.WebViewSupport;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebExtension;

/**
 * 内置 GeckoView 登录内核的进程级门面：
 * <ul>
 *   <li>{@link #useGecko(Context)}：仅 armeabi-v7a（GeckoView 只打进该 ABI 的包）且系统 WebView
 *       Chromium &lt; 80 时启用，其余设备继续走系统 WebView，零体积/行为变化；</li>
 *   <li>运行时与内置 WebExtension（{@code assets/geckologin/}）懒加载并进程内复用；</li>
 *   <li>扩展通过 {@code runtime.sendNativeMessage("dshLogin", JSON)} 把豆包 Cookie / DeepSeek Token
 *       经 {@link Listener} 交给当前登录页。</li>
 * </ul>
 */
public final class GeckoLoginSupport {

    /** 接收到扩展消息（JSON 字符串）。回调在调用线程，使用方自行切主线程。 */
    public interface Listener {
        void onExtensionMessage(String json);
    }

    public interface ReadyCallback {
        void onReady(LoginPage page);

        void onError(String message);
    }

    private static final String TAG = "GeckoLoginSupport";
    private static final String EXT_URI = "resource://android/assets/geckologin/";
    private static final String EXT_ID = "dsh-login-helper@tangbao.local";
    private static final String NATIVE_APP = "dshLogin";

    private static GeckoRuntime runtime;
    private static boolean failed;
    private static Listener listener;

    private GeckoLoginSupport() {
    }

    /** 是否启用内置 GeckoView：Android 5.0+、主 ABI 为 armeabi-v7a、系统 WebView 过旧（或无法探测）。 */
    public static boolean useGecko(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 21) {
            return false;
        }
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis == null || abis.length == 0 || !"armeabi-v7a".equals(abis[0])) {
            return false;
        }
        return WebViewSupport.systemWebViewMajor(ctx) < 80;
    }

    public static void setListener(Listener l) {
        listener = l;
    }

    public static void clearListener(Listener l) {
        if (listener == l) {
            listener = null;
        }
    }

    private static final WebExtension.MessageDelegate MESSAGE_DELEGATE = new WebExtension.MessageDelegate() {
        @Override
        public GeckoResult<Object> onMessage(String nativeApp, Object message, WebExtension.MessageSender sender) {
            if (NATIVE_APP.equals(nativeApp) && message instanceof String) {
                final Listener l = listener;
                if (l != null) {
                    try {
                        l.onExtensionMessage((String) message);
                    } catch (Throwable t) {
                        Logs.w(TAG, "extension message handler failed", t);
                    }
                }
            }
            return GeckoResult.fromValue("ok");
        }
    };

    /**
     * 创建 Gecko 登录页。必须先注册 {@link #setListener(Listener)}；创建过程在主线程异步完成，
     * 完成后回调 {@link ReadyCallback#onReady(LoginPage)}（同样是主线程）。
     */
    public static void createPage(final Activity activity, final ReadyCallback cb) {
        if (activity == null) {
            cb.onError("activity is null");
            return;
        }
        if (failed) {
            cb.onError("gecko unavailable");
            return;
        }
        try {
            if (runtime == null) {
                runtime = GeckoRuntime.create(activity.getApplicationContext());
            }
        } catch (Throwable t) {
            failed = true;
            Logs.e(TAG, "GeckoRuntime.create failed", t);
            cb.onError("内核创建失败 " + t.getClass().getSimpleName());
            return;
        }
        try {
            GeckoResult<WebExtension> result =
                    runtime.getWebExtensionController().ensureBuiltIn(EXT_URI, EXT_ID);
            result.accept(new GeckoResult.Consumer<WebExtension>() {
                @Override
                public void accept(WebExtension ext) {
                    if (ext != null) {
                        ext.setMessageDelegate(MESSAGE_DELEGATE, NATIVE_APP);
                    }
                    try {
                        cb.onReady(new GeckoLoginPage(activity, runtime));
                    } catch (Throwable t) {
                        Logs.e(TAG, "create GeckoLoginPage failed", t);
                        cb.onError("页面创建失败 " + t.getClass().getSimpleName());
                    }
                }
            }, new GeckoResult.Consumer<Throwable>() {
                @Override
                public void accept(Throwable err) {
                    Logs.e(TAG, "install builtin extension failed", err);
                    cb.onError("扩展加载失败 " + (err == null ? "" : err.getMessage()));
                }
            });
        } catch (Throwable t) {
            Logs.e(TAG, "ensureBuiltIn failed", t);
            cb.onError("扩展初始化失败 " + t.getClass().getSimpleName());
        }
    }

    /** 清空 Gecko 浏览数据（Cookie / localStorage 等），用于登录成功后退出登录态、方便换号。 */
    public static void clearData() {
        GeckoRuntime rt = runtime;
        if (rt == null) {
            return;
        }
        try {
            rt.getStorageController().clearData(StorageController.ClearFlags.SITE_DATA);
        } catch (Throwable t) {
            Logs.w(TAG, "clearData failed", t);
        }
    }
}
