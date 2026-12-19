package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.IOSSlider;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SegmentedControl;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;

import java.util.Locale;

/**
 * 打断与对话：实时对话与等待时长，以及一个「允许说话打断」总开关。
 *
 * <p>打断模式（关闭 / 唤醒词 / 自动）、无 AEC 自动降级、回声门倍数、确认时长效
 * 是引擎参数，收进「高级调试」默认折叠。日常只有一个开关：开 = 说话即可打断，
 * 设备检测到强回声且没有硬件 AEC 时自动改为唤醒词打断；关 = 播报时不响应语音。
 */
public class InterruptSettingsActivity extends Activity {

    /** 打断模式的配置值；auto 与 any 等价，都会在无 AEC 强回声时自动降级。 */
    private static final String[] MODES = {"off", "keyword", "auto"};
    private static final String[] MODE_LABELS = {"关闭", "唤醒词", "自动"};

    /** bargeRatio 的可调区间（CONFIG.md：1.2 很敏感、2.0 很保守）。 */
    private static final float RATIO_MIN = 1.15f;
    private static final float RATIO_SPAN = 1.45f;   // 1.15 .. 2.60

    private SettingsPage page;
    private final Throttle followThrottle = new Throttle();
    private final Throttle ratioThrottle = new Throttle();
    private final Throttle minThrottle = new Throttle();

    private SettingsRow followRow;
    private SettingsRow ratioRow;
    private SettingsRow minRow;
    private SegmentedControl modeSeg;
    private IOSSwitch bargeSwitch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "打断与对话");
        setContentView(page);

        buildDialogSection();
        buildBargeSection();
        buildAdvancedSection();

        page.note("「允许说话打断」打开后，播报中说话即可打断它；设备检测到外放回声很强且当前采集链路"
                + "没有硬件 AEC 时，会自动改为喊唤醒词才打断，避免被自己的声音反复打断。");
    }

    // ---------------------------------------------------------------- 连续对话

    private void buildDialogSection() {
        SettingsSection sec = page.section("实时对话");

        sec.switchRow(IconDraw.INTERRUPT, "实时对话",
                "开启：回答结束进入聆听等你说；关闭：回答结束退出聆听，需再次唤醒",
                Prefs.getBool(this, "dialog.continuous", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(InterruptSettingsActivity.this, "dialog.continuous", checked);
                    }
                });

        int ms = Prefs.getInt(this, "dialog.followupMs", 6000);
        ms = Math.max(2000, Math.min(12000, ms));
        followRow = sec.sliderRow(IconDraw.CLOCK, "等待时长", (ms - 2000) / 10000f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int v = 2000 + Math.round(value * 10000f / 250f) * 250;
                        followRow.subtitle(secs(v) + "内可以接着问");
                        followThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(InterruptSettingsActivity.this, "dialog.followupMs", v);
                            }
                        });
                    }
                });
        followRow.subtitle(secs(ms) + "内可以接着问");
    }

    // ---------------------------------------------------------------- 打断（唯一总开关）

    private void buildBargeSection() {
        SettingsSection sec = page.section("打断");
        String mode = Prefs.getString(this, "dialog.bargeIn", "keyword");
        boolean on = !"off".equals(mode);
        SettingsRow bargeRow = sec.switchRow(IconDraw.BOLT, "允许说话打断",
                "开：播报中说话可打断（无 AEC 时自动只认唤醒词）；关：播报时不响应语音",
                on, new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setString(InterruptSettingsActivity.this, "dialog.bargeIn",
                                checked ? "auto" : "off");
                        if (modeSeg != null) {
                            modeSeg.setSelected(checked ? 2 : 0, false);
                        }
                    }
                });
        bargeSwitch = findSwitch(bargeRow);
    }

    private IOSSwitch findSwitch(View v) {
        if (v instanceof IOSSwitch) {
            return (IOSSwitch) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                IOSSwitch found = findSwitch(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 高级调试（默认折叠）

    private void buildAdvancedSection() {
        final SettingsSection[] advRef = new SettingsSection[1];
        SettingsSection toggle = page.section("高级调试");
        toggle.switchRow(IconDraw.INFO, "显示工程师参数",
                "打断模式、无 AEC 自动降级、回声门倍数、确认时长；日常无需调整",
                false, new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        if (advRef[0] != null) {
                            advRef[0].setVisibility(checked ? View.VISIBLE : View.GONE);
                        }
                    }
                });

        SettingsSection adv = page.section("高级调试 · 打断参数");
        int modeIdx = 2;
        String mode = Prefs.getString(this, "dialog.bargeIn", "keyword");
        if ("off".equals(mode)) {
            modeIdx = 0;
        } else if ("keyword".equals(mode)) {
            modeIdx = 1;
        }
        SettingsRow modeRow = adv.segmentRow(IconDraw.BOLT, "打断模式", MODE_LABELS, modeIdx,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        Prefs.setString(InterruptSettingsActivity.this, "dialog.bargeIn", MODES[index]);
                        if (bargeSwitch != null) {
                            bargeSwitch.setChecked(index != 0, false);
                        }
                    }
                });
        modeSeg = findSegmented(modeRow);

        adv.switchRow(IconDraw.INFO, "无 AEC 自动降级",
                "仅当当前采集链路未启用 AEC 且外放回声很强时，实时打断临时改为唤醒词打断",
                Prefs.getBool(this, "dialog.bargeAutoFallback", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(InterruptSettingsActivity.this, "dialog.bargeAutoFallback", checked);
                    }
                });

        float ratio = Prefs.getFloat(this, "dialog.bargeRatio", 1.55f);
        ratio = Math.max(RATIO_MIN, Math.min(RATIO_MIN + RATIO_SPAN, ratio));
        // 滑块位置 = 越靠右越保守（ratio 越大越不容易被打断）
        float pos = (ratio - RATIO_MIN) / RATIO_SPAN;
        ratioRow = adv.sliderRow(IconDraw.WAVE, "打断灵敏度", pos, new IOSSlider.OnValueChange() {
            @Override
            public void onChanged(float value, boolean fromUser) {
                final float r = RATIO_MIN + RATIO_SPAN * value;
                ratioRow.subtitle(ratioLabel(r) + " · 回声门 ×"
                        + String.format(Locale.US, "%.2f", r));
                ratioThrottle.submit(new Runnable() {
                    @Override
                    public void run() {
                        Prefs.patch(InterruptSettingsActivity.this, "{\"dialog\":{\"bargeRatio\":"
                                + String.format(Locale.US, "%.3f", r) + "}}");
                    }
                });
            }
        });
        ratioRow.subtitle(ratioLabel(ratio) + " · 回声门 ×"
                + String.format(Locale.US, "%.2f", ratio));

        int minMs = Prefs.getInt(this, "dialog.bargeMinMs", 200);
        minMs = Math.max(100, Math.min(800, minMs));
        minRow = adv.sliderRow(IconDraw.CLOCK, "打断确认时长", (minMs - 100) / 700f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final int v = 100 + Math.round(value * 700f / 20f) * 20;
                        minRow.subtitle("人声持续 " + v + " ms 才打断");
                        minThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setInt(InterruptSettingsActivity.this, "dialog.bargeMinMs", v);
                            }
                        });
                    }
                });
        minRow.subtitle("人声持续 " + minMs + " ms 才打断");

        adv.setVisibility(View.GONE);
        advRef[0] = adv;
    }

    private SegmentedControl findSegmented(View v) {
        if (v instanceof SegmentedControl) {
            return (SegmentedControl) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                SegmentedControl found = findSegmented(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String ratioLabel(float ratio) {
        if (ratio <= 1.45f) {
            return "较灵敏";
        }
        if (ratio <= 1.95f) {
            return "平衡";
        }
        return "较保守";
    }

    private static String secs(int ms) {
        if (ms % 1000 == 0) {
            return (ms / 1000) + " 秒";
        }
        return String.format(Locale.US, "%.1f 秒", ms / 1000f);
    }

    @Override
    protected void onDestroy() {
        followThrottle.stop();
        ratioThrottle.stop();
        minThrottle.stop();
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
