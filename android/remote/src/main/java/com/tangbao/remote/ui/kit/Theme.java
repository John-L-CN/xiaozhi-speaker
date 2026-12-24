package com.tangbao.remote.ui.kit;

import android.app.Activity;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

// 遥控器主题偏好独立存于 SharedPreferences（与音箱模块解耦）

/** 全局视觉令牌：极简苹果风浅色/深色双主题（无毛玻璃与高开销阴影，低配老设备流畅运行）。 */
public final class Theme {

    private Theme() {
    }

    private static volatile boolean dark = false;

    // ---- 颜色令牌（随主题实时切换） ----
    public static int BG = 0xFF000000;
    public static int BG_ELEV = 0xFF111113;
    public static int CARD = 0xFF1C1C1E;
    public static int CARD_HI = 0xFF262629;
    public static int CARD_ALT = 0xFF2C2C2E;
    public static int CARD_PRESS = 0xFF3A3A3C;
    public static int STROKE = 0xFF2E2E32;
    public static int STROKE_STRONG = 0xFF424248;
    public static int HAIRLINE = 0x1FFFFFFF;
    public static int PRESS_OVERLAY = 0x1FFFFFFF;
    public static int CONTROL_BG = 0xFF262629;
    public static int CONTROL_PILL = 0xFF3A3A3C;
    public static int SWITCH_OFF = 0xFF39393D;
    public static int KNOB = 0xFFFFFFFF;
    public static int TEXT = 0xFFF5F5F7;
    public static int TEXT_DIM = 0xFFA1A1A6;
    public static int TEXT_FAINT = 0xFF6E6E73;
    public static int ACCENT = 0xFF0A84FF;
    public static int ACCENT_DIM = 0x260A84FF;
    public static int GREEN = 0xFF30D158;
    public static int ORANGE = 0xFFFF9F0A;
    public static int RED = 0xFFFF453A;
    public static int PURPLE = 0xFFBF5AF2;
    public static int YELLOW = 0xFFFFD60A;

    static {
        // 默认必须是浅色：即使某些视图在 Theme.apply 之前被构造，也不会先画出深色一帧。
        applyLight();
    }

    // ---- 尺寸（dp） ----
    public static final float R_CARD = 16f;
    public static final float R_SHEET = 24f;
    public static final float R_PILL = 999f;
    public static final float PAGE_PAD = 16f;
    public static final float ROW_H = 54f;
    public static final float GAP = 14f;

    // ---- 字号（sp） ----
    public static final float T_HERO = 96f;
    public static final float T_TITLE = 26f;
    public static final float T_HEAD = 17f;
    public static final float T_BODY = 15f;
    public static final float T_SUB = 13f;
    public static final float T_TINY = 11f;

    // ---- 动效 ----
    public static final int DUR_FAST = 140;
    public static final int DUR = 220;
    public static final int DUR_SLOW = 340;

    private static float density = -1f;
    private static float scaled = -1f;

    public static void apply(Context c) {
        String theme = "light";
        if (c != null) {
            theme = c.getApplicationContext()
                    .getSharedPreferences("tangbao_remote_prefs", Context.MODE_PRIVATE)
                    .getString("ui.theme", "light");
        }
        if ("dark".equals(theme)) {
            applyDark();
        } else {
            applyLight();
        }
    }

    public static void applyDark() {
        dark = true;
        BG = 0xFF000000;
        BG_ELEV = 0xFF111113;
        CARD = 0xFF1C1C1E;
        CARD_HI = 0xFF262629;
        CARD_ALT = 0xFF2C2C2E;
        CARD_PRESS = 0xFF3A3A3C;
        STROKE = 0xFF2E2E32;
        STROKE_STRONG = 0xFF44444A;
        HAIRLINE = 0x1FFFFFFF;
        PRESS_OVERLAY = 0x1FFFFFFF;
        CONTROL_BG = 0xFF262629;
        CONTROL_PILL = 0xFF3A3A3C;
        SWITCH_OFF = 0xFF39393D;
        KNOB = 0xFFFFFFFF;
        TEXT = 0xFFF5F5F7;
        TEXT_DIM = 0xFFA1A1A6;
        TEXT_FAINT = 0xFF6E6E73;
        ACCENT = 0xFF0A84FF;
        ACCENT_DIM = 0x260A84FF;
        GREEN = 0xFF30D158;
        ORANGE = 0xFFFF9F0A;
        RED = 0xFFFF453A;
        PURPLE = 0xFFBF5AF2;
        YELLOW = 0xFFFFD60A;
    }

    public static void applyLight() {
        dark = false;
        BG = 0xFFF2F2F7;
        BG_ELEV = 0xFFFFFFFF;
        CARD = 0xFFFFFFFF;
        CARD_HI = 0xFFF5F5F8;
        CARD_ALT = 0xFFE5E5EA;
        CARD_PRESS = 0xFFD8D8DE;
        STROKE = 0x1F000000;
        STROKE_STRONG = 0x33000000;
        HAIRLINE = 0x14000000;
        PRESS_OVERLAY = 0x14000000;
        CONTROL_BG = 0xFFE5E5EA;
        CONTROL_PILL = 0xFFFFFFFF;
        SWITCH_OFF = 0xFFE5E5EA;
        KNOB = 0xFFFFFFFF;
        TEXT = 0xFF1C1C1E;
        TEXT_DIM = 0xFF6C6C70;
        TEXT_FAINT = 0xFF8E8E93;
        ACCENT = 0xFF007AFF;
        ACCENT_DIM = 0x1F007AFF;
        GREEN = 0xFF34C759;
        ORANGE = 0xFFFF9500;
        RED = 0xFFFF3B30;
        PURPLE = 0xFFAF52DE;
        YELLOW = 0xFFE6A700;
    }

    public static boolean isDark() {
        return dark;
    }

    public static void toggle(Context c) {
        if (c == null) {
            return;
        }
        String next = dark ? "light" : "dark";
        c.getApplicationContext().getSharedPreferences("tangbao_remote_prefs", Context.MODE_PRIVATE)
                .edit().putString("ui.theme", next).apply();
        apply(c);
    }

    /** 同步状态栏/导航栏底色与文字明暗（4.4 安全降级）。 */
    @SuppressWarnings("deprecation")
    public static void applySystemBars(Activity a) {
        if (a == null) {
            return;
        }
        Window w = a.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(BG));
        if (Build.VERSION.SDK_INT >= 21) {
            Api21Bars.apply(w, BG, !dark);
        }
    }

    private static final class Api21Bars {
        @SuppressWarnings("deprecation")
        static void apply(Window w, int bg, boolean lightIcons) {
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            View decor = w.getDecorView();
            int flags = View.SYSTEM_UI_FLAG_VISIBLE;
            if (Build.VERSION.SDK_INT >= 23 && lightIcons) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (Build.VERSION.SDK_INT >= 26 && lightIcons) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    private static void ensure() {
        if (density <= 0) {
            Resources r = Resources.getSystem();
            density = r.getDisplayMetrics().density;
            scaled = r.getDisplayMetrics().scaledDensity;
        }
    }

    public static float dp(float v) {
        ensure();
        return v * density;
    }

    public static int dpi(float v) {
        ensure();
        return Math.round(v * density);
    }

    public static float sp(float v) {
        ensure();
        return v * scaled;
    }

    public static Typeface thin() {
        return Typeface.create("sans-serif-thin", Typeface.NORMAL);
    }

    public static Typeface light() {
        return Typeface.create("sans-serif-light", Typeface.NORMAL);
    }

    public static Typeface regular() {
        return Typeface.create("sans-serif", Typeface.NORMAL);
    }

    public static Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    public static Typeface clock() {
        return Typeface.create("sans-serif-light", Typeface.NORMAL);
    }

    public static int alpha(int color, float a) {
        int al = Math.round(255 * Math.max(0f, Math.min(1f, a)));
        return (color & 0x00FFFFFF) | (al << 24);
    }

    public static int mix(int c1, int c2, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a = (int) (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * t);
        int r = (int) (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t);
        int g = (int) (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t);
        int b = (int) (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t);
        return Color.argb(a, r, g, b);
    }
}
