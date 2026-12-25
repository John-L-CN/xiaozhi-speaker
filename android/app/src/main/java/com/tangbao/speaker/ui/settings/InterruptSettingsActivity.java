package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.os.Bundle;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SegmentedControl;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;

/** 连续对话与播报打断方式。 */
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

        page.note("唤醒词模式下可以把唤醒词和指令连着说。实时模式下直接说新指令即可，强回声时可能自动退回唤醒词模式。");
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

    private void buildBargeSection() {
        SettingsSection sec = page.section("播报打断");
        String mode = Prefs.getString(this, "dialog.bargeIn", "keyword");
        int selected = "off".equals(mode) ? 0 : ("auto".equals(mode) || "any".equals(mode)) ? 2 : 1;
        String[] values = {"off", "keyword", "auto"};
        sec.segmentRow(IconDraw.BOLT, "打断方式", new String[]{"关闭", "唤醒词", "实时说话"},
                selected, index -> Prefs.setString(this, "dialog.bargeIn", values[index]));
    }
}
