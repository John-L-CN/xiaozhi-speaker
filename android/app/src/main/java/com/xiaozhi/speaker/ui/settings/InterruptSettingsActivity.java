package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.IOSSlider;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SegmentedControl;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

import java.util.Locale;

/**
 * 打断与对话：连续对话与等待时长、打断模式（关闭 / 关键词 / 任意）、
 * 打断灵敏度（回声门倍数）与打断确认时长。
 */
public class InterruptSettingsActivity extends Activity {

    /** 打断模式的配置值，顺序与分段控件一致。 */
    private static final String[] MODES = {"off", "keyword", "any"};
    private static final String[] MODE_LABELS = {"关闭", "唤醒词", "实时"};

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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "打断与对话");
        setContentView(page);

        buildDialogSection();
        buildBargeSection();

        page.note("这里的三个档位与「小智 AI」页的「实时打断 / 唤醒词打断」开关是同一份配置："
                + "实时 = 任意说话都打断，唤醒词 = 喊「小智小智」才打断，关闭 = 播报时不理人声。");
        page.note("没有可用硬件降噪的音箱，建议用「唤醒词」：播报时需要再喊一次唤醒词才打断，几乎不会误触。");
        page.note("「任意打断」内置自适应回声门（播报时按实测回声包络抬高门限）。麦克风有硬件 AEC 时，"
                + "播放/对话会自动走系统通话采集链路，回声残留低、打断更灵敏；"
                + "只有确认当前采集链路没有 AEC、又检测到强回声时，「无 AEC 自动降级」才会临时改成唤醒词打断。"
                + "AcousticEchoCanceler 接口不可用并不等于手机没有 AEC，HAL 通话链路不会通过那个接口上报。");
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

    // ---------------------------------------------------------------- 打断

    private void buildBargeSection() {
        SettingsSection sec = page.section("打断");

        int modeIdx = 1;
        String mode = Prefs.getString(this, "dialog.bargeIn", "keyword");
        for (int i = 0; i < MODES.length; i++) {
            if (MODES[i].equals(mode)) {
                modeIdx = i;
            }
        }
        sec.segmentRow(IconDraw.BOLT, "打断模式", MODE_LABELS, modeIdx,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        Prefs.setString(InterruptSettingsActivity.this, "dialog.bargeIn", MODES[index]);
                    }
                });

        sec.switchRow(IconDraw.INFO, "无 AEC 自动降级",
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
        ratioRow = sec.sliderRow(IconDraw.WAVE, "打断灵敏度", pos, new IOSSlider.OnValueChange() {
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
        minRow = sec.sliderRow(IconDraw.CLOCK, "打断确认时长", (minMs - 100) / 700f,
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
