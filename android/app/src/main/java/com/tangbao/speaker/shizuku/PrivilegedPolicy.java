package com.tangbao.speaker.shizuku;

/** 7.2 / 7.4 高级能力的纯 Java 门控与允许清单策略：默认关闭、逐项开启、固定动作映射，不拼接模型文本。 */
public final class PrivilegedPolicy {

    public static final String CAP_POWER = "power";
    public static final String CAP_NAV = "nav";
    public static final String CAP_MEDIA = "media";
    public static final String CAP_VOLUME = "volume";
    public static final String CAP_APP_LAUNCH = "appLaunch";

    public static final String PREF_CAP_PREFIX = "advanced.caps.";
    public static final String PREF_APP_ALLOWLIST = "advanced.appAllowlist";

    private PrivilegedPolicy() {
    }

    public static int navKeycode(String action) {
        if (action == null) return -1;
        switch (action.trim().toLowerCase()) {
            case "back": return 4;
            case "home": return 3;
            case "recents": return 187;
            default: return -1;
        }
    }

    public static int mediaKeycode(String action) {
        if (action == null) return -1;
        switch (action.trim().toLowerCase()) {
            case "play_pause": return 85;
            case "next": return 87;
            case "prev": return 88;
            default: return -1;
        }
    }

    public static int volumeKeycode(String action) {
        if (action == null) return -1;
        switch (action.trim().toLowerCase()) {
            case "volume_up": return 24;
            case "volume_down": return 25;
            case "volume_mute": return 164;
            default: return -1;
        }
    }

    public static boolean isPowerAction(String action) {
        return "sleep".equalsIgnoreCase(action == null ? "" : action.trim())
                || "lock".equalsIgnoreCase(action == null ? "" : action.trim());
    }

    public static boolean isKeycodeAllowedForService(int keycode) {
        switch (keycode) {
            case 3: case 4: case 24: case 25: case 85:
            case 87: case 88: case 164: case 187:
                return true;
            default:
                return false;
        }
    }

    public static boolean isValidPackageName(String pkg) {
        if (pkg == null || pkg.length() < 3 || pkg.length() > 150) return false;
        if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) return false;
        return true;
    }

    public static boolean isPackageAllowed(String pkg, String csv) {
        if (!isValidPackageName(pkg) || csv == null || csv.trim().isEmpty()) return false;
        for (String item : csv.split(",")) {
            if (pkg.equals(item.trim())) return true;
        }
        return false;
    }

    public static String addPackageToCsv(String csv, String pkg) {
        if (!isValidPackageName(pkg)) return csv == null ? "" : csv;
        if (isPackageAllowed(pkg, csv)) return csv.trim();
        String base = csv == null ? "" : csv.trim();
        return base.isEmpty() ? pkg : base + "," + pkg;
    }

    /** 返回 null 表示允许调用；否则返回给模型的可读拒绝原因。 */
    public static String denyReason(boolean masterEnabled, boolean capEnabled, boolean shizukuReady,
                                   String capabilityName) {
        if (!masterEnabled) return "高级选项（Shizuku）未开启";
        if (!capEnabled) return "该能力（" + capabilityName + "）未在设备设置中开启";
        if (!shizukuReady) return "Shizuku 服务未连接或未授权，请先在设备高级选项中检查";
        return null;
    }
}
