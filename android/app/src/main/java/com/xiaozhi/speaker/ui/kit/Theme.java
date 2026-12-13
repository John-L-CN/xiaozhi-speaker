package com.xiaozhi.speaker.ui.kit;

import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Typeface;

/** 全局视觉令牌：苹果风格的深色体系。所有页面必须只用这里的颜色与字号。 */
public final class Theme {

    private Theme() {
    }

    // ---- 颜色 ----
    public static final int BG = 0xFF0B0B0F;
    public static final int BG_ELEV = 0xFF131318;
    public static final int CARD = 0xFF1C1C22;
    public static final int CARD_HI = 0xFF232329;
    public static final int CARD_ALT = 0xFF22222A;
    public static final int STROKE = 0x1FFFFFFF;
    public static final int STROKE_STRONG = 0x33FFFFFF;
    public static final int TEXT = 0xFFF5F5F7;
    public static final int TEXT_DIM = 0xFF9A9AA3;
    public static final int TEXT_FAINT = 0xFF63636D;
    public static final int ACCENT = 0xFF0A84FF;
    public static final int GREEN = 0xFF30D158;
    public static final int ORANGE = 0xFFFF9F0A;
    public static final int RED = 0xFFFF453A;
    public static final int PURPLE = 0xFFBF5AF2;
    public static final int YELLOW = 0xFFFFD60A;

    // ---- 尺寸（dp） ----
    public static final float R_CARD = 22f;
    public static final float R_SHEET = 28f;
    public static final float R_PILL = 999f;
    public static final float PAGE_PAD = 20f;
    public static final float ROW_H = 56f;
    public static final float GAP = 14f;

    // ---- 字号（sp） ----
    public static final float T_HERO = 96f;
    public static final float T_TITLE = 26f;
    public static final float T_HEAD = 17f;
    public static final float T_BODY = 15f;
    public static final float T_SUB = 13f;
    public static final float T_TINY = 11f;

    // ---- 动效 ----
    public static final int DUR_FAST = 160;
    public static final int DUR = 260;
    public static final int DUR_SLOW = 420;

    private static float density = -1f;
    private static float scaled = -1f;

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

    /** 大标题用的超细字重，低版本回退到 sans-serif-light。 */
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

    /** 时钟数字：等宽，避免跳字。 */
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
