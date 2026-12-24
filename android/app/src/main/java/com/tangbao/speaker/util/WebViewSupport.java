package com.tangbao.speaker.util;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.webkit.WebSettings;
import android.webkit.WebView;

import com.tangbao.speaker.BuildConfig;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内置 WebView 的版本探测。
 *
 * <p>豆包 / DeepSeek 官网登录页依赖较新的前端语法（ES2020：可选链、空值合并等，
 * 需要 Chromium 80+）。老设备（如 Android 7 自带 WebView 55）能加载出 HTML 骨架，
 * 但脚本解析失败，页面一片空白。版本阈值仅用于提示。
 */
public final class WebViewSupport {

    /** 兼容性经验值，不能保证网页一定可用。 */
    private static final int MIN_CHROMIUM = 80;

    private static final Pattern CHROME_UA = Pattern.compile("Chrome/(\\d+)\\.");

    private WebViewSupport() {
    }

    public static boolean isOld(int major) {
        return major > 0 && major < MIN_CHROMIUM;
    }

    public static boolean supportsFull(int sdk, String primaryAbi) {
        return sdk >= 21 && "armeabi-v7a".equals(primaryAbi);
    }

    public static boolean supportsFull() {
        return Build.VERSION.SDK_INT >= 21 && Build.SUPPORTED_ABIS != null
                && Build.SUPPORTED_ABIS.length > 0
                && supportsFull(Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS[0]);
    }

    public static boolean isFull() {
        return "full".equals(BuildConfig.FLAVOR);
    }

    // 旧系统没有公开的查询接口，不根据已安装的 Chrome 猜测实际提供程序。
    public static String providerPackage() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                PackageInfo info = WebView.getCurrentWebViewPackage();
                if (info != null) return info.packageName;
            } catch (RuntimeException ignored) {
                // 部分定制系统缺少可用提供程序。
            }
        }
        return "";
    }

    /** 从 WebView 的 User-Agent 解析 Chromium 主版本；解析失败返回 0。 */
    public static int chromiumMajor(WebView web) {
        if (web == null) {
            return 0;
        }
        try {
            return chromiumMajor(web.getSettings().getUserAgentString());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 系统 WebView 的 Chromium 主版本（无需实例化 WebView）；解析失败返回 0。 */
    public static int systemWebViewMajor(Context ctx) {
        if (ctx == null) {
            return 0;
        }
        try {
            return chromiumMajor(WebSettings.getDefaultUserAgent(ctx));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 从 User-Agent 字符串解析 Chromium 主版本；解析失败返回 0。 */
    public static int chromiumMajor(String ua) {
        if (ua == null) {
            return 0;
        }
        try {
            Matcher m = CHROME_UA.matcher(ua);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** 版本过旧时返回提示文案；版本足够新或无法判断时返回空串。 */
    public static String oldWebViewTip(WebView web) {
        return oldWebViewTip(chromiumMajor(web));
    }

    /** 版本过旧时返回提示文案；版本足够新或无法判断时返回空串。 */
    public static String oldWebViewTip(int major) {
        if (!isOld(major)) {
            return "";
        }
        return "音箱的网页组件较旧（Chromium " + major + "），登录页可能显示不完整。";
    }
}
