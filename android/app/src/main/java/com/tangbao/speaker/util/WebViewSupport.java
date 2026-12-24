package com.tangbao.speaker.util;

import android.content.Context;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内置 WebView 的版本探测。
 *
 * <p>豆包 / DeepSeek 官网登录页依赖较新的前端语法（ES2020：可选链、空值合并等，
 * 需要 Chromium 80+）。老设备（如 Android 7 自带 WebView 55）能加载出 HTML 骨架，
 * 但脚本解析失败，页面一片空白。这里给出可读提示，引导升级系统 WebView
 * 或改用电脑浏览器抓取 Cookie。
 */
public final class WebViewSupport {

    /** 登录页可正常渲染的最低 Chromium 主版本。 */
    private static final int MIN_CHROMIUM = 80;

    private static final Pattern CHROME_UA = Pattern.compile("Chrome/(\\d+)\\.");

    private WebViewSupport() {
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
        if (major <= 0 || major >= MIN_CHROMIUM) {
            return "";
        }
        return "提示：当前系统 WebView 版本过旧（Chromium " + major + "），官方登录页可能只显示骨架或空白。"
                + "请升级「Android System WebView」（需 Chromium " + MIN_CHROMIUM + "+），"
                + "或改用电脑浏览器登录后在 Web 后台粘贴 Cookie（支持 Copy as cURL 或一键抓取脚本）。";
    }
}
