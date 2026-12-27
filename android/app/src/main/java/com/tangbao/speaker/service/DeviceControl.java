package com.tangbao.speaker.service;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.ui.HomeActivity;
import com.tangbao.speaker.util.Logs;

import java.util.List;
import java.util.Locale;

/**
 * 设备控制：亮度、屏幕开关、打开/关闭应用。
 *
 * <p>亮度落在 {@code ui.brightness}（首页窗口级 screenBrightness，无需 WRITE_SETTINGS）；
 * 屏幕开关用广播通知首页进入黑屏模式/唤醒；应用按桌面启动器标签或常见别名解析，
 * 关闭应用先回桌面再尽力结束其后台进程（系统不允许普通应用强杀前台进程）。
 */
public final class DeviceControl {

    private static final String TAG = "XZDevice";
    private static final float MIN_BRIGHTNESS = 0.05f;
    private static final float MAX_BRIGHTNESS = 1.0f;

    /** 语音请求熄屏后等待系统管理员授权确认的截止时刻（超时作废，避免以后误熄屏）。 */
    private static volatile long pendingLockUntil;

    private DeviceControl() {
    }

    public static ComponentName adminComponent(Context c) {
        return new ComponentName(c, ScreenLockAdmin.class);
    }

    public static boolean isAdminActive(Context c) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isAdminActive(adminComponent(c));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 激活设备管理员页的 Intent：严禁带 FLAG_ACTIVITY_NEW_TASK——Android 15 DeviceAdminAdd
     * 检测到 NEW_TASK 会直接报「Cannot start ADD_DEVICE_ADMIN as a new task」并立即 finish（只闪一下）。
     */
    public static Intent adminIntent(Context c) {
        Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
        i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent(c));
        i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "仅用于「关闭屏幕」语音指令：允许糖包音箱立即熄灭并锁定屏幕。");
        return i;
    }

    /** 打开系统的「激活设备管理员」确认页（只需确认一次，仅授予强制锁屏权限）。 */
    public static boolean requestAdmin(Context c) {
        try {
            ensureLifecycleTracker(c);
            wakeDisplay(c);
            Handler main = new Handler(Looper.getMainLooper());
            main.post(new Runnable() {
                @Override
                public void run() {
                    launchAdminStep(c.getApplicationContext(), 0);
                }
            });
            return true;
        } catch (Throwable t) {
            Logs.w(TAG, "request device admin failed", t);
            return false;
        }
    }

    private static void launchAdminStep(final Context app, final int attempt) {
        final Handler main = new Handler(Looper.getMainLooper());
        Activity fg = currentForegroundActivity();
        if (fg != null && !fg.isFinishing()) {
            try {
                fg.startActivity(adminIntent(app));
                return;
            } catch (Throwable t) {
                Logs.w(TAG, "admin start from foreground activity failed", t);
            }
        }
        if (fg == null && attempt == 0) {
            // 用户刚点屏唤醒，Activity.onResume 回调可能还在排队：150ms 后再查一次，避免误走跳板。
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    launchAdminStep(app, 1);
                }
            }, 150L);
            return;
        }
        try {
            Intent it = new Intent(app, com.tangbao.speaker.ui.ScreenAdminActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            app.startActivity(it);
        } catch (Throwable t) {
            Logs.w(TAG, "admin trampoline start failed", t);
        }
    }

    private static java.lang.ref.WeakReference<Activity> resumedActivity =
            new java.lang.ref.WeakReference<>(null);
    private static boolean lifecycleTracked;

    /** 在 Application.onCreate 注册一次，记录当前前台 Activity 供拉起系统权限/管理员页使用。 */
    public static void ensureLifecycleTracker(Context c) {
        if (c == null) {
            return;
        }
        Context app = c.getApplicationContext();
        synchronized (DeviceControl.class) {
            if (lifecycleTracked || !(app instanceof android.app.Application)) {
                return;
            }
            lifecycleTracked = true;
            ((android.app.Application) app).registerActivityLifecycleCallbacks(
                    new android.app.Application.ActivityLifecycleCallbacks() {
                        @Override
                        public void onActivityCreated(Activity activity, android.os.Bundle savedInstanceState) {
                        }

                        @Override
                        public void onActivityStarted(Activity activity) {
                        }

                        @Override
                        public void onActivityResumed(Activity activity) {
                            resumedActivity = new java.lang.ref.WeakReference<>(activity);
                        }

                        @Override
                        public void onActivityPaused(Activity activity) {
                            if (resumedActivity.get() == activity) {
                                resumedActivity = new java.lang.ref.WeakReference<>(null);
                            }
                        }

                        @Override
                        public void onActivityStopped(Activity activity) {
                        }

                        @Override
                        public void onActivitySaveInstanceState(Activity activity, android.os.Bundle outState) {
                        }

                        @Override
                        public void onActivityDestroyed(Activity activity) {
                        }
                    });
        }
    }

    private static Activity currentForegroundActivity() {
        Activity a = resumedActivity.get();
        if (a == null || a.isFinishing()) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= 17 && a.isDestroyed()) {
            return null;
        }
        return a;
    }

    /**
     * 真正熄屏：通过设备管理员 {@code lockNow()} 立即锁屏息屏。
     * 还没激活管理员时自动拉起系统确认页并返回 false；确认后自动执行本次熄屏。
     */
    public static boolean screenOff(Context c) {
        if (isAdminActive(c)) {
            try {
                DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
                if (dpm != null) {
                    pendingLockUntil = 0L;
                    dpm.lockNow();
                    return true;
                }
            } catch (Throwable t) {
                Logs.w(TAG, "lockNow failed", t);
            }
        }
        pendingLockUntil = SystemClock.elapsedRealtime() + 60_000L;
        if (!requestAdmin(c)) {
            pendingLockUntil = 0L;
        }
        return false;
    }

    static void onAdminEnabled(Context c) {
        if (pendingLockUntil == 0L || SystemClock.elapsedRealtime() > pendingLockUntil) {
            pendingLockUntil = 0L;
            return;
        }
        pendingLockUntil = 0L;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    DevicePolicyManager dpm = (DevicePolicyManager) c.getApplicationContext()
                            .getSystemService(Context.DEVICE_POLICY_SERVICE);
                    if (dpm != null && dpm.isAdminActive(adminComponent(c))) {
                        dpm.lockNow();
                    }
                } catch (Throwable t) {
                    Logs.w(TAG, "pending lockNow failed", t);
                }
            }
        }, 350L);
    }

    static void onAdminDisabled() {
        pendingLockUntil = 0L;
    }

    public static float configuredBrightness(Context c) {
        float b = Prefs.getFloat(c, "ui.brightness", 0.85f);
        return Math.max(MIN_BRIGHTNESS, Math.min(MAX_BRIGHTNESS, b));
    }

    public static int currentBrightnessPercent(Context c) {
        return Math.round(configuredBrightness(c) * 100f);
    }

    /** 设置亮度百分比（0~100，实际最低 5%）。返回实际生效的百分比。 */
    public static int setBrightness(Context c, int percent) {
        int p = Math.max(5, Math.min(100, percent));
        float b = Math.max(MIN_BRIGHTNESS, Math.min(MAX_BRIGHTNESS, p / 100f));
        try {
            Prefs.patch(c, "{\"ui\":{\"brightness\":"
                    + String.format(Locale.US, "%.3f", b) + "}}");
        } catch (Throwable t) {
            Logs.w(TAG, "save brightness failed", t);
        }
        return Math.round(b * 100f);
    }

    public static int adjustBrightness(Context c, boolean up) {
        int cur = currentBrightnessPercent(c);
        return setBrightness(c, up ? cur + 10 : cur - 10);
    }

    /** 打开屏幕：唤醒真实显示并拉起首页（配合锁屏/息屏后的解锁显示）。 */
    public static void screenOn(Context c) {
        wakeDisplay(c);
        bringHomeToFront(c);
    }

    private static void bringHomeToFront(Context c) {
        try {
            Intent i = new Intent(c, HomeActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            c.startActivity(i);
        } catch (Throwable t) {
            Logs.w(TAG, "bring home to front failed", t);
        }
    }

    @SuppressWarnings("deprecation")
    private static void wakeDisplay(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "tangbao:screen_on");
                wl.acquire(4000L);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "wake display failed", t);
        }
    }

    // ---------------------------------------------------------------- 应用

    static final class AppTarget {
        final String label;
        final String packageName;

        AppTarget(String label, String packageName) {
            this.label = label;
            this.packageName = packageName;
        }
    }

    /** 打开应用：按包名/标签/别名解析并启动；返回可直接播报的中文结果。 */
    public static String openApp(Context c, String rawName) {
        String query = displayName(rawName);
        if (query.length() == 0) {
            return "要打开哪个应用？可以说打开设置、打开相机、打开微信";
        }
        AppTarget t = resolveApp(c, rawName);
        if (t == null) {
            return "没有找到叫「" + query + "」的应用";
        }
        try {
            Intent li = c.getPackageManager().getLaunchIntentForPackage(t.packageName);
            if (li == null) {
                return "「" + t.label + "」没有可启动的界面";
            }
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(li);
            return "已打开" + t.label;
        } catch (Throwable e) {
            Logs.w(TAG, "open app failed: " + t.packageName, e);
            return "打开「" + t.label + "」失败";
        }
    }

    /** 关闭应用并回桌面；name 为空表示直接回桌面。 */
    public static String closeApp(Context c, String rawName) {
        String query = displayName(rawName);
        goHome(c);
        if (query.length() == 0) {
            return "已回到桌面";
        }
        AppTarget t = resolveApp(c, rawName);
        if (t == null) {
            return "没有找到叫「" + query + "」的应用，已回到桌面";
        }
        if (c.getPackageName().equals(t.packageName)) {
            return "已回到桌面，糖包音箱仍在后台待命";
        }
        final String pkg = t.packageName;
        // 先离开它成为后台，再尽力结束后台进程；系统可能自动拉起前台服务，属正常限制。
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) {
                        am.killBackgroundProcesses(pkg);
                    }
                } catch (Throwable ignored) {
                }
            }
        }, 350L);
        return "已关闭" + t.label;
    }

    private static void goHome(Context c) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(home);
        } catch (Throwable t) {
            Logs.w(TAG, "go home failed", t);
        }
    }

    private static String displayName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        for (String v : new String[]{"请帮我", "帮我", "请", "打开", "启动", "运行", "进入", "关闭", "关掉", "退出", "结束"}) {
            if (s.startsWith(v)) {
                s = s.substring(v.length()).trim();
            }
        }
        for (String suf : new String[]{"应用程序", "应用软件", "应用", "软件", "APP", "App", "app", "程序", "吧", "一下"}) {
            if (s.endsWith(suf) && s.length() > suf.length()) {
                s = s.substring(0, s.length() - suf.length()).trim();
            }
        }
        return s;
    }

    static AppTarget resolveApp(Context c, String rawName) {
        PackageManager pm = c.getPackageManager();
        if (pm == null) {
            return null;
        }
        String q = displayName(rawName);
        if (q.length() == 0) {
            return null;
        }
        if (q.indexOf('.') >= 0) {
            Intent li = pm.getLaunchIntentForPackage(q);
            if (li != null) {
                String label = q;
                try {
                    CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(q, 0));
                    if (cs != null && cs.length() > 0) {
                        label = cs.toString();
                    }
                } catch (Throwable ignored) {
                }
                return new AppTarget(label, q);
            }
        }
        List<ResolveInfo> apps = null;
        try {
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            apps = pm.queryIntentActivities(main, 0);
        } catch (Throwable t) {
            Logs.w(TAG, "query launcher apps failed", t);
        }
        if (apps == null || apps.isEmpty()) {
            return null;
        }
        String qNorm = norm(q);
        // 1) 标签精确匹配
        for (ResolveInfo ri : apps) {
            if (ri == null || ri.activityInfo == null) {
                continue;
            }
            String label = labelOf(pm, ri);
            if (norm(label).equals(qNorm)) {
                return new AppTarget(label, ri.activityInfo.packageName);
            }
        }
        // 2) 常见别名 → 包名候选
        String[] cands = aliasPackages(qNorm);
        if (cands.length > 0) {
            for (String cand : cands) {
                for (ResolveInfo ri : apps) {
                    if (ri == null || ri.activityInfo == null) {
                        continue;
                    }
                    String pkg = ri.activityInfo.packageName;
                    if (pkg != null && (pkg.equals(cand) || pkg.startsWith(cand + ".")
                            || pkg.contains(cand))) {
                        return new AppTarget(labelOf(pm, ri), pkg);
                    }
                }
            }
        }
        // 3) 标签包含匹配（短查询优先，避免"设置"误命中奇怪应用）
        if (qNorm.length() >= 2) {
            for (ResolveInfo ri : apps) {
                if (ri == null || ri.activityInfo == null) {
                    continue;
                }
                String label = labelOf(pm, ri);
                String ln = norm(label);
                if (ln.length() > 0 && (ln.contains(qNorm) || qNorm.contains(ln))) {
                    return new AppTarget(label, ri.activityInfo.packageName);
                }
            }
        }
        return null;
    }

    private static String labelOf(PackageManager pm, ResolveInfo ri) {
        try {
            CharSequence cs = ri.loadLabel(pm);
            if (cs != null && cs.length() > 0) {
                return cs.toString();
            }
        } catch (Throwable ignored) {
        }
        return ri.activityInfo.packageName;
    }

    private static String norm(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!Character.isWhitespace(ch)) {
                sb.append(Character.toLowerCase(ch));
            }
        }
        return sb.toString();
    }

    private static String[] aliasPackages(String q) {
        String[][] table = {
                {"设置", "系统设置", "settings", "com.android.settings"},
                {"相机", "照相机", "camera", "com.android.camera", "com.google.android.GoogleCamera"},
                {"浏览器", "browser", "com.android.chrome", "com.android.browser", "com.tencent.mtt"},
                {"相册", "图库", "gallery", "photos", "com.android.gallery3d", "com.google.android.apps.photos"},
                {"时钟", "闹钟", "clock", "com.android.deskclock"},
                {"日历", "calendar", "com.android.calendar"},
                {"计算器", "calculator", "com.android.calculator2"},
                {"文件管理", "文件", "file", "files", "com.android.documentsui"},
                {"微信", "wechat", "com.tencent.mm"},
                {"qq", "com.tencent.mobileqq"},
                {"哔哩哔哩", "b站", "bilibili", "tv.danmaku.bili"},
                {"抖音", "douyin", "com.ss.android.ugc.aweme"},
                {"爱奇艺", "iqiyi", "com.qiyi.video"},
                {"腾讯视频", "com.tencent.qqlive"},
                {"优酷", "youku", "com.youku.phone"},
                {"网易云音乐", "com.netease.cloudmusic"},
                {"qq音乐", "com.tencent.qqmusic"},
                {"酷狗音乐", "com.kugou.android"},
                {"高德地图", "高德", "高德导航", "com.autonavi.minimap"},
                {"百度地图", "com.baidu.BaiduMap"},
                {"地图", "com.autonavi.minimap", "com.baidu.BaiduMap", "com.google.android.apps.maps"},
                {"电话", "拨号", "dialer", "com.android.dialer"},
                {"信息", "短信", "messaging", "com.android.mms", "com.android.messaging"},
                {"联系人", "通讯录", "contacts", "com.android.contacts"},
                {"录音机", "com.android.soundrecorder"},
                {"收音机", "fmradio", "com.android.fmradio"},
                {"应用商店", "软件商店", "com.android.vending", "com.xiaomi.market", "com.huawei.appmarket"},
                {"邮件", "email", "com.android.email", "com.google.android.gm"},
                {"便签", "备忘录", "notes", "com.android.notes"},
        };
        for (String[] row : table) {
            boolean hit = false;
            for (int i = 0; i < row.length; i++) {
                String key = norm(row[i]);
                if (q.equals(key) || q.contains(key)) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                // 最后一个/几个是包名；中文别名之后以字母开头的视为包名
                java.util.ArrayList<String> pkgs = new java.util.ArrayList<String>();
                for (int i = 0; i < row.length; i++) {
                    String v = row[i];
                    if (v.length() > 0 && v.charAt(0) >= 'a' && v.charAt(0) <= 'z') {
                        pkgs.add(v);
                    }
                }
                if (!pkgs.isEmpty()) {
                    return pkgs.toArray(new String[0]);
                }
            }
        }
        return new String[0];
    }
}
