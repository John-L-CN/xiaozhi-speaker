package com.tangbao.cookiehelper;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 局域网音箱发现：并发 /24 子网 TCP/HTTP 探测 + mDNS（NSD _http._tcp）辅助解析。
 * 发现结果统一用 GET /api/auth/status 的音箱身份特征校验，不会把路由器/打印机误判为音箱。
 */
public final class SpeakerScanner {

    public interface Callback {
        void onProgress(String text);

        void onFound(LanSpeaker speaker);

        void onFinished(int totalFound);
    }

    private static final String SERVICE_TYPE = "_http._tcp.";
    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<String> reported = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final List<LanSpeaker> found = Collections.synchronizedList(new ArrayList<LanSpeaker>());

    private volatile boolean cancelled;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener discoveryListener;
    private WifiManager.MulticastLock multicastLock;
    private final ExecutorService resolvePool = Executors.newSingleThreadExecutor();
    private final Set<String> probingHosts = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    public SpeakerScanner(Context ctx) {
        this.app = ctx.getApplicationContext();
    }

    public void cancel() {
        cancelled = true;
        stopNsd();
        try {
            resolvePool.shutdownNow();
        } catch (Throwable ignored) {
        }
    }

    public void start(final int port, final Callback cb) {
        cancelled = false;
        reported.clear();
        found.clear();
        probingHosts.clear();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runScan(port, cb);
            }
        }, "speaker-lan-scan");
        t.start();
    }

    private void runScan(final int port, final Callback cb) {
        acquireMulticastLock();

        // mDNS 发现仅作为补充候选来源（解析后仍需过 HTTP 身份校验）
        startNsd(port, cb);

        List<String> localIps = collectLocalIpv4();
        final List<String> prefixes = NetScanPlan.privatePrefixes(localIps);
        if (prefixes.isEmpty()) {
            postProgress(cb, "未获取到本机 Wi-Fi 局域网地址，请确认手机连着 Wi-Fi，或手动输入音箱 IP");
        } else {
            postProgress(cb, "正在扫描 " + joinPrefixes(prefixes) + "（端口 " + port + "）…");
        }

        ExecutorService pool = Executors.newFixedThreadPool(64);
        try {
            for (String prefix : prefixes) {
                for (String ip : NetScanPlan.hostsIn24(prefix)) {
                    if (cancelled) break;
                    final String host = ip;
                    if (!probingHosts.add(host)) continue;
                    pool.execute(new Runnable() {
                        @Override
                        public void run() {
                            checkOne(host, port, cb);
                        }
                    });
                }
            }
            pool.shutdown();
            pool.awaitTermination(20, TimeUnit.SECONDS);
            // 给 mDNS 解析/回传留一点收尾时间
            long deadline = System.currentTimeMillis() + 2500;
            while (!cancelled && System.currentTimeMillis() < deadline) {
                Thread.sleep(250);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
            stopNsd();
            releaseMulticastLock();
        }
        if (!cancelled) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    cb.onFinished(found.size());
                }
            });
        }
    }

    private void checkOne(String host, int port, final Callback cb) {
        if (cancelled || reported.contains(host + ":" + port)) {
            return;
        }
        LanClient.ProbeResult r = LanClient.probe(host, port, 550);
        if (r.found) {
            deliverFound(new LanSpeaker(host, port, r.model, r.authRequired), cb);
        }
    }

    private void deliverFound(final LanSpeaker sp, final Callback cb) {
        if (cancelled || !reported.add(sp.key())) {
            return;
        }
        found.add(sp);
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!cancelled) {
                    cb.onFound(sp);
                }
            }
        });
    }

    private void startNsd(final int fallbackPort, final Callback cb) {
        try {
            NsdManager mgr = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
            if (mgr == null) return;
            nsd = mgr;
            discoveryListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onDiscoveryStarted(String serviceType) {
                }

                @Override
                public void onServiceFound(NsdServiceInfo serviceInfo) {
                    if (cancelled || serviceInfo == null) return;
                    String type = serviceInfo.getServiceType();
                    if (type != null && type.contains("_http._tcp")) {
                        resolveSerial(serviceInfo, fallbackPort, cb);
                    }
                }

                @Override
                public void onServiceLost(NsdServiceInfo serviceInfo) {
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                }

                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                }
            };
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Throwable ignored) {
        }
    }

    /** Android NSD 同时并发 resolve 容易报 FAILURE_MAX(3)，这里串行解析并直接探测该 IP。 */
    private synchronized void resolveSerial(final NsdServiceInfo info, final int fallbackPort, final Callback cb) {
        if (cancelled || nsd == null || resolvePool.isShutdown()) return;
        resolvePool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final NsdManager mgr = nsd;
                    if (mgr == null || cancelled) return;
                    mgr.resolveService(info, new NsdManager.ResolveListener() {
                        @Override
                        public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                        }

                        @Override
                        public void onServiceResolved(NsdServiceInfo serviceInfo) {
                            InetAddress addr = serviceInfo.getHost();
                            if (addr instanceof Inet4Address) {
                                String host = addr.getHostAddress();
                                int p = serviceInfo.getPort() > 0 ? serviceInfo.getPort() : fallbackPort;
                                checkOne(host, p, cb);
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void stopNsd() {
        NsdManager mgr = nsd;
        NsdManager.DiscoveryListener l = discoveryListener;
        discoveryListener = null;
        nsd = null;
        if (mgr != null && l != null) {
            try {
                mgr.stopServiceDiscovery(l);
            } catch (Throwable ignored) {
            }
        }
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) app.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("tangbao-cookie-helper-nsd");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Throwable ignored) {
        }
        multicastLock = null;
    }

    private List<String> collectLocalIpv4() {
        List<String> ips = new ArrayList<>();
        // 优先 LinkProperties（Android 8+ 无需定位权限即可读取本机接口 IP）
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.Network[] networks = cm.getAllNetworks();
                for (android.net.Network n : networks) {
                    LinkProperties lp = cm.getLinkProperties(n);
                    if (lp == null) continue;
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress a = la.getAddress();
                        if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                            ips.add(a.getHostAddress());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        ips.add(a.getHostAddress());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return ips;
    }

    private static String joinPrefixes(List<String> prefixes) {
        StringBuilder sb = new StringBuilder();
        for (String p : prefixes) {
            if (sb.length() > 0) sb.append("、");
            sb.append(p).append(".0/24");
        }
        return sb.toString();
    }

    private void postProgress(final Callback cb, final String text) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!cancelled) cb.onProgress(text);
            }
        });
    }
}
