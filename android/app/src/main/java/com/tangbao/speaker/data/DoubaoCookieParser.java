package com.tangbao.speaker.data;

import java.util.Locale;

/**
 * 从粘贴文本中提取豆包 Cookie。
 *
 * <p>支持：
 * <ul>
 *   <li>纯 Cookie 字符串（{@code k=v; k2=v2}）与 {@code Cookie: ...} 请求头；</li>
 *   <li>Chrome / Edge 开发者工具 Network → Copy → Copy as cURL（bash 与 cmd 两种续行格式）；</li>
 *   <li>{@code curl -b / --cookie} 参数；</li>
 *   <li>Copy as fetch 的 {@code "cookie": "..."} 片段。</li>
 * </ul>
 * 找不到 Cookie 且文本明显是一条命令时返回空串，避免把整段命令交给核心当成 Cookie。
 */
public final class DoubaoCookieParser {

    private DoubaoCookieParser() {
    }

    public static String extractCookie(String raw) {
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
        // 纯 Cookie 文本
        return stripWrappingQuotes(stripCookiePrefix(text).trim());
    }

    /** 去掉 bash 行尾反斜杠续行与 cmd 行尾 ^ 续行。 */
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
            // 兼容 JSON / fetch 的 "cookie": "..." 引号键名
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
                boolean isCookieOpt = "-b".equals(opt) || "--cookie".equals(opt);
                if (isCookieOpt) {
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

    /**
     * 读取从 {@code start} 开始的参数值：引号开头读到对应引号；否则读到行尾并在
     * 首个引号 / ^ 处截断（兼容 cmd 的 {@code ^"cookie: ...^"} 写法）。
     */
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
