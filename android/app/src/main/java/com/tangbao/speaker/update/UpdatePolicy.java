package com.tangbao.speaker.update;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 自动更新的纯逻辑部分：仓库地址、国内镜像、版本比较与 ABI 资产选择。
 *
 * <p>这里不碰 Android API，方便直接在 JVM 单测里验证。
 */
public final class UpdatePolicy {

    // 暂保留当前实际 GitHub 仓库名，防止自动更新与下载 404；仓库改名后同步更新此处。
    public static final String REPO = "John-L-CN/xiaozhi-speaker";
    public static final String LATEST_API = "https://api.github.com/repos/" + REPO + "/releases/latest";

    /**
     * GitHub 国内加速镜像，按优先级排列；末尾的空串表示 GitHub 源站兜底。
     * 镜像只负责转发 GitHub 的 HTTPS 响应，更新包本身还会做签名与摘要校验。
     */
    public static final String[] MIRRORS = {
            "https://gh-proxy.com/",
            "https://ghfast.top/",
            "https://ghproxy.net/",
            ""
    };

    public static final String[] MIRROR_NAMES = {
            "gh-proxy.com",
            "ghfast.top",
            "ghproxy.net",
            "GitHub 源站"
    };

    /** 启动自动检查的最小间隔。 */
    public static final long AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;

    private UpdatePolicy() {
    }

    public static int mirrorCount() {
        return MIRRORS.length;
    }

    public static String mirrorName(int index) {
        return MIRROR_NAMES[index];
    }

    /** 生成某个镜像上的 latest release API 地址（index 越界时回退源站）。 */
    public static String apiUrl(int index) {
        String base = index >= 0 && index < MIRRORS.length ? MIRRORS[index] : "";
        return base + LATEST_API;
    }

    /** 把 GitHub 的浏览器下载地址改写成镜像地址。 */
    public static String downloadUrl(int index, String browserDownloadUrl) {
        String base = index >= 0 && index < MIRRORS.length ? MIRRORS[index] : "";
        if (base.length() == 0) {
            return browserDownloadUrl;
        }
        return base + browserDownloadUrl;
    }

    /** 取 tag 中的版本号主体（去掉 v 前缀与预发布后缀）。 */
    public static String normalizeVersion(String tag) {
        if (tag == null) {
            return "";
        }
        String s = tag.trim();
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) {
            i++;
        }
        s = s.substring(i);
        int end = 0;
        while (end < s.length()) {
            char ch = s.charAt(end);
            if (Character.isDigit(ch) || ch == '.') {
                end++;
            } else {
                break;
            }
        }
        s = s.substring(0, end);
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 语义化版本比较（只比较数字段，缺省段补 0）。 */
    public static int compareVersions(String left, String right) {
        long[] a = versionParts(left);
        long[] b = versionParts(right);
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            long x = i < a.length ? a[i] : 0L;
            long y = i < b.length ? b[i] : 0L;
            if (x < y) {
                return -1;
            }
            if (x > y) {
                return 1;
            }
        }
        return 0;
    }

    public static boolean isNewer(String releaseTag, String installedVersion) {
        return compareVersions(releaseTag, installedVersion) > 0;
    }

    /**
     * 从 Release 资产里挑当前设备能用的 APK：按系统支持的 ABI 顺序精确匹配，
     * 找不到时回退 universal 通用包。
     */
    public static JSONObject pickAsset(JSONArray assets, String[] deviceAbis) {
        return pickAsset(assets, deviceAbis, false);
    }

    public static JSONObject pickAsset(JSONArray assets, String[] deviceAbis, boolean full) {
        if (assets == null) {
            return null;
        }
        if (deviceAbis != null) {
            for (int a = 0; a < deviceAbis.length; a++) {
                String abi = deviceAbis[a];
                if (abi == null || abi.trim().length() == 0) {
                    continue;
                }
                // Full 后缀放在 ABI 后，防止旧版 OTA 误选。
                String suffix = "-" + abi.trim().toLowerCase(Locale.US) + (full ? "-full.apk" : ".apk");
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) {
                        continue;
                    }
                    String name = asset.optString("name", "").toLowerCase(Locale.US);
                    if (name.endsWith(suffix) && (full || !name.contains("-full-"))) {
                        return asset;
                    }
                }
            }
        }
        if (full) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) {
                continue;
            }
            String name = asset.optString("name", "").toLowerCase(Locale.US);
            if (!name.contains("-full-") && (name.endsWith("-universal.apk") || name.equals("universal.apk"))) {
                return asset;
            }
        }
        return null;
    }

    private static long[] versionParts(String raw) {
        if (raw == null) {
            return new long[0];
        }
        String s = raw.trim();
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) {
            i++;
        }
        long[] buf = new long[6];
        int count = 0;
        while (i < s.length() && count < buf.length) {
            int start = i;
            long value = 0L;
            while (i < s.length() && Character.isDigit(s.charAt(i))) {
                int d = s.charAt(i) - '0';
                if (value < 100000000000L) {
                    value = value * 10L + d;
                }
                i++;
            }
            if (i == start) {
                break;
            }
            buf[count++] = value;
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                continue;
            }
            break;
        }
        long[] out = new long[count];
        System.arraycopy(buf, 0, out, 0, count);
        return out;
    }
}
