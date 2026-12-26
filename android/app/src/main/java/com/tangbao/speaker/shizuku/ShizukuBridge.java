package com.tangbao.speaker.shizuku;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import com.tangbao.speaker.data.Prefs;

import org.json.JSONException;
import org.json.JSONObject;

import rikka.shizuku.Shizuku;

/**
 * Shizuku 运行时信息采集与入口跳转；所有 Binder 调用均先确认存活并捕获异常。
 * 不调用 getPackageInfo / getLaunchIntentForPackage 查询应用列表，避免触发 ROM 的「读取应用列表」权限弹窗；
 * 跳转 Shizuku 使用显式 ComponentName，未安装时由 startActivity 抛异常并在页面内提示。
 */
public final class ShizukuBridge {

    public static final String MANAGER_PACKAGE = "moe.shizuku.privileged.api";
    public static final String MANAGER_MAIN_CLASS = "moe.shizuku.manager.MainActivity";

    private ShizukuBridge() {
    }

    public static ShizukuPolicy.Result current(Context ctx) {
        ShizukuPolicy.Facts f = new ShizukuPolicy.Facts();
        f.enabled = Prefs.getBool(ctx, ShizukuPolicy.PREFS_KEY, false);
        f.sdkInt = Build.VERSION.SDK_INT;
        f.requestedOnce = Prefs.getBool(ctx, ShizukuPolicy.PREFS_REQUESTED_ONCE, false);
        f.binderAlive = f.sdkInt >= 24 && safePing();
        if (f.binderAlive) {
            try {
                f.preV11 = Shizuku.isPreV11();
            } catch (Throwable ignored) {
            }
            if (!f.preV11) {
                f.permissionGranted = safePermissionGranted();
                if (!f.permissionGranted) {
                    f.shouldShowRationale = safeRationale();
                }
                f.uid = safeUid();
                f.apiVersion = safeApiVersion();
            }
        }
        return ShizukuPolicy.evaluate(f);
    }

    public static void markRequestedOnce(Context ctx) {
        Prefs.setBool(ctx, ShizukuPolicy.PREFS_REQUESTED_ONCE, true);
    }

    public static JSONObject statusJson(Context ctx) throws JSONException {
        ShizukuPolicy.Result r = current(ctx);
        JSONObject o = new JSONObject();
        o.put("enabled", Prefs.getBool(ctx, ShizukuPolicy.PREFS_KEY, false));
        o.put("code", r.code);
        o.put("label", r.label);
        o.put("detail", r.detail);
        o.put("serviceAvailable", r.serviceAvailable);
        o.put("permissionGranted", r.permissionGranted);
        o.put("privilege", r.privilege);
        o.put("identityLabel", r.identityLabel);
        o.put("canRequestPermission", r.canRequestPermission);
        o.put("canOpenRevoke", r.canOpenRevoke);
        o.put("usable", r.usable);
        o.put("sdkInt", Build.VERSION.SDK_INT);
        o.put("secondMethodLabel", "第二种授权方式待负责人确认后开放");
        o.put("capabilities", ShizukuOps.get(ctx).capabilitiesJson());
        return o;
    }

    /** 通过显式组件名打开 Shizuku 主界面；未安装或被 ROM 拦截时返回 false。 */
    public static boolean openManager(Context ctx) {
        Intent it = new Intent();
        it.setComponent(new ComponentName(MANAGER_PACKAGE, MANAGER_MAIN_CLASS));
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(it);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean safePing() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean safePermissionGranted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean safeRationale() {
        try {
            return Shizuku.shouldShowRequestPermissionRationale();
        } catch (Throwable t) {
            return false;
        }
    }

    private static int safeUid() {
        try {
            return Shizuku.getUid();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int safeApiVersion() {
        try {
            return Shizuku.getVersion();
        } catch (Throwable t) {
            return -1;
        }
    }
}
