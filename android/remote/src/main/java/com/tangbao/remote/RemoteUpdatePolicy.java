package com.tangbao.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 遥控器 OTA 纯逻辑：仓库地址、国内镜像、只挑 tangbao-remote-v<版本>.apk 并按遥控器自身版本比较。
 * 不依赖 Android API，JVM 单测直接覆盖（org.json 走 testImplementation）。
 */
public final class RemoteUpdatePolicy {

    public static final String REPO = "John-L-CN/xiaozhi-speaker";
    public static final String LATEST_API = "https://api.github.com/repos/" + REPO + "/releases/latest";
    public static final String ASSET_PREFIX = "tangbao-remote-v";

    public static final String[] MIRRORS = {
            "https://gh-proxy.com/",
            "https://ghfast.top/",
            "https://ghproxy.net/",
            ""
    };

    public static final String[] MIRROR_NAMES = {
            "gh-proxy.com", "ghfast.top", "ghproxy.net", "GitHub 源站"
    };

    private RemoteUpdatePolicy() {
    }

    public static String apiUrl(int index) {
        String base = index >= 0 && index < MIRRORS.length ? MIRRORS[index] : "";
        return base + LATEST_API;
    }

    public static String downloadUrl(int index, String githubBrowserUrl) {
        String base = index >= 0 && index < MIRRORS.length ? MIRRORS[index] : "";
        return base + githubBrowserUrl;
    }

    /** 从资产文件名提取遥控器版本号；非 tangbao-remote-v<数字.点>.apk 返回空串（音箱 APK 一律忽略）。 */
    public static String assetVersion(String assetName) {
        if (assetName == null) {
            return "";
        }
        String n = assetName.trim().toLowerCase(Locale.US);
        if (!n.startsWith(ASSET_PREFIX) || !n.endsWith(".apk") || n.length() <= ASSET_PREFIX.length() + 4) {
            return "";
        }
        String v = n.substring(ASSET_PREFIX.length(), n.length() - 4);
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                return "";
            }
        }
        String[] parts = v.split("\\.", -1);
        if (parts.length < 2 || parts.length > 4) {
            return "";
        }
        for (String p : parts) {
            if (p.isEmpty()) {
                return "";
            }
            try {
                long x = Long.parseLong(p);
                if (x < 0 || x > 1000000000L) {
                    return "";
                }
            } catch (Throwable t) {
                return "";
            }
        }
        // 保留原文件名里的版本号大小写（纯数字无差别）
        return assetName.trim().substring(ASSET_PREFIX.length(), assetName.trim().length() - 4);
    }

    public static boolean isSafeFileName(String name) {
        if (name == null || name.length() == 0 || name.length() > 128) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-';
            if (!ok) {
                return false;
            }
        }
        return !name.equals(".") && !name.equals("..");
    }

    public static long[] versionParts(String raw) {
        String s = raw == null ? "" : raw.trim();
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) {
            i++;
        }
        long[] tmp = new long[6];
        int count = 0;
        while (i < s.length() && count < tmp.length) {
            int start = i;
            long value = 0L;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                int d = s.charAt(i) - '0';
                if (value < 100000000000L) {
                    value = value * 10L + d;
                }
                i++;
            }
            if (i == start) {
                break;
            }
            tmp[count++] = value;
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
            } else {
                break;
            }
        }
        long[] out = new long[count];
        System.arraycopy(tmp, 0, out, 0, count);
        return out;
    }

    public static int compareVersions(String left, String right) {
        long[] a = versionParts(left);
        long[] b = versionParts(right);
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            long x = i < a.length ? a[i] : 0L;
            long y = i < b.length ? b[i] : 0L;
            if (x < y) return -1;
            if (x > y) return 1;
        }
        return 0;
    }

    public static final class Info {
        public final String version;
        public final String tag;
        public final String assetName;
        public final String downloadUrl;
        public final String htmlUrl;
        public final long size;
        public final String digest;

        Info(String version, String tag, String assetName, String downloadUrl, String htmlUrl,
             long size, String digest) {
            this.version = version;
            this.tag = tag;
            this.assetName = assetName;
            this.downloadUrl = downloadUrl;
            this.htmlUrl = htmlUrl;
            this.size = size;
            this.digest = digest;
        }

        public boolean isNewerThan(String installedVersionName) {
            return compareVersions(version, installedVersionName) > 0;
        }
    }

    /**
     * 解析 GitHub latest release JSON 并选出遥控器包；最新版本未附带遥控器包返回 null；
     * Release 非正式版或资产字段不合法抛 IllegalArgumentException。
     */
    public static Info parseInfo(JSONObject root) {
        if (root == null || root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) {
            throw new IllegalArgumentException("最新 Release 不是正式版");
        }
        JSONArray assets = root.optJSONArray("assets");
        if (assets == null) {
            throw new IllegalArgumentException("Release 缺少 assets 列表");
        }
        JSONObject chosen = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a != null && !assetVersion(a.optString("name", "")).isEmpty()) {
                chosen = a;
                break;
            }
        }
        if (chosen == null) {
            return null;
        }
        String name = chosen.optString("name", "");
        String url = chosen.optString("browser_download_url", "");
        long size = chosen.optLong("size", -1L);
        if (!isSafeFileName(name) || assetVersion(name).isEmpty()) {
            throw new IllegalArgumentException("遥控器安装包文件名不合法");
        }
        if (!url.startsWith("https://github.com/")) {
            throw new IllegalArgumentException("遥控器资产地址不是 GitHub");
        }
        if (size <= 0L) {
            throw new IllegalArgumentException("遥控器资产大小无效");
        }
        String digest = chosen.optString("digest", "").trim();
        if (digest.toLowerCase(Locale.US).startsWith("sha256:")) {
            digest = digest.substring(7).trim().toLowerCase(Locale.US);
        } else {
            digest = "";
        }
        String tag = root.optString("tag_name", "");
        String html = root.optString("html_url", "");
        return new Info(assetVersion(name), tag, name, url, html, size, digest);
    }
}
