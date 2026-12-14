package com.xiaozhi.speaker.util;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.provider.Settings;

/**
 * 系统桌面接管工具：通过切换 {@code .LauncherHomeAlias} 组件启用状态控制是否响应
 * {@link Intent#CATEGORY_HOME}，安全可逆且不受 R8 类名混淆影响。
 */
public final class LauncherHelper {

    private static final String ALIAS_SUFFIX = ".LauncherHomeAlias";

    private LauncherHelper() {
    }

    private static ComponentName aliasComponent(Context c) {
        return new ComponentName(c.getPackageName(), c.getPackageName() + ALIAS_SUFFIX);
    }

    /** 是否已开启桌面接管（Manifest 别名组件处于启用态）。 */
    public static boolean isLauncherEnabled(Context c) {
        if (c == null) {
            return false;
        }
        try {
            PackageManager pm = c.getPackageManager();
            int state = pm.getComponentEnabledSetting(aliasComponent(c));
            return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 启用或关闭桌面接管组件（关闭时系统自动交还原桌面）。 */
    public static void setLauncherEnabled(Context c, boolean enable) {
        if (c == null) {
            return;
        }
        try {
            PackageManager pm = c.getPackageManager();
            int next = enable
                    ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            pm.setComponentEnabledSetting(aliasComponent(c), next, PackageManager.DONT_KILL_APP);
        } catch (Throwable ignored) {
        }
    }

    /** 本应用是否已被系统设为当前默认桌面。 */
    public static boolean isDefaultLauncher(Context c) {
        if (c == null || !isLauncherEnabled(c)) {
            return false;
        }
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo info = c.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (info == null || info.activityInfo == null) {
                return false;
            }
            return c.getPackageName().equals(info.activityInfo.packageName);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 打开系统「默认主屏幕 / 桌面选择」页；不支持的 ROM 自动降级为 Home 选择器。 */
    public static boolean openHomeChooser(Context c) {
        if (c == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                Intent i = new Intent(Settings.ACTION_HOME_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
                return true;
            } catch (Throwable ignored) {
            }
        }
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            Intent chooser = Intent.createChooser(home, "选择默认桌面");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(chooser);
            return true;
        } catch (Throwable ignored) {
        }
        return false;
    }
}
