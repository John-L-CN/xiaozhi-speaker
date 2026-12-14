package com.xiaozhi.speaker.web;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;

/**
 * 局域网 IP 枚举与访问 URL 拼装工具（纯 Java）。
 */
public final class NetUtil {

    private NetUtil() {
    }

    /** 枚举本机可用的 IPv4 地址（优先 Wi-Fi / 有线网卡与常见私网网段）。 */
    public static List<String> localIpv4List() {
        List<Candidate> cands = new ArrayList<Candidate>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                try {
                    if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) {
                        continue;
                    }
                } catch (Throwable ignored) {
                    continue;
                }
                String ifName = nif.getName() == null ? "" : nif.getName().toLowerCase(java.util.Locale.US);
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()
                            || addr.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.length() == 0) {
                        continue;
                    }
                    cands.add(new Candidate(ip, score(ifName, ip)));
                }
            }
        } catch (Throwable ignored) {
        }
        Collections.sort(cands, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return b.score - a.score;
            }
        });
        List<String> out = new ArrayList<String>();
        for (Candidate c : cands) {
            if (!out.contains(c.ip)) {
                out.add(c.ip);
            }
        }
        return out;
    }

    /** 生成可访问的完整 URL 列表（无局域网 IP 时兜底 127.0.0.1 供 ADB forward）。 */
    public static List<String> urls(int port) {
        int p = port <= 0 ? 8080 : port;
        List<String> ips = localIpv4List();
        List<String> out = new ArrayList<String>();
        for (String ip : ips) {
            out.add("http://" + ip + ":" + p);
        }
        if (out.isEmpty()) {
            out.add("http://127.0.0.1:" + p);
        }
        return out;
    }

    public static String primaryUrl(int port) {
        List<String> list = urls(port);
        return list.isEmpty() ? "" : list.get(0);
    }

    private static int score(String ifName, String ip) {
        int s = 0;
        if (ifName.startsWith("wlan")) {
            s += 100;
        } else if (ifName.startsWith("eth") || ifName.startsWith("en")) {
            s += 90;
        } else if (ifName.startsWith("ap") || ifName.startsWith("softap")) {
            s += 60;
        } else if (ifName.contains("tun") || ifName.contains("ppp") || ifName.contains("rmnet")) {
            s -= 50;
        }
        if (ip.startsWith("192.168.")) {
            s += 40;
        } else if (ip.startsWith("10.")) {
            s += 30;
        } else if (ip.startsWith("172.")) {
            s += 20;
        }
        return s;
    }

    private static final class Candidate {
        final String ip;
        final int score;

        Candidate(String ip, int score) {
            this.ip = ip;
            this.score = score;
        }
    }
}
