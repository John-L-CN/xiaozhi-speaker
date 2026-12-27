package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.WindowManager;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.DeviceControl;
import com.tangbao.speaker.ui.kit.AppDialog;
import com.tangbao.speaker.ui.kit.IOSSlider;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SegmentedControl;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.util.LauncherHelper;

import java.util.Locale;

/**
 * 显示与字幕：字幕开关/行数、24 小时制、亮度（当场预览）、夜间自动变暗、
 * 息屏时间、时钟样式。
 */
public class DisplaySettingsActivity extends Activity {

    private static final int[] OFF_MIN = {0, 1, 5, 10, 30};
    private static final String[] CLOCK_ALIGNS = {"left", "center", "right"};
    private static final String[] CLOCK_STYLES = {"hero", "minimal"};

    private SettingsPage page;
    private final Throttle brightThrottle = new Throttle();
    private final Throttle lineThrottle = new Throttle();
    private final Throttle clockThrottle = new Throttle();
    private SettingsRow clockScaleRow;
    private SettingsRow clockOffsetRow;
    private SettingsRow hideRow;

    private SettingsRow lineRow;
    private SettingsRow brightRow;
    private SettingsRow offRow;
    private SettingsRow adminRow;
    private IOSSwitch keepOnSwitch;
    private IOSSwitch launcherSwitch;
    private SettingsRow homeChooserRow;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "外观与显示");
        setContentView(page);

        buildThemeSection();
        buildCaptionSection();
        buildLyricSection();
        buildScreenSection();
        buildClockSection();
        buildLauncherSection();

        page.note("字幕只在有对话时出现，不说话约 10 秒自动隐藏；暂停音乐约 15 秒后播放控件也会收起，点屏幕即可唤出。");
        page.note("底部歌词只在播放音乐且取到歌词后显示，当前句高亮、下一句预告；纯音乐、绘本或关闭开关时自动隐藏。");
        page.note("亮度是实时预览；关闭「屏幕常亮」后将遵循息屏时间或系统休眠策略。");
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLauncherRows();
        refreshAdminRow();
    }

    // ---------------------------------------------------------------- 外观主题

    private void buildThemeSection() {
        SettingsSection sec = page.section("外观主题");
        String cur = Prefs.getString(this, "ui.theme", "light");
        int idx = "light".equals(cur) ? 1 : 0;
        sec.segmentRow(IconDraw.SUN, "界面风格",
                new String[]{"深色（护眼）", "浅色（高对比）"}, idx,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        String next = index == 1 ? "light" : "dark";
                        if (next.equals(Prefs.getString(DisplaySettingsActivity.this, "ui.theme", "light"))) {
                            return;
                        }
                        Prefs.setString(DisplaySettingsActivity.this, "ui.theme", next);
                        Theme.apply(DisplaySettingsActivity.this);
                        recreate();
                    }
                });
    }

    // ---------------------------------------------------------------- 字幕

    private void buildCaptionSection() {
        SettingsSection sec = page.section("字幕与动效");

        sec.switchRow(IconDraw.WAVE, "Siri 语音动效", "聆听时展示声纹变形光球，说话时屏幕边缘彩色流光呼吸",
                Prefs.getBool(this, "ui.siriEffects", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DisplaySettingsActivity.this, "ui.siriEffects", checked);
                    }
                });

        sec.switchRow(IconDraw.TEXT, "显示字幕", "把对话内容以文字显示在底部或分栏侧窗",
                Prefs.getBool(this, "ui.subtitles", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DisplaySettingsActivity.this, "ui.subtitles", checked);
                    }
                });

        int lines = Prefs.getInt(this, "ui.captionLines", 6);
        lines = Math.max(2, Math.min(10, lines));
        lineRow = sec.sliderRow(IconDraw.LIST, "字幕行数", (lines - 2) / 8f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int n = 2 + Math.round(value * 8f);
                        lineRow.subtitle(n + " 行");
                        lineThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(DisplaySettingsActivity.this, "ui.captionLines", n);
                            }
                        });
                    }
                });
        lineRow.subtitle(lines + " 行");

        sec.switchRow(IconDraw.CLOCK, "24 小时制", "关掉后下午显示为 PM",
                Prefs.getBool(this, "ui.clock24h", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DisplaySettingsActivity.this, "ui.clock24h", checked);
                    }
                });
    }

    // ---------------------------------------------------------------- 歌词

    private void buildLyricSection() {
        SettingsSection sec = page.section("音乐歌词");

        sec.switchRow(IconDraw.MUSIC, "显示底部歌词", "播放音乐时在首页逐行显示同步歌词，自动匹配当前曲目",
                Prefs.getBool(this, "ui.lyrics", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DisplaySettingsActivity.this, "ui.lyrics", checked);
                    }
                });

        String pos = Prefs.getString(this, "ui.lyricPosition", "bottom");
        int pi = "top".equals(pos) ? 1 : 0;
        sec.segmentRow(IconDraw.MUSIC, "歌词位置",
                new String[]{"底部", "顶部"}, pi,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        Prefs.setString(DisplaySettingsActivity.this, "ui.lyricPosition",
                                index == 1 ? "top" : "bottom");
                    }
                });

        String align = Prefs.getString(this, "ui.lyricAlign", "center");
        int ai = "left".equals(align) ? 0 : ("right".equals(align) ? 2 : 1);
        sec.segmentRow(IconDraw.MUSIC, "歌词对齐",
                new String[]{"靠左", "居中", "靠右"}, ai,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        Prefs.setString(DisplaySettingsActivity.this, "ui.lyricAlign",
                                CLOCK_ALIGNS[index]);
                    }
                });
    }

    // ---------------------------------------------------------------- 屏幕

    private void buildScreenSection() {
        SettingsSection sec = page.section("屏幕");

        float b = Prefs.getFloat(this, "ui.brightness", 0.85f);
        b = Math.max(0.05f, Math.min(1f, b));
        applyBrightness(b);
        brightRow = sec.sliderRow(IconDraw.SUN, "亮度", (b - 0.05f) / 0.95f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final float v = 0.05f + 0.95f * value;
                        applyBrightness(v);
                        brightRow.subtitle(Math.round(v * 100) + "%");
                        brightThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.patch(DisplaySettingsActivity.this, "{\"ui\":{\"brightness\":"
                                        + String.format(Locale.US, "%.3f", v) + "}}");
                            }
                        });
                    }
                });
        brightRow.subtitle(Math.round(b * 100) + "%");

        SettingsRow keepRow = sec.switchRow(IconDraw.SUN, "屏幕常亮", "首页展示时钟与壁纸时保持屏幕始终点亮",
                Prefs.getBool(this, "ui.keepScreenOn", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DisplaySettingsActivity.this, "ui.keepScreenOn", checked);
                    }
                });
        keepOnSwitch = findSwitch(keepRow);

        sec.switchRow(IconDraw.MOON, "夜间自动变暗", "夜里把画面压暗，避免刺眼",
                Prefs.getBool(this, "ui.nightDim", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DisplaySettingsActivity.this, "ui.nightDim", checked);
                    }
                });

        sec.switchRow(IconDraw.MOON, "夜间轻声", "22:00 至次日 07:00 关闭唤醒应答音，对话播报音量降至 35%",
                Prefs.getBool(this, "ui.nightQuiet", false),
                checked -> Prefs.setBool(DisplaySettingsActivity.this, "ui.nightQuiet", checked));

        final int cur = Prefs.getInt(this, "ui.screenOffMin", 0);
        offRow = sec.valueRow(IconDraw.CLOCK, "息屏时间", offLabel(cur), null);
        Ui.clickable(offRow, new Runnable() {
            @Override
            public void run() {
                int next = OFF_MIN[0];
                for (int i = 0; i < OFF_MIN.length; i++) {
                    if (OFF_MIN[i] == Prefs.getInt(DisplaySettingsActivity.this, "ui.screenOffMin", 0)) {
                        next = OFF_MIN[(i + 1) % OFF_MIN.length];
                        break;
                    }
                }
                Prefs.setInt(DisplaySettingsActivity.this, "ui.screenOffMin", next);
                boolean keep = next <= 0;
                Prefs.setBool(DisplaySettingsActivity.this, "ui.keepScreenOn", keep);
                if (keepOnSwitch != null) {
                    keepOnSwitch.setChecked(keep, false);
                }
                offRow.value(offLabel(next));
            }
        });

        // 真正熄屏：设备管理员仅申请 force-lock，语音「关闭屏幕」调用 lockNow()
        adminRow = sec.row(IconDraw.MOON, "允许真正熄屏（设备管理员）", "", true);
        refreshAdminRow();
        Ui.clickable(adminRow, new Runnable() {
            @Override
            public void run() {
                if (DeviceControl.isAdminActive(DisplaySettingsActivity.this)) {
                    AppDialog.confirm(DisplaySettingsActivity.this, "设备管理员权限",
                            "已开启，可以对糖包音箱说「关闭屏幕」立即真实熄屏。要关闭该权限吗？",
                            "保留", null,
                            "关闭权限", new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        android.app.admin.DevicePolicyManager dpm =
                                                (android.app.admin.DevicePolicyManager) getSystemService(
                                                        DEVICE_POLICY_SERVICE);
                                        if (dpm != null) {
                                            dpm.removeActiveAdmin(DeviceControl.adminComponent(
                                                    DisplaySettingsActivity.this));
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    refreshAdminRow();
                                }
                            });
                } else {
                    if (!DeviceControl.requestAdmin(DisplaySettingsActivity.this)) {
                        Toast2.show(DisplaySettingsActivity.this, "无法打开设备管理员授权页");
                    }
                }
            }
        });
    }

    private void refreshAdminRow() {
        if (adminRow == null) {
            return;
        }
        boolean active = DeviceControl.isAdminActive(this);
        adminRow.value(active ? "已开启" : "未开启");
        adminRow.subtitle(active
                ? "语音「关闭屏幕」可立即真实熄屏；点此可关闭权限"
                : "点此开启设备管理员（仅锁屏权限），之后语音关闭屏幕会真正熄屏");
    }

    private static String offLabel(int min) {
        return min <= 0 ? "常亮" : min + " 分钟";
    }

    /** 亮度预览：只改本页窗口的 screenBrightness，退出设置后由主页按配置接管。 */
    private void applyBrightness(float v) {
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = Math.max(0.01f, Math.min(1f, v));
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 时钟

    private void buildClockSection() {
        SettingsSection sec = page.section("时钟");
        String style = Prefs.getString(this, "ui.clockStyle", "hero");
        int idx = "minimal".equals(style) ? 1 : 0;
        sec.segmentRow(IconDraw.CLOCK, "时钟样式",
                new String[]{"超大 (hero)", "极简 (minimal)"}, idx,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        Prefs.setString(DisplaySettingsActivity.this, "ui.clockStyle",
                                CLOCK_STYLES[index]);
                    }
                });

        // 大小：60%~180%（1.0 为默认，字号按屏幕自适应后乘这个百分比）
        float sc = Prefs.getFloat(this, "ui.clockScale", 1.0f);
        sc = Math.max(0.6f, Math.min(1.8f, sc));
        clockScaleRow = sec.sliderRow(IconDraw.CLOCK, "时钟大小",
                (sc - 0.6f) / 1.2f, new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int pct = 60 + Math.round(value * 120f);
                        clockScaleRow.subtitle(pct + "%");
                        clockThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setFloat(DisplaySettingsActivity.this, "ui.clockScale",
                                        pct / 100f);
                            }
                        });
                    }
                });
        clockScaleRow.subtitle(Math.round(sc * 100f) + "%");

        // 水平位置
        String align = Prefs.getString(this, "ui.clockAlign", "center");
        int ai = "left".equals(align) ? 0 : ("right".equals(align) ? 2 : 1);
        sec.segmentRow(IconDraw.CLOCK, "时钟位置",
                new String[]{"靠左", "居中", "靠右"}, ai,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        Prefs.setString(DisplaySettingsActivity.this, "ui.clockAlign",
                                CLOCK_ALIGNS[index]);
                    }
                });

        // 垂直微调：上下各 60dp
        int off = Prefs.getInt(this, "ui.clockOffsetY", 0);
        off = Math.max(-60, Math.min(60, off));
        clockOffsetRow = sec.sliderRow(IconDraw.CLOCK, "时钟上下偏移",
                (off + 60f) / 120f, new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int dp = Math.round(value * 120f) - 60;
                        clockOffsetRow.subtitle((dp > 0 ? "向下 " : (dp < 0 ? "向上 " : "居中 "))
                                + Math.abs(dp) + " dp");
                        clockThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(DisplaySettingsActivity.this, "ui.clockOffsetY", dp);
                            }
                        });
                    }
                });
        clockOffsetRow.subtitle((off > 0 ? "向下 " : (off < 0 ? "向上 " : "居中 "))
                + Math.abs(off) + " dp");

        // 底部控制栏自动隐藏（保留顶部状态与天气）
        int hideMs = Prefs.getInt(this, "ui.autoHideMs", 5000);
        hideRow = sec.sliderRow(IconDraw.INFO, "底部控制栏自动隐藏",
                hideMs <= 0 ? 0f : Math.max(0f, Math.min(1f, (hideMs - 2000f) / 28000f)),
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int ms = value <= 0.01f ? 0 : (2000 + Math.round(value * 28000f));
                        hideRow.subtitle(ms <= 0 ? "不自动隐藏"
                                : ("无操作 " + (ms / 1000) + " 秒后隐藏底部控制栏（保留状态与天气，点屏幕唤回）"));
                        clockThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(DisplaySettingsActivity.this, "ui.autoHideMs", ms);
                            }
                        });
                    }
                });
        hideRow.subtitle(hideMs <= 0 ? "不自动隐藏"
                : ("无操作 " + (hideMs / 1000) + " 秒后隐藏底部控制栏（保留状态与天气，点屏幕唤回）"));
    }

    // ---------------------------------------------------------------- 系统桌面

    private void buildLauncherSection() {
        SettingsSection sec = page.section("系统桌面");
        SettingsRow swRow = sec.switchRow(IconDraw.INFO, "接管系统桌面（设为开机主屏）",
                "开启后可作为设备主屏幕，按 Home 键直接回到糖包音箱",
                LauncherHelper.isLauncherEnabled(this), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        LauncherHelper.setLauncherEnabled(DisplaySettingsActivity.this, checked);
                        refreshLauncherRows();
                        if (checked) {
                            Toast2.show(DisplaySettingsActivity.this, "请在系统弹窗中选择糖包音箱为默认桌面");
                            LauncherHelper.openHomeChooser(DisplaySettingsActivity.this);
                        } else {
                            Toast2.show(DisplaySettingsActivity.this, "已取消桌面接管，恢复原系统桌面");
                        }
                    }
                });
        launcherSwitch = findSwitch(swRow);

        homeChooserRow = sec.valueRow(IconDraw.GEAR, "默认主屏幕状态", "", new Runnable() {
            @Override
            public void run() {
                if (!LauncherHelper.isLauncherEnabled(DisplaySettingsActivity.this)) {
                    LauncherHelper.setLauncherEnabled(DisplaySettingsActivity.this, true);
                    refreshLauncherRows();
                }
                if (!LauncherHelper.openHomeChooser(DisplaySettingsActivity.this)) {
                    Toast2.show(DisplaySettingsActivity.this, "请到系统设置 -> 应用 -> 默认应用中切换主屏幕");
                }
            }
        });
        refreshLauncherRows();
    }

    private void refreshLauncherRows() {
        boolean enabled = LauncherHelper.isLauncherEnabled(this);
        if (launcherSwitch != null) {
            launcherSwitch.setChecked(enabled, false);
        }
        if (homeChooserRow != null) {
            if (!enabled) {
                homeChooserRow.value("未开启");
                homeChooserRow.subtitle("开启上方开关后点击此处去设为默认桌面");
            } else if (LauncherHelper.isDefaultLauncher(this)) {
                homeChooserRow.value("已是默认桌面");
                homeChooserRow.subtitle("点击可切换回系统原本桌面");
            } else {
                homeChooserRow.value("去设默认 →");
                homeChooserRow.subtitle("点击立即打开系统默认桌面选择器");
            }
        }
    }

    private static IOSSwitch findSwitch(android.view.View v) {
        if (v instanceof IOSSwitch) {
            return (IOSSwitch) v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                IOSSwitch s = findSwitch(g.getChildAt(i));
                if (s != null) {
                    return s;
                }
            }
        }
        return null;
    }

    @Override
    protected void onDestroy() {
        brightThrottle.stop();
        lineThrottle.stop();
        super.onDestroy();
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
