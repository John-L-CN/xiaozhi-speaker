package com.tangbao.remote;

import android.os.Bundle;

import com.tangbao.remote.ui.kit.AppDialog;
import com.tangbao.remote.ui.kit.IconDraw;
import com.tangbao.remote.ui.kit.IOSSlider;
import com.tangbao.remote.ui.kit.IOSSwitch;
import com.tangbao.remote.ui.kit.SegmentedControl;
import com.tangbao.remote.ui.kit.SettingsPage;
import com.tangbao.remote.ui.kit.SettingsRow;
import com.tangbao.remote.ui.kit.SettingsSection;
import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;
import com.tangbao.remote.ui.kit.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 远程音箱「语音与唤醒」原生设置页。 */
public class RemoteVoiceSettingsActivity extends RemoteBaseActivity {

    private static final String[] BARGE_IDS = {"off", "keyword", "auto"};
    private static final String[] BARGE_LABELS = {"关闭", "唤醒词（默认）", "实时说话（强回声时自动回退）"};
    private static final String[] ENGINE_IDS = {"doubao", "cloud", "system"};
    private static final String[] ENGINE_LABELS = {"豆包语音", "自定义接口", "系统自带"};

    private SettingsSection wakeSec;
    private SettingsSection ttsSec;
    private float pendingSpeed = -1f;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SettingsPage p = newPage("语音与唤醒");
        wakeSec = p.section("离线唤醒与连续对话");
        ttsSec = p.section("语音播报（TTS）");

        SettingsSection testSec = p.section("试听");
        SettingsRow ttsTestRow = testSec.row(IconDraw.VOLUME, "试听一句播报", "让音箱立即开口说一句话", true);
        ttsTestRow.iconColor(Theme.GREEN);
        Ui.clickable(ttsTestRow, new Runnable() {
            @Override
            public void run() {
                bg.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            api.testTts("你好，我是糖包音箱，手机遥控器语音测试正常");
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    Toast2.show(RemoteVoiceSettingsActivity.this, "已在音箱上提交播报");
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
        });
        p.note("容易误唤醒时选「保守」，远处叫不醒时选「灵敏」。播报时可连着说唤醒词和新指令。");
        loadConfig(null);
    }

    @Override
    protected void bindRows() {
        final JSONObject wake = sectionOf(cfg, "wake");
        final JSONObject dlg = sectionOf(cfg, "dialog");
        final JSONObject tts = sectionOf(cfg, "tts");

        wakeSec.clearRows();
        wakeSec.switchRow(IconDraw.MIC, "开启语音唤醒", "说唤醒词叫醒音箱", wake.optBoolean("enabled", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        if (!binding) try {
                            patchConfig("wake", new JSONObject().put("enabled", checked), null);
                        } catch (Throwable ignored) {}
                    }
                });
        String[] levels = {"conservative", "standard", "sensitive"};
        String[] labels = {"保守", "标准", "灵敏"};
        double sensitivity = wake.optDouble("sensitivity", 0.62);
        int known = java.util.Arrays.asList(levels).indexOf(wake.optString("level", ""));
        int selected = known >= 0 ? known : sensitivity >= 0.735 ? 2 : sensitivity <= 0.46 ? 0 : 1;
        SettingsRow sensitivityRow = wakeSec.row(IconDraw.WAVE, "唤醒灵敏度",
                known >= 0 ? labels[selected] : "自定义（接近" + labels[selected] + "）", true);
        Ui.clickable(sensitivityRow, () -> AppDialog.pick(this, "唤醒灵敏度", labels, selected, index -> {
            try {
                patchConfig("wake", new JSONObject().put("level", levels[index]), "唤醒灵敏度已更新");
            } catch (org.json.JSONException e) {
                handleError(e, null);
            }
        }));
        wakeSec.switchRow(IconDraw.CLOCK, "连续对话追问", "播报结束后继续听下一句", dlg.optBoolean("continuous", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        if (!binding) try {
                            patchConfig("dialog", new JSONObject().put("continuous", checked), null);
                        } catch (Throwable ignored) {}
                    }
                });
        SettingsRow followMsRow = wakeSec.row(IconDraw.INFO, "追问等待时长",
                (dlg.optInt("followupMs", 6000) / 1000) + " 秒 · 点击修改", true);
        int wait = dlg.optInt("followupMs", 6000);
        Ui.clickable(followMsRow, () -> AppDialog.pick(this, "追问等待时长",
                new String[]{"短 · 4 秒", "标准 · 6 秒", "长 · 10 秒"},
                wait <= 5000 ? 0 : wait >= 8000 ? 2 : 1, index -> {
                    try {
                        patchConfig("dialog", new JSONObject().put("followupMs",
                                new int[]{4000, 6000, 10000}[index]), "已保存");
                    } catch (org.json.JSONException e) {
                        handleError(e, null);
                    }
                }));
        String mode = dlg.optString("bargeIn", "keyword");
        final String curBarge = "any".equals(mode) ? "auto" : mode;
        String bLabel = "仅唤醒词打断";
        for (int i = 0; i < BARGE_IDS.length; i++) if (BARGE_IDS[i].equals(curBarge)) bLabel = BARGE_LABELS[i];
        SettingsRow bRow = wakeSec.row(IconDraw.INTERRUPT, "打断方式", bLabel, true);
        Ui.clickable(bRow, new Runnable() {
            @Override
            public void run() {
                String cur = curBarge;
                int sel = 0;
                for (int i = 0; i < BARGE_IDS.length; i++) if (BARGE_IDS[i].equals(cur)) sel = i;
                AppDialog.pick(RemoteVoiceSettingsActivity.this, "打断方式", BARGE_LABELS, sel, new AppDialog.OnPick() {
                    @Override
                    public void onPick(int which) {
                        try {
                            patchConfig("dialog", new JSONObject().put("bargeIn", BARGE_IDS[which]), "打断方式已更新");
                        } catch (Throwable ignored) {}
                    }
                });
            }
        });

        ttsSec.clearRows();
        String eng = tts.optString("engine", "doubao");
        int esel = 0;
        for (int i = 0; i < ENGINE_IDS.length; i++) if (ENGINE_IDS[i].equals(eng)) esel = i;
        ttsSec.segmentRow(IconDraw.SPEAKER, "播报声音来源", ENGINE_LABELS, esel, new SegmentedControl.OnSelect() {
            @Override
            public void onSelect(int index) {
                if (binding) return;
                try {
                    patchConfig("tts", new JSONObject().put("engine", ENGINE_IDS[index]), null);
                } catch (Throwable ignored) {}
            }
        });
        final String voiceId = tts.optString("doubaoVoice", "");
        SettingsRow voiceRow = ttsSec.row(IconDraw.MUSIC, "豆包播报声音", voiceId, true);
        voiceRow.iconColor(Theme.ACCENT);
        Ui.clickable(voiceRow, new Runnable() {
            @Override
            public void run() {
                showVoicePicker();
            }
        });
        double speed = tts.optDouble("doubaoSpeed", 1.0);
        ttsSec.sliderRow(IconDraw.VOLUME, "豆包语速 " + String.format(Locale.US, "%.2fx", speed),
                (float) ((speed - 0.5) / 1.5), new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        if (!fromUser || binding) return;
                        pendingSpeed = Math.round((0.5f + value * 1.5f) * 20f) / 20f;
                        scheduleSpeedPatch();
                    }
                });
    }

    private void scheduleSpeedPatch() {
        ui.removeCallbacks(speedTask);
        ui.postDelayed(speedTask, 350);
    }

    private final Runnable speedTask = new Runnable() {
        @Override
        public void run() {
            if (pendingSpeed < 0) return;
            try {
                patchConfig("tts", new JSONObject().put("doubaoSpeed", (double) pendingSpeed), null);
            } catch (Throwable ignored) {}
        }
    };

    private void showVoicePicker() {
        Toast2.show(this, "正在读取豆包声音列表…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = api.doubaoVoices();
                    JSONArray arr = o.optJSONArray("voices");
                    final List<String> ids = new ArrayList<>();
                    final List<String> names = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject v = arr.optJSONObject(i);
                            if (v == null) continue;
                            String sid = v.optString("styleId", "");
                            if (sid.isEmpty()) continue;
                            ids.add(sid);
                            names.add(v.optString("name", sid) + "（" + v.optString("gender", "") + "）");
                        }
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (names.isEmpty()) {
                                Toast2.show(RemoteVoiceSettingsActivity.this, "未取到声音列表（请确认音箱已登录豆包）");
                                return;
                            }
                            String curId = sectionOf(cfg, "tts").optString("doubaoVoice", "");
                            int cur = ids.indexOf(curId);
                            AppDialog.pick(RemoteVoiceSettingsActivity.this, "选择豆包播报声音", names, Math.max(0, cur),
                                    new AppDialog.OnPick() {
                                        @Override
                                        public void onPick(int which) {
                                            try {
                                                patchConfig("tts", new JSONObject().put("doubaoVoice", ids.get(which)), "播报声音已切换");
                                            } catch (Throwable ignored) {}
                                        }
                                    });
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
