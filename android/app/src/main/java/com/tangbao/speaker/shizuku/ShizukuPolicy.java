package com.tangbao.speaker.shizuku;

/**
 * 7.1 高级选项与 Shizuku 状态判定。纯 Java 实现，不依赖 Android 或 Shizuku 运行时，便于 JVM 单测。
 * 默认关闭；只有开关开启且服务可用、已授权时，usable 才为 true。
 */
public final class ShizukuPolicy {

    public static final String PREFS_KEY = "advanced.shizuku.enabled";
    public static final String PREFS_REQUESTED_ONCE = "advanced.shizuku.requestedOnce";

    public static final String OFF = "off";
    public static final String UNSUPPORTED_SDK = "unsupported_sdk";
    public static final String SERVICE_UNAVAILABLE = "service_unavailable";
    public static final String UNSUPPORTED_PRE_V11 = "unsupported_pre_v11";
    public static final String NEED_PERMISSION = "need_permission";
    public static final String PERMISSION_DENIED = "permission_denied";
    public static final String READY = "ready";

    private ShizukuPolicy() {
    }

    public static final class Facts {
        public boolean enabled;
        public int sdkInt = 24;
        public boolean binderAlive;
        public boolean preV11;
        public boolean permissionGranted;
        public boolean shouldShowRationale;
        public boolean requestedOnce;
        public int uid = -1;
        public int apiVersion = -1;
    }

    public static final class Result {
        public final String code;
        public final String label;
        public final String detail;
        public final String privilege;
        public final String identityLabel;
        public final boolean serviceAvailable;
        public final boolean permissionGranted;
        public final boolean canRequestPermission;
        public final boolean canOpenRevoke;
        public final boolean usable;

        Result(String code, String label, String detail, String privilege, String identityLabel,
               boolean serviceAvailable, boolean permissionGranted, boolean canRequestPermission,
               boolean canOpenRevoke, boolean usable) {
            this.code = code;
            this.label = label;
            this.detail = detail;
            this.privilege = privilege;
            this.identityLabel = identityLabel;
            this.serviceAvailable = serviceAvailable;
            this.permissionGranted = permissionGranted;
            this.canRequestPermission = canRequestPermission;
            this.canOpenRevoke = canOpenRevoke;
            this.usable = usable;
        }
    }

    public static Result evaluate(Facts f) {
        String privilege = privilegeOf(f.uid);
        String identity = identityOf(f.uid, f.permissionGranted);
        if (!f.enabled) {
            return new Result(OFF, "已关闭（默认）",
                    "高级选项未开启；Shizuku 服务" + (f.binderAlive ? "运行中" : "未连接")
                            + "，基础音箱功能不受影响",
                    privilege, identity, f.binderAlive, false, false, f.binderAlive, false);
        }
        if (f.sdkInt < 24) {
            return new Result(UNSUPPORTED_SDK, "当前设备系统过低",
                    "Shizuku 13 需要 Android 7.0（API 24）及以上，当前 API " + f.sdkInt,
                    privilege, identity, f.binderAlive, false, false, f.binderAlive, false);
        }
        if (!f.binderAlive) {
            return new Result(SERVICE_UNAVAILABLE, "Shizuku 服务不可用",
                    "未连接到 Shizuku Binder；若已安装请先激活并启动 Shizuku 服务，未安装请先安装 Shizuku",
                    privilege, identity, false, false, false, false, false);
        }
        if (f.preV11) {
            return new Result(UNSUPPORTED_PRE_V11, "Shizuku 版本过旧",
                    "Shizuku 服务端版本低于 v11，请升级 Shizuku 后重试",
                    privilege, identity, true, false, false, true, false);
        }
        if (f.permissionGranted) {
            return new Result(READY, "已授权 · 可调用 Shizuku",
                    "服务运行中，授权身份：" + identity + "；后续高权限能力仍需逐项开启",
                    privilege, identity, true, true, false, true, true);
        }
        if (!f.shouldShowRationale && f.requestedOnce) {
            // Shizuku 在管理页撤销授权后同样返回 rationale=false，不能误判为系统级永久拒绝；仍可重新调起授权弹窗
            return new Result(PERMISSION_DENIED, "服务运行中 · 当前未授权",
                    "上次授权被拒绝或已在 Shizuku 中撤销，可重新点击申请授权，或在 Shizuku「应用管理」中勾选",
                    privilege, identity, true, false, true, true, false);
        }
        return new Result(NEED_PERMISSION, "服务运行中 · 待授权",
                "尚未授予 Shizuku 权限，可点击「申请 Shizuku 授权」在系统弹窗中确认",
                privilege, identity, true, false, true, true, false);
    }

    private static String privilegeOf(int uid) {
        if (uid == 0) return "root";
        if (uid == 2000) return "adb";
        if (uid >= 10000) return "app";
        return "unknown";
    }

    private static String identityOf(int uid, boolean granted) {
        if (uid == 0) return "Root (UID 0)";
        if (uid == 2000) return "ADB Shell (UID 2000)";
        if (uid >= 0) return "UID " + uid;
        return granted ? "已授权（UID 读取失败）" : "未知（未授权或服务未连接）";
    }
}
