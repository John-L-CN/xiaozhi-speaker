package com.tangbao.speaker.ui.settings;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.SpeakerService;
import com.tangbao.speaker.ui.kit.IOSSlider;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.SoftCard;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 天气：城市输入、用当前定位补经纬度、刷新间隔、立即刷新，
 * 以及最近一次天气结果（来自 {@code weather} 广播或已存的配置）。
 */
public class WeatherSettingsActivity extends Activity {

    private static final int REQ_LOC = 1401;

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Throttle refreshThrottle = new Throttle();

    private EditText cityInput;
    private SettingsRow refreshRow;
    private TextView resultText;
    private BroadcastReceiver evReceiver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "天气");
        setContentView(page);

        buildCitySection();
        buildRefreshSection();
        buildResultCard();

        page.note("城市名用中文或拼音都行（北京 / Shanghai）；填了城市后经纬度会自动补全。");
        page.note("IP 定位可能显示运营商出口城市。位置不准时请手动填写市县名，保存后可问「明天天气怎么样」或「后天天气怎么样」。");

        registerEvents();
        renderStored();
    }

    @Override
    protected void onDestroy() {
        unregisterEvents();
        refreshThrottle.stop();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 城市

    private void buildCitySection() {
        SettingsSection sec = page.section("城市");

        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(16), Ui.dp(12), Ui.dp(16), Ui.dp(8));

        TextView label = Ui.text(this, "城市名称", Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        box.addView(label);

        cityInput = new EditText(this);
        cityInput.setSingleLine(true);
        cityInput.setText(Prefs.getString(this, "weather.city", "北京"));
        cityInput.setHint("例如：北京");
        cityInput.setTextColor(Theme.TEXT);
        cityInput.setHintTextColor(Theme.TEXT_FAINT);
        cityInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        cityInput.setBackground(Ui.round(Theme.CONTROL_BG, 12));
        cityInput.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        LinearLayout.LayoutParams ip = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ip.topMargin = Ui.dp(6);
        box.addView(cityInput, ip);
        sec.addFull(box);

        sec.valueRow(IconDraw.CLOUD, "保存城市", "写入并立即刷新", new Runnable() {
            @Override
            public void run() {
                saveCity();
                refreshNow();
            }
        });

        SettingsRow locateRow = sec.row(IconDraw.WEATHER_SUN, "自动获取位置",
                "优先系统定位，无 GPS 时自动按网络 IP 定位", true);
        locateRow.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                useLocation();
            }
        });
    }

    private void saveCity() {
        String city = cityInput.getText().toString().trim();
        if (city.length() == 0) {
            Toast2.show(this, "先写一个城市名");
            return;
        }
        patchCityOnly(city);
        Toast2.show(this, "已设为「" + city + "」");
        renderStored();
    }

    private void patchCityOnly(String city) {
        try {
            // 手动改城市时必须把旧经纬度清零，Rust 才会重新做地理编码而不是继续用旧坐标
            JSONObject w = new JSONObject()
                    .put("city", city)
                    .put("lat", 0d)
                    .put("lon", 0d);
            Prefs.patch(this, new JSONObject().put("weather", w));
        } catch (Throwable ignored) {
        }
    }

    private void useLocation() {
        if (!declared(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            locateByIp();
            return;
        }
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOC);
            return;
        }
        Location best = findLastKnown();
        if (best != null) {
            applyCoords(best.getLatitude(), best.getLongitude());
            return;
        }
        requestSingleOrFallbackIp();
    }

    private Location findLastKnown() {
        Location best = null;
        long now = System.currentTimeMillis();
        try {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) {
                String[] providers = {LocationManager.GPS_PROVIDER,
                        LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
                for (String p : providers) {
                    try {
                        Location l = lm.getLastKnownLocation(p);
                        // 跳过 15 分钟前的陈旧缓存，避免遮蔽新的 GPS/IP 定位结果
                        if (l == null || l.getTime() <= 0
                                || Math.abs(now - l.getTime()) > 15L * 60L * 1000L) {
                            continue;
                        }
                        if (best == null || l.getTime() > best.getTime()) {
                            best = l;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    @SuppressWarnings("MissingPermission")
    private void requestSingleOrFallbackIp() {
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            locateByIp();
            return;
        }
        java.util.List<String> enabled = new java.util.ArrayList<String>();
        for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            try {
                if (lm.isProviderEnabled(p)) {
                    enabled.add(p);
                }
            } catch (Throwable ignored) {
            }
        }
        if (enabled.isEmpty()) {
            locateByIp();
            return;
        }
        Toast2.show(this, "正在获取当前位置…");
        final boolean[] done = {false};
        final LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (done[0] || loc == null) {
                    return;
                }
                done[0] = true;
                try {
                    lm.removeUpdates(this);
                } catch (Throwable ignored) {
                }
                applyCoords(loc.getLatitude(), loc.getLongitude());
            }

            @Override
            public void onStatusChanged(String p, int s, Bundle e) {
            }

            @Override
            public void onProviderEnabled(String p) {
            }

            @Override
            public void onProviderDisabled(String p) {
            }
        };
        int requested = 0;
        for (String p : enabled) {
            try {
                lm.requestSingleUpdate(p, listener, Looper.getMainLooper());
                requested++;
            } catch (Throwable ignored) {
            }
        }
        if (requested == 0) {
            locateByIp();
            return;
        }
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (done[0] || isFinishing()) {
                    return;
                }
                done[0] = true;
                try {
                    lm.removeUpdates(listener);
                } catch (Throwable ignored) {
                }
                locateByIp();
            }
        }, 2500L);
    }

    private void applyCoords(final double lat, final double lon) {
        Toast2.show(this, "已取到坐标，正在识别城市…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String geoCity = reverseGeoAndroid(lat, lon);
                try {
                    JSONObject req = new JSONObject()
                            .put("cmd", "weather_locate")
                            .put("lat", lat)
                            .put("lon", lon);
                    if (geoCity != null && geoCity.length() > 0) {
                        req.put("city", geoCity);
                    }
                    SpeakerService.command(WeatherSettingsActivity.this, req.toString());
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private String reverseGeoAndroid(double lat, double lon) {
        try {
            if (!Geocoder.isPresent()) {
                return "";
            }
            Geocoder g = new Geocoder(this, Locale.CHINA);
            List<Address> list = g.getFromLocation(lat, lon, 1);
            if (list == null || list.isEmpty()) {
                return "";
            }
            Address a = list.get(0);
            String county = a.getSubLocality();
            if (county != null && (county.endsWith("县") || county.endsWith("市"))) {
                return county;
            }
            String c = a.getLocality();
            if (c == null || c.trim().length() == 0) {
                c = a.getSubAdminArea();
            }
            if (c == null || c.trim().length() == 0) {
                c = a.getAdminArea();
            }
            return c == null ? "" : c.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void locateByIp() {
        Toast2.show(this, "正在按网络 IP 自动定位…");
        SpeakerService.command(this, "{\"cmd\":\"weather_locate\"}");
    }

    /** 权限是否在 AndroidManifest 里声明过（没声明时 requestPermissions 会直接失败）。 */
    private boolean declared(String perm) {
        try {
            String[] list = getPackageManager().getPackageInfo(getPackageName(),
                    PackageManager.GET_PERMISSIONS).requestedPermissions;
            if (list == null) {
                return false;
            }
            for (String p : list) {
                if (perm.equals(p)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ---------------------------------------------------------------- 刷新

    private void buildRefreshSection() {
        SettingsSection sec = page.section("刷新");
        int min = Prefs.getInt(this, "weather.refreshMin", 30);
        min = Math.max(10, Math.min(180, min));
        refreshRow = sec.sliderRow(IconDraw.CLOCK, "刷新间隔", (min - 10) / 170f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int v = 10 + Math.round(value * 170f / 5f) * 5;
                        refreshRow.subtitle("每 " + v + " 分钟更新一次");
                        refreshThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(WeatherSettingsActivity.this, "weather.refreshMin", v);
                            }
                        });
                    }
                });
        refreshRow.subtitle("每 " + min + " 分钟更新一次");

        SettingsRow nowRow = sec.row(IconDraw.BOLT, "立即刷新", "按当前城市立即获取最新天气", true);
        nowRow.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                saveCityQuiet();
                refreshNow();
            }
        });
    }

    private void saveCityQuiet() {
        String city = cityInput.getText().toString().trim();
        if (city.length() > 0 && !city.equals(Prefs.getString(this, "weather.city", ""))) {
            patchCityOnly(city);
        }
    }

    private void refreshNow() {
        Toast2.show(this, "正在刷新天气…");
        // 通过服务串行排队，确保先跑完 Prefs.patch 下发的 set_config，再按新城市刷新
        SpeakerService.command(this, "{\"cmd\":\"weather_refresh\"}");
    }

    // ---------------------------------------------------------------- 最近结果

    private void buildResultCard() {
        SoftCard card = new SoftCard(this);
        card.fill(Theme.CARD);
        LinearLayout col = Ui.column(this);
        TextView head = Ui.text(this, "最近一次天气", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        col.addView(head);
        resultText = Ui.text(this, "", Theme.T_BODY, Theme.TEXT, Theme.regular());
        resultText.setLineSpacing(Ui.dp(3), 1f);
        LinearLayout.LayoutParams rp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.topMargin = Ui.dp(6);
        col.addView(resultText, rp);
        card.addView(col, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        page.custom(card);
    }

    private void renderStored() {
        if (resultText == null) {
            return;
        }
        String city = Prefs.getString(this, "weather.city", "北京");
        float lat = Prefs.getFloat(this, "weather.lat", 0f);
        float lon = Prefs.getFloat(this, "weather.lon", 0f);
        int min = Prefs.getInt(this, "weather.refreshMin", 30);
        resultText.setText(city + " · 坐标 " + String.format(Locale.US, "%.2f, %.2f", lat, lon)
                + "\n每 " + min + " 分钟刷新；还没收到实时结果。");
    }

    private void onWeather(JSONObject o) {
        if (resultText == null) {
            return;
        }
        String city = o.optString("city", Prefs.getString(this, "weather.city", ""));
        double temp = o.optDouble("temp", 0d);
        double high = o.optDouble("high", 0d);
        double low = o.optDouble("low", 0d);
        String desc = o.optString("desc", "");
        String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date());
        resultText.setText(city + "  " + Math.round(temp) + "°  " + desc
                + "\n最高 " + Math.round(high) + "°  最低 " + Math.round(low) + "°"
                + "\n更新于 " + time);
    }

    // ---------------------------------------------------------------- 事件

    private void registerEvents() {
        evReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (!SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                final String type = i.getStringExtra("type");
                final String raw = i.getStringExtra("json");
                if (raw == null) {
                    return;
                }
                try {
                    final JSONObject o = new JSONObject(raw);
                    if ("weather".equals(type)) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                onWeather(o);
                            }
                        });
                    } else if ("cmd_result".equals(type)
                            && "weather_locate".equals(o.optString("cmd", ""))) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                onLocateResult(o);
                            }
                        });
                    }
                } catch (Exception ignored) {
                }
            }
        };
        IntentFilter f = new IntentFilter(SpeakerService.ACTION_EVENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(evReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(evReceiver, f);
        }
    }

    private void unregisterEvents() {
        if (evReceiver != null) {
            try {
                unregisterReceiver(evReceiver);
            } catch (Throwable ignored) {
            }
            evReceiver = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_LOC) {
            return;
        }
        boolean granted = false;
        for (int r : results) {
            granted = granted || r == PackageManager.PERMISSION_GRANTED;
        }
        if (granted) {
            useLocation();
        } else {
            locateByIp();
        }
    }

    private void onLocateResult(JSONObject o) {
        if (!o.optBoolean("ok", false)) {
            String msg = o.optString("msg", "");
            Toast2.show(this, msg.length() > 0 ? msg : "定位失败，请手动输入城市");
            return;
        }
        String city = o.optString("city", "").trim();
        double lat = o.optDouble("lat", 0d);
        double lon = o.optDouble("lon", 0d);
        if (city.length() > 0) {
            cityInput.setText(city);
        }
        try {
            JSONObject w = new JSONObject()
                    .put("city", city.length() > 0 ? city : Prefs.getString(this, "weather.city", ""))
                    .put("lat", lat)
                    .put("lon", lon);
            Prefs.patch(this, new JSONObject().put("weather", w));
        } catch (Throwable ignored) {
        }
        onWeather(o);
        Toast2.show(this, city.length() > 0 ? "已定位到「" + city + "」" : "已更新定位");
    }

    /** 滑块节流：~60ms 一次，松手后补最后一次。 */
    private static final class Throttle {
        private final Handler h = new Handler(Looper.getMainLooper());
        private long last;
        private Runnable pending;

        void submit(final Runnable r) {
            long now = SystemClock.uptimeMillis();
            if (pending != null) {
                h.removeCallbacks(pending);
                pending = null;
            }
            long wait = 60 - (now - last);
            if (wait <= 0) {
                last = now;
                r.run();
                return;
            }
            pending = new Runnable() {
                @Override
                public void run() {
                    pending = null;
                    last = SystemClock.uptimeMillis();
                    r.run();
                }
            };
            h.postDelayed(pending, wait);
        }

        void stop() {
            h.removeCallbacksAndMessages(null);
            pending = null;
        }
    }
}
