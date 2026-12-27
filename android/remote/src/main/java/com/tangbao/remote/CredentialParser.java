package com.tangbao.remote;

import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.Locale;
import java.util.Map;

/**
 * 纯 Java 凭据解析工具（JVM 单测可直接覆盖）。
 *
 * <p>{@code extractDoubaoCookie} 改写自本项目音箱模块的
 * {@code android/app/src/main/java/com/tangbao/speaker/data/DoubaoCookieParser.java}
 * （同属本仓库 MIT License 代码），保持对 Copy as cURL / 请求头 / JSON 的兼容口径一致。
 */
public final class CredentialParser {

    private static final String[] DOUBAO_AUTH_KEYS = {
            "sessionid", "sessionid_ss", "sid_tt", "sid_guard", "uid_tt"
    };

    private CredentialParser() {
    }

    public static String extractDoubaoCookie(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (text.isEmpty()) {
            return "";
        }
        String joined = joinContinuations(text);
        String fromHeader = findHeaderCookie(joined);
        if (!fromHeader.isEmpty()) {
            return fromHeader;
        }
        String fromOpt = findCookieOption(joined);
        if (!fromOpt.isEmpty()) {
            return fromOpt;
        }
        if (looksLikeCommand(joined)) {
            return "";
        }
        String plain = stripWrappingQuotes(stripCookiePrefix(text).trim());
        if (plain.indexOf('=') <= 0 || plain.length() > 65536) {
            return "";
        }
        return plain;
    }

    public static boolean hasDoubaoAuthCookie(String cookie) {
        if (cookie == null || cookie.isEmpty()) {
            return false;
        }
        for (String part : cookie.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim();
            for (String auth : DOUBAO_AUTH_KEYS) {
                if (auth.equals(key)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 把一段 {@code k=v; k2=v2} Cookie 合并进 jar（同名覆盖，忽略空值）。 */
    public static void mergeCookieJar(Map<String, String> jar, String raw) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        for (String part : raw.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (!key.isEmpty() && !value.isEmpty() && !"null".equalsIgnoreCase(value)) {
                jar.put(key, value);
            }
        }
    }

    /** 生成把一段 Cookie 串里各键过期删除的值列表（只针对指定平台调用，不清其它站点）。 */
    public static java.util.List<String> expiredCookieHeaders(String cookieHeader) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (cookieHeader == null || cookieHeader.trim().isEmpty()) {
            return out;
        }
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (String part : cookieHeader.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim();
            if (!key.isEmpty() && seen.add(key)) {
                out.add(key + "=; Max-Age=0; Path=/");
            }
        }
        return out;
    }

    public static String formatCookieJar(Map<String, String> jar) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /** 解析 DeepSeek userToken：兼容裸 token、JSON 引号串、{"value":"..."} 与 Bearer 前缀。 */
    public static String parseDeepSeekToken(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s) || "\"\"".equals(s)) {
            return "";
        }
        for (int i = 0; i < 3; i++) {
            if (s.startsWith("\"")) {
                try {
                    Object v = new JSONTokener(s).nextValue();
                    if (v instanceof String) {
                        s = ((String) v).trim();
                        continue;
                    }
                } catch (Throwable ignored) {
                }
                break;
            }
            if (s.startsWith("{")) {
                try {
                    String v = new JSONObject(s).optString("value", "").trim();
                    if (!v.isEmpty()) {
                        s = v;
                        continue;
                    }
                } catch (Throwable ignored) {
                }
                break;
            }
            break;
        }
        if (s.regionMatches(true, 0, "Bearer ", 0, 7)) {
            s = s.substring(7).trim();
        }
        return s.isEmpty() || "null".equalsIgnoreCase(s) || s.length() > 8192 ? "" : s;
    }

    private static String joinContinuations(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        int i = 0;
        int n = text.length();
        while (i < n) {
            char ch = text.charAt(i);
            if (ch == '\\' || ch == '^') {
                int j = i + 1;
                while (j < n && (text.charAt(j) == ' ' || text.charAt(j) == '\t')) {
                    j++;
                }
                if (j < n && text.charAt(j) == '\n') {
                    i = j + 1;
                    continue;
                }
            }
            sb.append(ch);
            i++;
        }
        return sb.toString();
    }

    private static boolean looksLikeCommand(String text) {
        String low = text.toLowerCase(Locale.US);
        return low.startsWith("curl ") || low.startsWith("curl.")
                || low.startsWith("curl.exe") || low.startsWith("fetch(")
                || low.startsWith("fetch (") || low.contains("\ncurl ")
                || low.contains("curl.exe ") || low.contains("copy as curl")
                || low.contains("copy as fetch");
    }

    private static String findHeaderCookie(String text) {
        String low = text.toLowerCase(Locale.US);
        String needle = "cookie";
        int from = 0;
        while (true) {
            int idx = low.indexOf(needle, from);
            if (idx < 0) {
                return "";
            }
            from = idx + needle.length();
            if (idx > 0) {
                char prev = low.charAt(idx - 1);
                if (Character.isLetterOrDigit(prev) || prev == '_' || prev == '-') {
                    continue;
                }
            }
            int p = idx + needle.length();
            while (p < text.length() && (text.charAt(p) == ' ' || text.charAt(p) == '\t')) {
                p++;
            }
            if (p < text.length() && (text.charAt(p) == '"' || text.charAt(p) == '\'')) {
                p++;
                while (p < text.length() && (text.charAt(p) == ' ' || text.charAt(p) == '\t')) {
                    p++;
                }
            }
            if (p >= text.length() || text.charAt(p) != ':') {
                continue;
            }
            p++;
            while (p < text.length() && (text.charAt(p) == ' ' || text.charAt(p) == '\t')) {
                p++;
            }
            String value = readValue(text, p);
            if (value.indexOf('=') > 0) {
                return value;
            }
        }
    }

    private static String findCookieOption(String text) {
        int n = text.length();
        int i = 0;
        while (i < n) {
            char ch = text.charAt(i);
            boolean boundary = i == 0 || Character.isWhitespace(text.charAt(i - 1));
            if (boundary && ch == '-') {
                int j = i;
                while (j < n && !Character.isWhitespace(text.charAt(j))) {
                    j++;
                }
                String opt = text.substring(i, j);
                if ("-b".equals(opt) || "--cookie".equals(opt)) {
                    int p = j;
                    while (p < n && Character.isWhitespace(text.charAt(p))) {
                        p++;
                    }
                    String value = readValue(text, p);
                    if (value.indexOf('=') > 0) {
                        return value;
                    }
                }
                i = j;
                continue;
            }
            i++;
        }
        return "";
    }

    private static String readValue(String text, int start) {
        int n = text.length();
        if (start < 0 || start >= n) {
            return "";
        }
        char c = text.charAt(start);
        if (c == '\'' || c == '"') {
            int end = text.indexOf(c, start + 1);
            if (end < 0) {
                end = n;
            }
            return stripWrappingQuotes(text.substring(start + 1, end).trim());
        }
        int end = start;
        while (end < n && text.charAt(end) != '\n') {
            char x = text.charAt(end);
            if (x == '\'' || x == '"' || x == '^' || x == '\\') {
                break;
            }
            end++;
        }
        return text.substring(start, end).trim();
    }

    private static String stripCookiePrefix(String text) {
        String s = text.trim();
        if (s.length() >= 7 && s.substring(0, 7).equalsIgnoreCase("cookie:")) {
            return s.substring(7).trim();
        }
        return s;
    }

    private static String stripWrappingQuotes(String s) {
        if (s == null) {
            return "";
        }
        String v = s.trim();
        if (v.length() >= 2) {
            char a = v.charAt(0);
            char b = v.charAt(v.length() - 1);
            if ((a == '"' && b == '"') || (a == '\'' && b == '\'')) {
                v = v.substring(1, v.length() - 1).trim();
            }
        }
        return stripCookiePrefix(v);
    }
}
