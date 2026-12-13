package com.xiaozhi.speaker.ui.kit;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

/** 苹果风格的轻提示：底部圆角黑胶囊，自动淡出。 */
public final class Toast2 {

    private static View current;

    private Toast2() {
    }

    public static void show(final Activity act, String msg) {
        if (act == null || act.isFinishing()) {
            return;
        }
        final ViewGroup root = (ViewGroup) act.getWindow().getDecorView();
        if (current != null) {
            root.removeView(current);
        }
        final TextView t = Ui.text(act, msg, Theme.T_BODY, Theme.TEXT, Theme.regular());
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(20), Ui.dp(11), Ui.dp(20), Ui.dp(11));
        t.setBackground(Ui.round(0xE61C1C22, 18));
        t.setAlpha(0f);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = Ui.dp(72);
        root.addView(t, lp);
        current = t;
        t.animate().alpha(1f).setDuration(180).start();
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                t.animate().alpha(0f).setDuration(240).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            root.removeView(t);
                        } catch (Throwable ignored) {
                        }
                        if (current == t) {
                            current = null;
                        }
                    }
                }).start();
            }
        }, 1900);
    }
}
