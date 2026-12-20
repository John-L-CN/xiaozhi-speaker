package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.os.Bundle;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SegmentedControl;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;

/**
 * 打断与对话：只保留连续对话、等待时长三档（短/中/长）与「允许说话打断」总开关。
 *
 * <p>打断模式、回声门倍数、确认时长与起播静默期均由算法自适应管理，界面不再暴露微调参数
 * （JSON 配置字段保留兼容旧配置）。
 */
public class InterruptSettingsActivity extends Activity {

    private static final int[] FOLLOWUP_MS = {4000, 6000, 10000};
    private static final String[] FOLLOWUP_LABELS = {"短 (4秒)", "中 (6秒)", "长 (10秒)"};

    private SettingsPage page;
    private SettingsRow followRow;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "打断与对话");
        setContentView(page);

        buildDialogSection();
        buildBargeSection();

        page.note("「允许说话打断」打开后，播报中说话即可打断它；设备检测到外放回声很强且当前采集链路"
                + "没有硬件 AEC 时，会自动改为喊唤醒词才打断，避免被自己的声音反复打断。");
    }

    // ---------------------------------------------------------------- 连续对话

    private void buildDialogSection() {
        SettingsSection sec = page.section("实时对话");

        sec.switchRow(IconDraw.INTERRUPT, "连续对话",
                "开启：回答结束自动接着听；关闭：回答结束退出聆听，需再次唤醒",
                Prefs.getBool(this, "dialog.continuous", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(InterruptSettingsActivity.this, "dialog.continuous", checked);
                    }
                });

        int ms = Prefs.getInt(this, "dialog.followupMs", 6000);
        int idx = followupIndex(ms);
        followRow = sec.segmentRow(IconDraw.CLOCK, "追问等待", FOLLOWUP_LABELS, idx,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        int v = FOLLOWUP_MS[index];
                        Prefs.setInt(InterruptSettingsActivity.this, "dialog.followupMs", v);
                        followRow.subtitle("回答结束后 " + (v / 1000) + " 秒内可接着说");
                    }
                });
        followRow.subtitle("回答结束后 " + (FOLLOWUP_MS[idx] / 1000) + " 秒内可接着说");
    }

    private static int followupIndex(int ms) {
        if (ms <= 5000) {
            return 0;
        }
        if (ms >= 8000) {
            return 2;
        }
        return 1;
    }

    // ---------------------------------------------------------------- 打断（唯一总开关）

    private void buildBargeSection() {
        SettingsSection sec = page.section("打断");
        String mode = Prefs.getString(this, "dialog.bargeIn", "keyword");
        boolean on = !"off".equals(mode);
        sec.switchRow(IconDraw.BOLT, "允许说话打断",
                "播报中说话即可打断；无 AEC 强回声时自动切换为喊唤醒词打断",
                on, new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setString(InterruptSettingsActivity.this, "dialog.bargeIn",
                                checked ? "auto" : "off");
                    }
                });
    }
}
