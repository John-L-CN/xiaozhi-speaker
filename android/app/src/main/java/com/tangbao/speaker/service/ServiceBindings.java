package com.tangbao.speaker.service;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Prefs;

/** 一个服务实例只注册一对监听，销毁后忽略已排队的事件。 */
final class ServiceBindings {
    private static final java.util.concurrent.atomic.AtomicInteger ATTACHED = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean attached;
    private final CoreBridge.Listener coreListener;
    private final Prefs.Listener prefsListener;

    ServiceBindings(CoreBridge.Listener onEvent, Prefs.Listener onConfig) {
        coreListener = (type, json) -> {
            if (attached) onEvent.onEvent(type, json);
        };
        prefsListener = cfg -> {
            if (!attached || cfg == null) return;
            CoreBridge.get().setConfig(cfg.toString());
            if (attached) onConfig.onConfigChanged(cfg);
        };
    }

    synchronized void attach() {
        if (attached) return;
        attached = true;
        CoreBridge.get().addListener(coreListener);
        Prefs.addListener(prefsListener);
        ATTACHED.incrementAndGet();
    }

    synchronized void detach() {
        if (!attached) return;
        attached = false;
        CoreBridge.get().removeListener(coreListener);
        Prefs.removeListener(prefsListener);
        ATTACHED.decrementAndGet();
    }

    static int activeCount() {
        return ATTACHED.get();
    }
}
