package com.tangbao.speaker.util;

import android.content.Context;
import android.webkit.WebSettings;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 系统 WebView 版本探测（仅用于状态页展示，音箱本体不再内置任何第三方网页内核）。
 */
public final class WebViewSupport {

    /** 兼容性经验值，低于该版本仅作提示。 */
    private static final int MIN_CHROMIUM = 80;

    private static final Pattern CHROME_UA = Pattern.compile("Chrome/(\\d+)\\.");

    private WebViewSupport() {
    }

    public static boolean isOld(int major) {
        return major > 0 && major < MIN_CHROMIUM;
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
    public static String oldWebViewTip(int major) {
        if (!isOld(major)) {
            return "";
        }
        return "音箱的系统网页组件较旧（Chromium " + major + "），网页背景等功能可能受限。";
    }
}
