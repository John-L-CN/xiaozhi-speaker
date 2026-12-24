package com.tangbao.cookiehelper.ui.kit;

import android.content.Context;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 轻量视图工厂 + 形状工具。避免布局 XML 泛滥，保证一致的圆角与描边。 */
public final class Ui {

    private Ui() {
    }

    public static int dp(float v) {
        return Theme.dpi(v);
    }

    public static GradientDrawable round(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(Theme.dp(radiusDp));
        return d;
    }

    public static GradientDrawable roundStroke(int color, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable d = round(color, radiusDp);
        d.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return d;
    }

    public static GradientDrawable gradient(int top, int bottom, float radiusDp) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{top, bottom});
        d.setCornerRadius(Theme.dp(radiusDp));
        return d;
    }

    /** 按下态：21+ 用 Ripple，19/20 用 StateListDrawable 换色。 */
    @SuppressWarnings("deprecation")
    public static void pressable(View v, float radiusDp, int base, int pressed) {
        if (Build.VERSION.SDK_INT >= 21) {
            GradientDrawable content = round(base, radiusDp);
            GradientDrawable mask = round(0xFFFFFFFF, radiusDp);
            v.setBackground(new RippleDrawable(
                    android.content.res.ColorStateList.valueOf(Theme.PRESS_OVERLAY), content, mask));
        } else {
            StateListDrawable sl = new StateListDrawable();
            sl.addState(new int[]{android.R.attr.state_pressed}, round(pressed, radiusDp));
            sl.addState(new int[]{}, round(base, radiusDp));
            v.setBackgroundDrawable(sl);
        }
    }

    public static TextView text(Context c, String s, float sp, int color, android.graphics.Typeface tf) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(sp));
        t.setTextColor(color);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        return t;
    }

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(android.view.Gravity.CENTER_VERTICAL);
        l.setBaselineAligned(false);
        return l;
    }

    public static FrameLayout.LayoutParams lp(int w, int h) {
        return new FrameLayout.LayoutParams(w, h);
    }

    public static LinearLayout.LayoutParams llp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static void pad(View v, float l, float t, float r, float b) {
        v.setPadding(dp(l), dp(t), dp(r), dp(b));
    }

    public static void padH(View v, float l, float r) {
        v.setPadding(dp(l), v.getPaddingTop(), dp(r), v.getPaddingBottom());
    }

    public static void margins(View v, float l, float t, float r, float b) {
        ViewGroup.LayoutParams p = v.getLayoutParams();
        if (p instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) p;
            m.leftMargin = dp(l);
            m.topMargin = dp(t);
            m.rightMargin = dp(r);
            m.bottomMargin = dp(b);
            v.setLayoutParams(m);
        }
    }

    public static Paint paint(int color, float widthDp, boolean stroke) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        if (stroke) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Theme.dp(widthDp));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        } else {
            p.setStyle(Paint.Style.FILL);
        }
        return p;
    }

    public static RectF rect(float l, float t, float r, float b) {
        return new RectF(l, t, r, b);
    }

    public static void clickable(final View v, final Runnable r) {
        v.setClickable(true);
        v.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View x) {
                r.run();
            }
        });
    }

    /** 统一的状态栏/导航栏沉浸（4.4 用透明 flag）。 */
    @SuppressWarnings("deprecation")
    public static void immersive(android.app.Activity a) {
        android.view.Window w = a.getWindow();
        w.addFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        if (Build.VERSION.SDK_INT >= 21) {
            w.setStatusBarColor(0x00000000);
            w.setNavigationBarColor(0x00000000);
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    /** 沉浸式全屏（隐藏状态栏、导航栏与小白条，支持刘海/挖孔屏与 Android 11+ 手势呼出）。 */
    @SuppressWarnings("deprecation")
    public static void fullscreen(android.app.Activity a) {
        if (a == null) {
            return;
        }
        android.view.Window w = a.getWindow();
        if (w == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                int cutoutMode = Build.VERSION.SDK_INT >= 30
                        ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                Api28.applyCutout(w, cutoutMode);
            } catch (Throwable ignored) {
            }
        }
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                Api21.transparentBars(w);
            } catch (Throwable ignored) {
            }
        }
        View decor = null;
        try {
            // 先触发 DecorView 创建，避免 Android 11+ Window.getInsetsController() 因 mDecor 为空崩溃
            decor = w.getDecorView();
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                if (Api30.hideBars(w, decor)) {
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN);
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN;
            if (Build.VERSION.SDK_INT >= 19) {
                flags |= View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            }
            if (decor != null) {
                decor.setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class Api21 {
        static void transparentBars(android.view.Window w) {
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(0x00000000);
            w.setNavigationBarColor(0x00000000);
        }
    }

    private static final class Api28 {
        static void applyCutout(android.view.Window w, int mode) {
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            if (lp != null && lp.layoutInDisplayCutoutMode != mode) {
                lp.layoutInDisplayCutoutMode = mode;
                w.setAttributes(lp);
            }
        }
    }

    private static final class Api30 {
        static boolean hideBars(android.view.Window w, View decor) {
            w.setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController ctrl = decor != null ? decor.getWindowInsetsController() : null;
            if (ctrl == null) {
                ctrl = w.getInsetsController();
            }
            if (ctrl != null) {
                ctrl.hide(android.view.WindowInsets.Type.statusBars()
                        | android.view.WindowInsets.Type.navigationBars());
                ctrl.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                return true;
            }
            return false;
        }
    }

    public static void bg(View v, Drawable d) {
        if (Build.VERSION.SDK_INT >= 16) {
            v.setBackground(d);
        } else {
            v.setBackgroundDrawable(d);
        }
    }
}
