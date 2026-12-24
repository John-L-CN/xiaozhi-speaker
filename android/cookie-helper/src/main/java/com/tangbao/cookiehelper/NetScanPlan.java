package com.tangbao.cookiehelper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 局域网扫描的纯计算部分（地址解析、/24 前缀与候选 IP 生成），不依赖 Android 类。 */
public final class NetScanPlan {

    private NetScanPlan() {
    }

    /** 合法 IPv4 四段校验。 */
    public static boolean isIpv4(String ip) {
        if (ip == null) {
            return false;
        }
        String[] parts = ip.trim().split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            for (int i = 0; i < p.length(); i++) {
                if (p.charAt(i) < '0' || p.charAt(i) > '9') {
                    return false;
                }
            }
            int v;
            try {
                v = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                return false;
            }
            if (v < 0 || v > 255) {
                return false;
            }
        }
        return true;
    }

    /** 私有局域网地址（RFC1918）过滤，避免扫描蜂窝/公网网段。 */
    public static boolean isPrivateIpv4(String ip) {
        if (!isIpv4(ip)) {
            return false;
        }
        String s = ip.trim();
        if (s.startsWith("192.168.") || s.startsWith("10.")) {
            return true;
        }
        if (s.startsWith("172.")) {
            try {
                int second = Integer.parseInt(s.substring(4, s.indexOf('.', 4)));
                return second >= 16 && second <= 31;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /** 从本机 IPv4 计算 /24 网段前缀（如 192.168.1.23 → "192.168.1"），非法返回 null。 */
    public static String prefix24(String ipv4) {
        if (!isIpv4(ipv4)) {
            return null;
        }
        String s = ipv4.trim();
        return s.substring(0, s.lastIndexOf('.'));
    }

    /** 生成 x.x.x.1 ~ x.x.x.254 候选地址（保持顺序去重）。 */
    public static List<String> hostsIn24(String prefix24) {
        List<String> out = new ArrayList<>();
        if (prefix24 == null || prefix24.isEmpty()) {
            return out;
        }
        for (int i = 1; i <= 254; i++) {
            out.add(prefix24 + "." + i);
        }
        return out;
    }

    /** 汇总多个本机地址的私有 /24 网段前缀（去重）。 */
    public static List<String> privatePrefixes(List<String> localIps) {
        Set<String> set = new LinkedHashSet<>();
        if (localIps != null) {
            for (String ip : localIps) {
                if (isPrivateIpv4(ip)) {
                    set.add(prefix24(ip));
                }
            }
        }
        return new ArrayList<>(set);
    }

    /** 解析手动输入的目标地址：支持 192.168.1.5、192.168.1.5:8080 或带 http:// 前缀。 */
    public static String[] parseManualEndpoint(String raw, int defaultPort) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.startsWith("http://")) {
            s = s.substring(7);
        } else if (s.startsWith("https://")) {
            s = s.substring(8);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        String host = s;
        int port = defaultPort;
        int colon = s.lastIndexOf(':');
        if (colon > 0 && s.indexOf(':') == colon) {
            host = s.substring(0, colon).trim();
            String pstr = s.substring(colon + 1).trim();
            try {
                port = Integer.parseInt(pstr);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (!isIpv4(host) || port < 1 || port > 65535) {
            return null;
        }
        return new String[]{host.trim(), String.valueOf(port)};
    }

    public static int parsePort(String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw == null ? "" : raw.trim());
            return (p >= 1 && p <= 65535) ? p : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
