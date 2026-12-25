package com.tangbao.speaker.web;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import com.tangbao.speaker.util.Logs;

/**
 * 局域网 mDNS / Bonjour 广播（_http._tcp. tangbao-speaker），方便浏览器/局域网工具发现无屏设备。
 */
public final class NsdHelper {

    private static final String TAG = "XZNsd";
    private static final String SERVICE_TYPE = "_http._tcp.";
    private static final String SERVICE_NAME = "tangbao-speaker";

    private final Context app;
    private NsdManager nsd;
    private NsdManager.RegistrationListener listener;

    public NsdHelper(Context c) {
        this.app = c.getApplicationContext();
    }

    public synchronized void register(int port) {
        unregister();
        if (port <= 0) {
            return;
        }
        try {
            NsdManager mgr = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
            if (mgr == null) {
                return;
            }
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(SERVICE_NAME);
            info.setServiceType(SERVICE_TYPE);
            info.setPort(port);
            if (Build.VERSION.SDK_INT >= 21) {
                info.setAttribute("product", WebApiHandler.DEVICE_MARKER);
            }

            NsdManager.RegistrationListener l = new NsdManager.RegistrationListener() {
                @Override
                public void onServiceRegistered(NsdServiceInfo nsdServiceInfo) {
                    Logs.i(TAG, "mDNS registered: " + nsdServiceInfo.getServiceName() + " :" + port);
                }

                @Override
                public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    Logs.w(TAG, "mDNS register failed code=" + errorCode);
                }

                @Override
                public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                }

                @Override
                public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                }
            };
            this.nsd = mgr;
            this.listener = l;
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l);
        } catch (Throwable t) {
            Logs.w(TAG, "mDNS unavailable", t);
            listener = null;
        }
    }

    public synchronized void unregister() {
        NsdManager mgr = nsd;
        NsdManager.RegistrationListener l = listener;
        listener = null;
        if (mgr != null && l != null) {
            try {
                mgr.unregisterService(l);
            } catch (Throwable ignored) {
            }
        }
    }
}
