package com.xiaozhi.speaker.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

/**
 * 主页天气：温度（大号）+ 中文描述 + 最高/最低 + 城市，图标按 WMO code 映射。
 *
 * <p>整块可点：触发一次 {@code weather_refresh}，并给出缩放 + 淡出的按压反馈。
 */
public class WeatherView extends LinearLayout {

    private final TextView city;
    private final TextView temp;
    private final TextView desc;
    private final TextView range;
    private final IconBox icon;

    private Runnable onClick;
    private boolean loading;
    private int code = -1;

    public WeatherView(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setGravity(Gravity.RIGHT);
        setClipChildren(false);
        setClipToPadding(false);

        city = Ui.text(c, "", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        city.setSingleLine(true);
        city.setShadowLayer(Theme.dp(6f), 0f, Theme.dp(1f), Theme.alpha(Theme.BG, 0.6f));

        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        icon = new IconBox(c);
        int iconSize = Ui.dp(34f);
        head.addView(icon, Ui.llp(iconSize, iconSize));
        temp = Ui.text(c, "--°", Theme.T_HERO * 0.42f, Theme.TEXT, Theme.thin());
        temp.setSingleLine(true);
        temp.setShadowLayer(Theme.dp(8f), 0f, Theme.dp(2f), Theme.alpha(Theme.BG, 0.55f));
        LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(8f);
        head.addView(temp, tlp);

        desc = Ui.text(c, "", Theme.T_HEAD, Theme.TEXT_DIM, Theme.medium());
        desc.setGravity(Gravity.RIGHT);
        desc.setSingleLine(true);
        desc.setShadowLayer(Theme.dp(6f), 0f, Theme.dp(1f), Theme.alpha(Theme.BG, 0.6f));

        range = Ui.text(c, "", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        range.setGravity(Gravity.RIGHT);
        range.setSingleLine(true);
        range.setShadowLayer(Theme.dp(6f), 0f, Theme.dp(1f), Theme.alpha(Theme.BG, 0.6f));

        addView(city);
        LinearLayout.LayoutParams hlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(2f);
        addView(head, hlp);
        addView(desc);
        LinearLayout.LayoutParams rlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Ui.dp(1f);
        addView(range, rlp);

        setClickable(true);
        setFocusable(true);
        setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        animate().scaleX(0.955f).scaleY(0.955f).alpha(0.82f)
                                .setDuration(Theme.DUR_FAST)
                                .setInterpolator(new DecelerateInterpolator()).start();
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        animate().scaleX(1f).scaleY(1f).alpha(1f)
                                .setDuration(Theme.DUR).start();
                        break;
                    case MotionEvent.ACTION_UP:
                        animate().scaleX(1f).scaleY(1f).alpha(1f)
                                .setDuration(Theme.DUR)
                                .setInterpolator(new AccelerateDecelerateInterpolator()).start();
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
        setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startRefresh();
            }
        });
    }

    /** Activity 可在刷新前挂一个额外回调（例如提示或埋点）。 */
    public void setOnRefresh(Runnable r) {
        this.onClick = r;
    }

    /** 触发一次天气刷新：本地命令 + 短暂 loading 态。 */
    public void startRefresh() {
        if (loading) {
            return;
        }
        Context ctx = getContext();
        try {
            SpeakerService.command(ctx, "{\"cmd\":\"weather_refresh\"}");
        } catch (Throwable ignored) {
        }
        showLoading();
        if (onClick != null) {
            onClick.run();
        }
    }

    private void showLoading() {
        loading = true;
        desc.setText("正在刷新…");
        desc.animate().alpha(0.55f).setDuration(Theme.DUR_FAST).start();
    }

    /** 收到 {@code weather} 事件后刷新显示。 */
    public void setWeather(String cityName, double t, int wmoCode, double high, double low, String description) {
        loading = false;
        code = wmoCode;
        if (cityName != null && cityName.length() > 0) {
            city.setText(cityName);
        }
        temp.setText(round(t) + "°");
        desc.setText(description == null || description.length() == 0 ? label(wmoCode) : description);
        range.setText("最高 " + round(high) + "° · 最低 " + round(low) + "°");
        icon.setIcon(iconFor(wmoCode), colorFor(wmoCode));
        temp.animate().alpha(1f).setDuration(Theme.DUR_FAST).start();
        desc.animate().alpha(1f).setDuration(Theme.DUR_FAST).start();
    }

    /** 只写城市（尚无天气数据时）。 */
    public void setCity(String cityName) {
        if (cityName != null && cityName.length() > 0) {
            city.setText(cityName);
        }
    }

    /** 还没有任何天气数据时的空态（城市 + 占位温度）。 */
    public void showEmpty(String cityName) {
        loading = false;
        code = -1;
        setCity(cityName);
        temp.setText("--°");
        desc.setText("点击刷新");
        desc.animate().alpha(1f).setDuration(Theme.DUR_FAST).start();
        range.setText("");
        icon.setIcon(IconDraw.CLOUD, Theme.TEXT_FAINT);
    }

    public int code() {
        return code;
    }

    private static String round(double v) {
        return String.valueOf(Math.round(v));
    }

    private static String label(int wmo) {
        switch (iconFor(wmo)) {
            case IconDraw.WEATHER_SUN:
                return "晴";
            case IconDraw.WEATHER_CLOUD:
                return "多云";
            case IconDraw.WEATHER_FOG:
                return "有雾";
            case IconDraw.WEATHER_RAIN:
                return "有雨";
            case IconDraw.WEATHER_SNOW:
                return "有雪";
            case IconDraw.WEATHER_THUNDER:
                return "雷雨";
            default:
                return "晴间多云";
        }
    }

    /** WMO code → 图标：0/1 晴，2/3 云，45/48 雾，5x/6x/80-82 雨，7x/85/86 雪，95/96/99 雷。 */
    public static int iconFor(int wmo) {
        if (wmo == 0 || wmo == 1) {
            return IconDraw.WEATHER_SUN;
        }
        if (wmo == 2 || wmo == 3) {
            return IconDraw.WEATHER_CLOUD;
        }
        if (wmo == 45 || wmo == 48) {
            return IconDraw.WEATHER_FOG;
        }
        if (wmo >= 70 && wmo <= 79) {
            return IconDraw.WEATHER_SNOW;
        }
        if (wmo == 85 || wmo == 86) {
            return IconDraw.WEATHER_SNOW;
        }
        if (wmo >= 50 && wmo <= 69) {
            return IconDraw.WEATHER_RAIN;
        }
        if (wmo >= 80 && wmo <= 82) {
            return IconDraw.WEATHER_RAIN;
        }
        if (wmo == 95 || wmo == 96 || wmo == 99) {
            return IconDraw.WEATHER_THUNDER;
        }
        return IconDraw.WEATHER_CLOUD;
    }

    private static int colorFor(int wmo) {
        switch (iconFor(wmo)) {
            case IconDraw.WEATHER_SUN:
                return Theme.YELLOW;
            case IconDraw.WEATHER_FOG:
                return Theme.TEXT_FAINT;
            case IconDraw.WEATHER_RAIN:
                return Theme.ACCENT;
            case IconDraw.WEATHER_SNOW:
                return Theme.TEXT;
            case IconDraw.WEATHER_THUNDER:
                return Theme.PURPLE;
            default:
                return Theme.TEXT_DIM;
        }
    }

    /** 纯 Canvas 天气图标，尺寸跟随布局变化。 */
    private static final class IconBox extends View {

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int icon = IconDraw.WEATHER_CLOUD;
        private int color = Theme.TEXT_DIM;

        IconBox(Context c) {
            super(c);
        }

        void setIcon(int icon, int color) {
            this.icon = icon;
            this.color = color;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float size = Math.min(w, h) * 0.96f;
            IconDraw.draw(canvas, icon, w / 2f, h / 2f, size, color, 1.5f);
        }
    }
}
