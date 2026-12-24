package com.tangbao.speaker.ui.settings;

import android.content.Context;
import android.os.Build;

import com.tangbao.speaker.util.WebViewSupport;

/**
 * 登录容器选择：系统 WebView（Chromium >= 80）优先，老 WebView 在 Full / API 21+ /
 * armeabi-v7a 下切内置 GeckoView，其余情况回退系统 WebView。
 *
 * <p>只做纯规则判断，不实例化任何 WebView / Gecko 类型，API 19 安全。后续接入原生协议登录
 * 时在这里增加并优先返回对应引擎。
 */
public final class LoginEngineSelector {

    public enum Engine {
        WEBVIEW,
        GECKO
    }

    private LoginEngineSelector() {
    }

    public static Engine select(Context ctx) {
        if (ctx == null) {
            return Engine.WEBVIEW;
        }
        String abi = "";
        if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
            abi = Build.SUPPORTED_ABIS[0];
        }
        return select(Build.VERSION.SDK_INT, abi, WebViewSupport.isFull(),
                WebViewSupport.systemWebViewMajor(ctx));
    }

    /** 纯规则版本，便于 JVM 单测覆盖设备矩阵。 */
    public static Engine select(int sdkInt, String primaryAbi, boolean fullFlavor, int webViewMajor) {
        if (!WebViewSupport.isOld(webViewMajor)) {
            return Engine.WEBVIEW;
        }
        if (fullFlavor && WebViewSupport.supportsFull(sdkInt, primaryAbi)) {
            return Engine.GECKO;
        }
        return Engine.WEBVIEW;
    }
}
