package com.tangbao.remote;

import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;

import com.tangbao.remote.ui.kit.AppDialog;
import com.tangbao.remote.ui.kit.IconDraw;
import com.tangbao.remote.ui.kit.IOSSlider;
import com.tangbao.remote.ui.kit.IOSSwitch;
import com.tangbao.remote.ui.kit.SettingsPage;
import com.tangbao.remote.ui.kit.SettingsRow;
import com.tangbao.remote.ui.kit.SettingsSection;
import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;
import com.tangbao.remote.ui.kit.Ui;

import org.json.JSONObject;

/** 远程音箱「显示、天气与后台」原生设置页。 */
public class RemoteDisplaySettingsActivity extends RemoteBaseActivity {

    private SettingsSection uiSec;
    private SettingsRow cityRow;
    private float pendingBrightness = -1f;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SettingsPage p = newPage("显示、天气与后台");
        uiSec = p.section("音箱屏幕与字幕");

        SettingsSection wSec = p.section("天气");
        cityRow = wSec.row(IconDraw.WEATHER_SUN, "天气城市", null, true);
        cityRow.iconColor(Theme.ACCENT);
        Ui.clickable(cityRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.input(RemoteDisplaySettingsActivity.this, "天气城市", "例如：北京、上海、深圳",
                        "城市名", sectionOf(cfg, "weather").optString("city", ""),
                        InputType.TYPE_CLASS_TEXT, 0, false, "保存",
                        new AppDialog.OnSubmit() {
                            @Override
                            public boolean onSubmit(String text) {
                                String c = text.trim();
                                if (c.isEmpty()) return false;
                                try {
                                    patchConfig("weather", new JSONObject().put("city", c), "城市已保存");
                                } catch (Throwable ignored) {}
                                return true;
                            }
                        });
            }
        });
        SettingsRow refreshW = wSec.row(IconDraw.CLOUD, "立即刷新天气", "在音箱上重新拉取天气信息", true);
        Ui.clickable(refreshW, new Runnable() {
            @Override
            public void run() {
                refreshW.subtitle("正在刷新天气…");
                bg.execute(new Runnable() {
                    @Override
                    public void run() {
                        String msg;
                        try {
                            JSONObject r = api.weatherRefresh();
                            JSONObject w = r.optJSONObject("weather");
                            if (w != null) {
                                msg = w.optString("city", "") + " " + w.optString("temp", w.optString("temperature", ""))
                                        + " " + w.optString("text", w.optString("weather", ""));
                                msg = msg.trim();
                                if (msg.isEmpty()) msg = "天气已刷新";
                            } else {
                                msg = "天气已刷新";
                            }
                        } catch (Throwable t) {
                            msg = "刷新失败：" + t.getMessage();
                        }
                        final String fm = msg;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                refreshW.subtitle(fm);
                            }
                        });
                    }
                });
            }
        });

        SettingsSection webSec = p.section("Web 后台与密码");
        SettingsRow pinRow = webSec.row(IconDraw.KEY, "修改音箱后台访问密码", "修改后遥控器自动用新密码连接", true);
        pinRow.iconColor(Theme.ACCENT);
        Ui.clickable(pinRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.input(RemoteDisplaySettingsActivity.this, "新的后台密码", "设置非空密码后，遥控器与其它访问都需携带该密码",
                        "输入新密码", "", InputType.TYPE_CLASS_TEXT, 0, false, "保存",
                        new AppDialog.OnSubmit() {
                            @Override
                            public boolean onSubmit(String text) {
                                final String newPin = text.trim();
                                if (newPin.isEmpty()) {
                                    Toast2.show(RemoteDisplaySettingsActivity.this, "密码不能为空；要清空请用下一行");
                                    return false;
                                }
                                changePin(newPin, false);
                                return true;
                            }
                        });
            }
        });
        SettingsRow clearPinRow = webSec.row(IconDraw.TRASH, "清除后台密码（改回免密）", null, false);
        clearPinRow.iconColor(Theme.RED);
        Ui.clickable(clearPinRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.confirmDanger(RemoteDisplaySettingsActivity.this, "改为免密访问", "局域网内任何人都能直接操作这台音箱，确定清除密码？", "改为免密",
                        new Runnable() {
                            @Override
                            public void run() {
                                changePin("", true);
                            }
                        });
            }
        });

        SettingsSection webOpen = p.section("完整网页后台");
        SettingsRow openWeb = webOpen.row(IconDraw.LIST, "全屏打开音箱 WebUI", "网页会跟随遥控器的深浅色主题", true);
        openWeb.iconColor(Theme.ACCENT);
        Ui.clickable(openWeb, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(RemoteDisplaySettingsActivity.this, RemoteWebActivity.class));
            }
        });
        p.note("原生页面始终跟随遥控器自身的深浅色模式，与音箱本机屏幕主题互不干扰。");
        loadConfig(null);
    }

    @Override
    protected void bindRows() {
        final JSONObject ui = sectionOf(cfg, "ui");
        uiSec.clearRows();
        uiSec.switchRow(IconDraw.TEXT, "显示对话字幕", null, ui.optBoolean("subtitles", true), new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                if (!binding) try { patchConfig("ui", new JSONObject().put("subtitles", checked), null); } catch (Throwable ignored) {}
            }
        });
        uiSec.switchRow(IconDraw.CLOCK, "24 小时制时钟", null, ui.optBoolean("clock24h", true), new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                if (!binding) try { patchConfig("ui", new JSONObject().put("clock24h", checked), null); } catch (Throwable ignored) {}
            }
        });
        uiSec.switchRow(IconDraw.SUN, "屏幕常亮", null, ui.optBoolean("keepScreenOn", true), new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                if (!binding) try { patchConfig("ui", new JSONObject().put("keepScreenOn", checked), null); } catch (Throwable ignored) {}
            }
        });
        double b = ui.optDouble("brightness", 0.85);
        uiSec.sliderRow(IconDraw.SUN, "屏幕亮度", (float) ((b - 0.05) / 0.95), new IOSSlider.OnValueChange() {
            @Override
            public void onChanged(float value, boolean fromUser) {
                if (!fromUser || binding) return;
                pendingBrightness = (float) (0.05 + value * 0.95);
                scheduleBrightnessPatch();
            }
        });
        String th = ui.optString("theme", "light");
        SettingsRow themeRow = uiSec.row(IconDraw.MOON, "音箱屏幕主题", "dark".equals(th) ? "深色" : "浅色", true);
        Ui.clickable(themeRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.pick(RemoteDisplaySettingsActivity.this, "音箱横屏界面主题", new String[]{"浅色", "深色"},
                        "dark".equals(sectionOf(cfg, "ui").optString("theme", "light")) ? 1 : 0, new AppDialog.OnPick() {
                            @Override
                            public void onPick(int which) {
                                try { patchConfig("ui", new JSONObject().put("theme", which == 1 ? "dark" : "light"), null); } catch (Throwable ignored) {}
                            }
                        });
            }
        });
        cityRow.subtitle(sectionOf(cfg, "weather").optString("city", "未设置") + " · 点击修改");
    }

    private void scheduleBrightnessPatch() {
        ui.removeCallbacks(brightTask);
        ui.postDelayed(brightTask, 350);
    }

    private final Runnable brightTask = new Runnable() {
        @Override
        public void run() {
            if (pendingBrightness < 0) return;
            try {
                patchConfig("ui", new JSONObject().put("brightness", Math.round(pendingBrightness * 1000) / 1000.0), null);
            } catch (Throwable ignored) {}
        }
    };

    private void changePin(final String newPin, final boolean clear) {
        Toast2.show(this, "正在更新音箱后台密码…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject body = new JSONObject();
                    if (clear) body.put("clearPin", true);
                    else body.put("pin", newPin);
                    api.postWebConfig(body);
                    // 端口若发生重载，稍等重连用新密码验证
                    Thread.sleep(1200);
                    api.setPin(clear ? "" : newPin);
                    if (host.equals(RemoteSession.targetHost(RemoteDisplaySettingsActivity.this))) {
                        RemoteSession.savePin(RemoteDisplaySettingsActivity.this, clear ? "" : newPin);
                    }
                    api.getStatus();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast2.show(RemoteDisplaySettingsActivity.this, "后台密码已更新，遥控器已自动切换");
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            handleError(t, null);
                        }
                    });
                }
            }
        });
    }
}
