package com.tangbao.speaker.shizuku;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.provider.Settings;

import com.tangbao.speaker.data.Prefs;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * Shizuku UserService 客户端桥接：按需在 Brain 工具线程连接，显式解绑与 destroy；
 * 能力开关只从本机原生设置页修改，Web 端只读状态。所有模型入参先经允许清单/动作映射校验。
 */
public final class ShizukuOps {

    private static volatile ShizukuOps instance;

    public static ShizukuOps get(Context ctx) {
        ShizukuOps local = instance;
        if (local == null) {
            synchronized (ShizukuOps.class) {
                local = instance;
                if (local == null) {
                    local = new ShizukuOps(ctx.getApplicationContext());
                    instance = local;
                }
            }
        }
        return local;
    }

    private final Context app;
    private final Shizuku.UserServiceArgs args;
    private volatile IShizukuExecutor service;
    private volatile boolean binding;
    private volatile CountDownLatch connectLatch = new CountDownLatch(0);

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IShizukuExecutor.Stub.asInterface(binder);
            binding = false;
            connectLatch.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            android.util.Log.w("ShizukuOps", "onServiceDisconnected");
            service = null;
            binding = false;
            connectLatch.countDown();
        }
    };

    private final Shizuku.OnBinderDeadListener binderDead = new Shizuku.OnBinderDeadListener() {
        @Override
        public void onBinderDead() {
            service = null;
            binding = false;
            connectLatch.countDown();
        }
    };

    private ShizukuOps(Context app) {
        this.app = app;
        ComponentName cn = new ComponentName(app.getPackageName(), ShizukuExecutorService.class.getName());
        this.args = new Shizuku.UserServiceArgs(cn)
                .processNameSuffix("privileged")
                .daemon(false)
                .tag("tangbao-privileged-exec")
                .version(1);
        try {
            Shizuku.addBinderDeadListener(binderDead);
        } catch (Throwable ignored) {
        }
    }

    private static final String TAG = "ShizukuOps";
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    public boolean ensureConnected(long timeoutMs) {
        if (BuildVersionGuard.unsupported()) {
            android.util.Log.w(TAG, "unsupported sdk");
            return false;
        }
        if (service != null) return true;
        boolean ping = false;
        int perm = -999;
        try {
            ping = Shizuku.pingBinder();
            perm = Shizuku.checkSelfPermission();
        } catch (Throwable t) {
            android.util.Log.w(TAG, "ping/perm error", t);
            return false;
        }
        if (!ping || perm != PackageManager.PERMISSION_GRANTED) return false;
        CountDownLatch l;
        synchronized (this) {
            if (service != null) return true;
            if (!binding) {
                binding = true;
                connectLatch = new CountDownLatch(1);
                l = connectLatch;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Shizuku.bindUserService(args, conn);
                        } catch (Throwable t) {
                            android.util.Log.w(TAG, "bindUserService threw", t);
                            service = null;
                            binding = false;
                            connectLatch.countDown();
                        }
                    }
                });
            } else {
                l = connectLatch;
            }
        }
        try {
            l.await(Math.max(200L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return service != null;
    }

    public void unbindAll(boolean stopProcess) {
        final IShizukuExecutor s;
        synchronized (this) {
            if (!binding && service == null) {
                // 从未绑定时不发送远端 removeUserService，避免清掉服务端同名 tag 注册表。
                return;
            }
            s = service;
            service = null;
            binding = false;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Shizuku.unbindUserService(args, conn, true);
                } catch (Throwable t) {
                    android.util.Log.w(TAG, "unbind error", t);
                }
                if (stopProcess && s != null) {
                    try {
                        s.destroy();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private boolean isCapOn(String cap) {
        return Prefs.getBool(app, PrivilegedPolicy.PREF_CAP_PREFIX + cap, false);
    }

    private static String err(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg).toString();
        } catch (JSONException e) {
            return "{\"ok\":false}";
        }
    }

    public String bridge(String op, String value) {
        try {
            boolean master = Prefs.getBool(app, ShizukuPolicy.PREFS_KEY, false);
            ShizukuPolicy.Result st = ShizukuBridge.current(app);
            boolean ready = st.serviceAvailable && st.permissionGranted;
            if (op == null) return err("缺少能力操作类型");

            String cap;
            String label;
            int keycode = -1;
            switch (op) {
                case "power":
                    cap = PrivilegedPolicy.CAP_POWER;
                    label = "显示电源控制";
                    if (!PrivilegedPolicy.isPowerAction(value)) return err("不支持的电源动作（仅支持 sleep / lock）");
                    break;
                case "key_nav":
                    cap = PrivilegedPolicy.CAP_NAV;
                    label = "返回/主页按键";
                    keycode = PrivilegedPolicy.navKeycode(value);
                    if (keycode < 0) return err("不支持的导航动作（back / home / recents）");
                    break;
                case "key_media":
                    cap = PrivilegedPolicy.CAP_MEDIA;
                    label = "媒体按键";
                    keycode = PrivilegedPolicy.mediaKeycode(value);
                    if (keycode < 0) return err("不支持的媒体按键动作");
                    break;
                case "key_vol":
                    cap = PrivilegedPolicy.CAP_VOLUME;
                    label = "媒体音量按键";
                    keycode = PrivilegedPolicy.volumeKeycode(value);
                    if (keycode < 0) return err("不支持的音量按键动作");
                    break;
                case "launch":
                    cap = PrivilegedPolicy.CAP_APP_LAUNCH;
                    label = "启动允许清单内应用";
                    String csv = Prefs.getString(app, PrivilegedPolicy.PREF_APP_ALLOWLIST, "");
                    if (!PrivilegedPolicy.isPackageAllowed(value, csv)) {
                        return err("目标应用不在本机允许清单内");
                    }
                    break;
                default:
                    return err("未知的高级能力操作");
            }

            if ("key_vol".equals(op)) {
                // 评估实测：TB320FC ZUI 忽略注入的音量键（input keyevent 24 后各流音量均不变），
                // 改用标准 AudioManager 调整媒体音量并回读真实前后值；仍受本机总开关与 volume 能力开关约束。
                String denyVol = PrivilegedPolicy.denyReason(master, isCapOn(cap), true, label);
                if (denyVol != null) return err(denyVol);
                android.media.AudioManager am = (android.media.AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return err("设备不支持音量控制");
                try {
                    int before = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                    int dir = "volume_up".equals(value) ? android.media.AudioManager.ADJUST_RAISE
                            : ("volume_down".equals(value) ? android.media.AudioManager.ADJUST_LOWER : android.media.AudioManager.ADJUST_TOGGLE_MUTE);
                    am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, dir, 0);
                    int after = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                    return new JSONObject()
                            .put("ok", true)
                            .put("action", value)
                            .put("via", "audio_manager_media_stream")
                            .put("volumeBefore", before)
                            .put("volumeAfter", after)
                            .put("note", "音量静音键为系统切换语义，音量数值不一定变化")
                            .toString();
                } catch (Throwable t) {
                    return err("媒体音量调整失败：" + t.getClass().getSimpleName());
                }
            }

            String deny = PrivilegedPolicy.denyReason(master, isCapOn(cap), ready, label);
            if (deny != null) return err(deny);
            if (!ensureConnected(2500L)) {
                return err("Shizuku 执行服务未连接或连接超时");
            }
            IShizukuExecutor s = service;
            if (s == null) return err("Shizuku 执行服务连接已断开");

            try {
                switch (op) {
                    case "power": {
                        boolean lock = "lock".equalsIgnoreCase(value);
                        int code = lock ? s.execLock() : s.execSleep();
                        return new JSONObject()
                                .put("ok", code == 0)
                                .put("mode", lock ? "lock" : "sleep")
                                .put("exit", code)
                                .put("powerState", s.powerState())
                                .toString();
                    }
                    case "key_nav":
                    case "key_media":
                    case "key_vol": {
                        int code = s.execKey(keycode);
                        return new JSONObject()
                                .put("ok", code == 0)
                                .put("action", value)
                                .put("keycode", keycode)
                                .toString();
                    }
                    case "launch": {
                        Intent li = app.getPackageManager().getLaunchIntentForPackage(value);
                        ComponentName comp = li == null ? null : li.getComponent();
                        if (comp == null || !value.equals(comp.getPackageName())) {
                            return err("该应用在允许清单中但没有可启动的桌面入口");
                        }
                        String flat = comp.flattenToShortString();
                        if (!flat.matches("[A-Za-z0-9_.$/]+")) {
                            return err("组件名格式异常，已拒绝执行");
                        }
                        String out = s.execLaunch(flat);
                        int bar = out.indexOf('|');
                        int exit = bar > 0 ? parseIntSafe(out.substring(0, bar), -9) : -9;
                        String detail = bar >= 0 ? out.substring(bar + 1) : out;
                        boolean ok = exit == 0 && !detail.contains("Error") && !detail.contains("Exception");
                        return new JSONObject()
                                .put("ok", ok)
                                .put("package", value)
                                .put("detail", ok ? "已通过 Shizuku 启动允许清单应用" : detail)
                                .toString();
                    }
                    default:
                        return err("未知能力操作");
                }
            } catch (Throwable remoteErr) {
                service = null;
                return err("调用 Shizuku 执行服务失败（服务可能已断开）：" + remoteErr.getClass().getSimpleName());
            }
        } catch (Throwable t) {
            return err("高级能力执行异常：" + t.getClass().getSimpleName());
        }
    }

    public JSONObject capabilitiesJson() {
        try {
            int allowCount = 0;
            String csv = Prefs.getString(app, PrivilegedPolicy.PREF_APP_ALLOWLIST, "");
            if (csv != null && !csv.trim().isEmpty()) {
                allowCount = csv.split(",").length;
            }
            return new JSONObject()
                    .put("power", isCapOn(PrivilegedPolicy.CAP_POWER))
                    .put("nav", isCapOn(PrivilegedPolicy.CAP_NAV))
                    .put("media", isCapOn(PrivilegedPolicy.CAP_MEDIA))
                    .put("volume", isCapOn(PrivilegedPolicy.CAP_VOLUME))
                    .put("appLaunch", isCapOn(PrivilegedPolicy.CAP_APP_LAUNCH))
                    .put("appAllowlistCount", allowCount)
                    .put("appAllowlist", csv == null ? "" : csv)
                    .put("userServiceConnected", service != null);
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    public String addSystemSettingsToAllowlist() {
        try {
            Intent si = new Intent(Settings.ACTION_SETTINGS);
            android.content.pm.ResolveInfo ri = app.getPackageManager().resolveActivity(si, 0);
            if (ri != null && ri.activityInfo != null && ri.activityInfo.packageName != null) {
                String pkg = ri.activityInfo.packageName;
                if (PrivilegedPolicy.isValidPackageName(pkg)) {
                    String csv = Prefs.getString(app, PrivilegedPolicy.PREF_APP_ALLOWLIST, "");
                    Prefs.setString(app, PrivilegedPolicy.PREF_APP_ALLOWLIST,
                            PrivilegedPolicy.addPackageToCsv(csv, pkg));
                    return pkg;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    /** API<24 不调用 Shizuku 静态方法（与 ShizukuBridge 保持一致）。 */
    private static final class BuildVersionGuard {
        static boolean unsupported() {
            return android.os.Build.VERSION.SDK_INT < 24;
        }
    }
}
