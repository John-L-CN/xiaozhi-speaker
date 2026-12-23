package com.tangbao.speaker.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.service.SpeakerService;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Ui;

/**
 * 极简哑光天气胶囊：单行紧凑排布，小屏横屏不挤占主时钟空间，点按刷新天气。
 */
public class WeatherView extends LinearLayout {

    private final IconBox icon;
    private final TextView temp;
    private final TextView summary;

    private Runnable onClick;
    private boolean loading;
    private int code = -1;
    private String cityName = "";
    private String descText = "";

    public WeatherView(Context c) {
        super(c);
        boolean compact = c.getResources().getDisplayMetrics().widthPixels < Ui.dp(500);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(
                Ui.dp(compact ? 14f : 18f),
                Ui.dp(compact ? 9f : 11f),
                Ui.dp(compact ? 14f : 18f),
                Ui.dp(compact ? 9f : 11f));
        Ui.bg(this, Ui.roundStroke(Theme.CARD, 999f, Theme.STROKE, 1.0f));

        icon = new IconBox(c);
        int iconSize = Ui.dp(compact ? 24f : 28f);
        addView(icon, Ui.llp(iconSize, iconSize));

        temp = Ui.text(c, "--°", compact ? 20f : 24f, Theme.TEXT, Theme.medium());
        temp.setSingleLine(true);
        LinearLayout.LayoutParams tlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(8f);
        addView(temp, tlp);

        summary = Ui.text(c, "刷新天气", compact ? 15f : 17f, Theme.TEXT_DIM, Theme.regular());
        summary.setSingleLine(true);
        summary.setEllipsize(TextUtils.TruncateAt.END);
        summary.setMaxWidth(Ui.dp(compact ? 160f : 220f));
        LinearLayout.LayoutParams slp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = Ui.dp(8f);
        addView(summary, slp);

        setClickable(true);
        setFocusable(true);
        setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        setAlpha(0.75f);
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        setAlpha(1f);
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
                SpeakerService.command(getContext(), "{\"cmd\":\"weather_refresh\"}");
                if (onClick != null) {
                    onClick.run();
                }
            }
        });
    }

    public void refreshTheme() {
        Ui.bg(this, Ui.roundStroke(Theme.CARD, 999f, Theme.STROKE, 1.0f));
        temp.setTextColor(Theme.TEXT);
        summary.setTextColor(Theme.TEXT_DIM);
        icon.invalidate();
    }

    public void setOnRefresh(Runnable r) {
        onClick = r;
    }

    public void startRefresh() {
        loading = true;
        summary.setText(cityName.length() > 0 ? cityName + " · 更新中" : "更新中…");
    }

    public void setWeather(String cityName, double t, int wmoCode, double high, double low, String description) {
        loading = false;
        this.cityName = cityName == null ? "" : cityName;
        this.descText = description == null ? "" : description;
        this.code = wmoCode;
        icon.setWmo(wmoCode);
        temp.setText(Math.round(t) + "°");
        temp.setVisibility(View.VISIBLE);
        StringBuilder sb = new StringBuilder();
        if (this.descText.length() > 0) {
            sb.append(this.descText);
        }
        if (this.cityName.length() > 0) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(this.cityName);
        }
        summary.setText(sb.length() > 0 ? sb.toString() : "天气");
    }

    public void setCity(String cityName) {
        this.cityName = cityName == null ? "" : cityName;
        if (!loading && descText.length() == 0) {
            summary.setText(this.cityName.length() > 0 ? this.cityName : "点击更新");
        }
    }

    public void showEmpty(String cityName) {
        loading = false;
        this.cityName = cityName == null ? "" : cityName;
        this.descText = "";
        this.code = -1;
        icon.setWmo(-1);
        temp.setText("--°");
        summary.setText(this.cityName.length() > 0 ? this.cityName : "天气");
    }

    public int code() {
        return code;
    }

    public static int iconFor(int wmo) {
        if (wmo == 0) {
            return IconDraw.WEATHER_SUN;
        }
        if (wmo == 1 || wmo == 2 || wmo == 3) {
            return IconDraw.WEATHER_CLOUD;
        }
        if (wmo == 45 || wmo == 48) {
            return IconDraw.WEATHER_FOG;
        }
        if ((wmo >= 51 && wmo <= 67) || (wmo >= 80 && wmo <= 82)) {
            return IconDraw.WEATHER_RAIN;
        }
        if ((wmo >= 71 && wmo <= 77) || wmo == 85 || wmo == 86) {
            return IconDraw.WEATHER_SNOW;
        }
        if (wmo >= 95) {
            return IconDraw.WEATHER_THUNDER;
        }
        return IconDraw.CLOUD;
    }

    private int colorFor(int wmo) {
        if (wmo == 0 || wmo == 1) {
            return Theme.ORANGE;
        }
        if (wmo >= 95) {
            return Theme.YELLOW;
        }
        if ((wmo >= 51 && wmo <= 67) || (wmo >= 80 && wmo <= 82)) {
            return Theme.ACCENT;
        }
        return Theme.TEXT_DIM;
    }

    private static final class IconBox extends View {
        private int wmo = -1;

        IconBox(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        void setWmo(int w) {
            wmo = w;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int ic = WeatherView.iconFor(wmo);
            int color = wmo < 0 ? Theme.TEXT_DIM : ((WeatherView) getParent()).colorFor(wmo);
            float sz = Math.min(getWidth(), getHeight());
            IconDraw.draw(canvas, ic, getWidth() / 2f, getHeight() / 2f, sz, color, 1.9f);
        }
    }
}
