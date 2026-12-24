package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import com.tangbao.speaker.util.Logs;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebExtension;

/**
 * 内置 GeckoView 登录内核的实现（Bean 类，只在 API 21+ 且启用 Gecko 时由
 * {@link GeckoLoginBridge} 反射加载，不要从 Activity / API 19 路径直接引用本类）。
 *
 * <ul>
 *   <li>运行时与内置 WebExtension（{@code assets/geckologin/}）懒加载并进程内复用；</li>
 *   <li>扩展通过 {@code runtime.sendNativeMessage("dshLogin", JSON)} 把豆包 Cookie / DeepSeek Token
 *       经 {@link GeckoLoginBridge.Listener} 交给当前登录页。</li>
 * </ul>
 */
public final class GeckoLoginSupport {

    private static final String TAG = "GeckoLoginSupport";
    private static final String EXT_URI = "resource://android/assets/geckologin/";
    private static final String EXT_ID = "dsh-login-helper@tangbao.local";
    private static final String NATIVE_APP = "dshLogin";

    private static GeckoRuntime runtime;
    private static boolean failed;
    private static GeckoLoginBridge.Listener listener;

    private GeckoLoginSupport() {
    }

    public static void setListener(GeckoLoginBridge.Listener l) {
        listener = l;
    }

    public static void clearListener(GeckoLoginBridge.Listener l) {
        if (listener == l) {
            listener = null;
        }
    }

    private static final WebExtension.MessageDelegate MESSAGE_DELEGATE = new WebExtension.MessageDelegate() {
        @Override
        public GeckoResult<Object> onMessage(String nativeApp, Object message, WebExtension.MessageSender sender) {
            if (NATIVE_APP.equals(nativeApp) && message instanceof String) {
                final GeckoLoginBridge.Listener l = listener;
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
     * 创建 Gecko 登录页。必须先注册 {@link #setListener(GeckoLoginBridge.Listener)}；创建过程在主线程异步完成，
     * 完成后回调 {@link GeckoLoginBridge.ReadyCallback#onReady(LoginPage)}（同样是主线程）。
     */
    public static void createPage(final Activity activity, final GeckoLoginBridge.ReadyCallback cb) {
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
        // 每次打开登录页前清掉上一个账号的 Cookie / localStorage，避免 extension 立刻
        // 读到旧 userToken 并让登录页一闪而过；清理为异步，稍等再建页面。
        try {
            runtime.getStorageController().clearData(
                    StorageController.ClearFlags.SITE_DATA | StorageController.ClearFlags.COOKIES);
        } catch (Throwable t) {
            Logs.w(TAG, "clearData before login failed", t);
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
                    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                cb.onReady(new GeckoLoginPage(activity, runtime));
                            } catch (Throwable t) {
                                Logs.e(TAG, "create GeckoLoginPage failed", t);
                                cb.onError("页面创建失败 " + t.getClass().getSimpleName());
                            }
                        }
                    }, 1500);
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
