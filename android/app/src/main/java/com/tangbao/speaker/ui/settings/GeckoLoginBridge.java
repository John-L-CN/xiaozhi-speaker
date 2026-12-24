package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.Context;
import android.os.Build;

import com.tangbao.speaker.util.Logs;
import com.tangbao.speaker.util.WebViewSupport;

import java.lang.reflect.Method;

/**
 * GeckoView 登录内核的「API 19 安全」入口。
 *
 * <p>本类不引用任何 org.mozilla.geckoview 类型，方法签名只用普通 Java 类型，因此 Android 4.4
 * （Dalvik，GeckoView 要求 API 21+ 且未启用）加载登录 Activity 时不会因为校验 Gecko 类而
 * 触发 VerifyError / NoClassDefFoundError。真正引用 GeckoView 的
 * {@code GeckoLoginSupport} 只在 {@link #useGecko(Context)} 为 true 时通过反射加载。
 */
public final class GeckoLoginBridge {

    /** 收到内置扩展回传的 JSON 消息（豆包 Cookie 列表 / DeepSeek Token）。 */
    public interface Listener {
        void onExtensionMessage(String json);
    }

    public interface ReadyCallback {
        void onReady(LoginPage page);

        void onError(String message);
    }

    private static final String TAG = "GeckoLoginBridge";
    private static final String IMPL_CLASS = "com.tangbao.speaker.ui.settings.GeckoLoginSupport";
    private static volatile boolean implMissing;

    private GeckoLoginBridge() {
    }

    /**
     * 是否启用内置 GeckoView：Android 5.0+、主 ABI 为 armeabi-v7a、系统 WebView 过旧（或探测不到）。
     * 纯 API 19 安全判定，不触碰任何 Gecko 类。
     */
    public static boolean useGecko(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 21) {
            return false;
        }
        // Build.SUPPORTED_ABIS 是 API 21+；这里已保证 SDK_INT >= 21
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis == null || abis.length == 0 || !"armeabi-v7a".equals(abis[0])) {
            return false;
        }
        return WebViewSupport.systemWebViewMajor(ctx) < 80;
    }

    public static void setListener(Listener l) {
        invoke("setListener", new Class<?>[]{Listener.class}, new Object[]{l});
    }

    public static void clearListener(Listener l) {
        invoke("clearListener", new Class<?>[]{Listener.class}, new Object[]{l});
    }

    public static void createPage(Activity activity, ReadyCallback cb) {
        invoke("createPage", new Class<?>[]{Activity.class, ReadyCallback.class},
                new Object[]{activity, cb});
    }

    /** 清空 Gecko 浏览数据（Cookie / localStorage 等）。未启用 Gecko 时是空操作。 */
    public static void clearData() {
        invoke("clearData", new Class<?>[0], new Object[0]);
    }

    private static void invoke(String name, Class<?>[] sig, Object[] args) {
        if (implMissing) {
            return;
        }
        try {
            Class<?> impl = Class.forName(IMPL_CLASS);
            Method m = impl.getMethod(name, sig);
            m.invoke(null, args);
        } catch (Throwable t) {
            if (t instanceof ClassNotFoundException) {
                implMissing = true;
            }
            Logs.w(TAG, "Gecko impl call failed: " + name, t);
            if ("createPage".equals(name) && args != null && args.length > 1
                    && args[1] instanceof ReadyCallback) {
                try {
                    ((ReadyCallback) args[1]).onError("内置浏览器不可用");
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
