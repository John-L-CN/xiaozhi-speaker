package com.tangbao.remote;

import java.util.Locale;

/** WebView 登录页错误文案与自动重试节流策略（纯 Java，便于本地单测）。 */
public final class LoginPagePolicy {

    public static final long MIN_AUTO_RETRY_INTERVAL_MS = 3000L;
    public static final long NETWORK_SETTLE_DELAY_MS = 1200L;

    private LoginPagePolicy() {
    }

    public static String baseTip(boolean deepSeek) {
        return deepSeek
                ? "在官方页用手机号验证码或密码登录，抓到 Token 后自动返回并推送给音箱。"
                : "点页面里的「登录」完成手机号/扫码/抖音登录，抓到 Cookie 后自动返回并推送给音箱。";
    }

    public static boolean isErrorPageUrl(String url) {
        return url != null && url.toLowerCase(Locale.ROOT).startsWith("chrome-error://");
    }

    public static String loadingTip(boolean deepSeek) {
        return baseTip(deepSeek) + "\n正在加载登录页…";
    }

    public static String loadedTip(boolean deepSeek, String url, String title) {
        return baseTip(deepSeek) + "\n已加载：" + (url == null ? "" : url)
                + "（" + (title == null ? "" : title) + "）";
    }

    public static String errorTip(boolean deepSeek, String desc) {
        String d = desc == null || desc.trim().isEmpty() ? "网络异常" : desc.trim();
        String lower = d.toLowerCase(Locale.ROOT);
        if (lower.contains("err_internet_disconnected")) {
            return "登录页加载异常：" + d + "。手机当前没有可用网络（WLAN 未连接、Wi-Fi 正在切换，或系统省电/休眠策略暂时限制本 App 联网）。"
                    + "网络恢复后会自动重试，也可点下方「重试加载」（不会清空登录态）。若反复出现，请检查系统「省电策略 / 应用联网管理」是否限制了糖包遥控器。";
        }
        if (lower.contains("err_network_access_denied")) {
            return "登录页加载异常：" + d + "。网络访问被系统拒绝，通常是省电休眠限网或后台流量限制导致；网络恢复后会自动重试，也可点「重试加载」。";
        }
        return "登录页加载异常：" + d + "。网络恢复后会自动重试，也可点下方「重试加载」重新打开登录页（不会清空登录态）。";
    }

    public static boolean shouldAutoRetry(boolean loadFailed, long nowMs, long lastAutoRetryMs) {
        return loadFailed && nowMs - lastAutoRetryMs >= MIN_AUTO_RETRY_INTERVAL_MS;
    }
}
