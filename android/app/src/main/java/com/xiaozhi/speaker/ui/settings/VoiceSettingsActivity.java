package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.AudioInput;
import com.xiaozhi.speaker.service.LocalKws;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.service.WakePinyin;
import com.xiaozhi.speaker.service.WakeWords;
import com.xiaozhi.speaker.ui.kit.IOSSlider;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.util.Perms;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 唤醒与语音：唤醒开关、灵敏度、内置 4 组本地关键词开关 + 中文自定义唤醒词、麦克风增益、硬件 AEC、实时电平自检。
 */
public class VoiceSettingsActivity extends Activity {

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private SettingsRow kwsRow;
    private SettingsRow customWordsRow;
    private final IOSSwitch[] wordSwitches = new IOSSwitch[WakeWords.BUILTIN_WORDS.length];
    private final boolean[] wordEnabled = new boolean[WakeWords.BUILTIN_WORDS.length];
    private SettingsRow sensRow;
    private SettingsRow thrRow;
    private SettingsRow boostRow;
    private SettingsRow gainRow;
    private SettingsRow aecRow;
    private final Throttle sensThrottle = new Throttle();
    private final Throttle kwsThrottle = new Throttle();
    private final Throttle gainThrottle = new Throttle();

    private LevelBar meter;
    private SettingsRow meterRow;
    private boolean meterOn;

    private BroadcastReceiver evReceiver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "唤醒与语音");
        setContentView(page);

        buildWakeSection();
        buildKwsSection();
        buildCustomWakeSection();
        buildMicSection();
        buildMeterSection();
        page.note("端侧仅运行轻量唤醒词识别，内置四组中文唤醒词：小智小智、小智同学、你好小智、小智你好；"
                + "还支持用中文添加自定义唤醒词，唤醒后再走云端对话。");
        page.note("「唤醒门限」越小、关键词增益越大 → 越容易被叫醒；远场/正常音量建议门限 0.10~0.18、增益 2.5。"
                + "叫不太醒就先把门限降到 0.12；误唤醒多再往上调回 0.20 以上。");

        registerEvents();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshKwsRow();
        syncWordSwitches();
        refreshCustomRow();
        refreshAecRow();
    }

    @Override
    protected void onPause() {
        super.onPause();
        setMeter(false);
        IOSSwitch sw = findSwitch(meterRow);
        if (sw != null) {
            sw.setChecked(false, false);
        }
    }

    @Override
    protected void onDestroy() {
        sensThrottle.stop();
        kwsThrottle.stop();
        gainThrottle.stop();
        ui.removeCallbacksAndMessages(null);
        unregisterEvents();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 唤醒

    private void buildWakeSection() {
        SettingsSection wake = page.section("唤醒");

        wake.switchRow(IconDraw.MIC, "语音唤醒", "说唤醒词即可叫醒小智",
                Prefs.getBool(this, "wake.enabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(VoiceSettingsActivity.this, "wake.enabled", checked);
                    }
                });

        float s = Prefs.getFloat(this, "wake.sensitivity", 0.62f);
        s = Math.max(0f, Math.min(1f, s));
        sensRow = wake.sliderRow(IconDraw.WAVE, "唤醒灵敏度", s, new IOSSlider.OnValueChange() {
            @Override
            public void onChanged(float value, boolean fromUser) {
                final float v = value;
                sensRow.subtitle(sensitivityLabel(v));
                sensThrottle.submit(new Runnable() {
                    @Override
                    public void run() {
                        commitSensitivity(v);
                    }
                });
            }
        });
        sensRow.subtitle(sensitivityLabel(s));

        // 端侧门限：0 = 自动（跟随灵敏度），手调后按绝对值写进 keywords.txt 的 # 位
        float kthr = WakeWords.clampKwsThreshold(
                Prefs.getFloat(this, "wake.kwsThreshold", WakeWords.DEFAULT_KWS_THRESHOLD));
        thrRow = wake.sliderRow(IconDraw.WAVE, "唤醒门限", normThreshold(kthr),
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final float v = denormThreshold(value);
                        thrRow.subtitle(kwsThresholdLabel(v));
                        kwsThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                commitKwsThreshold(v);
                            }
                        });
                    }
                });
        thrRow.subtitle(kwsThresholdLabel(kthr));

        float boost = WakeWords.clampKwsBoost(
                Prefs.getFloat(this, "wake.kwsScore", WakeWords.DEFAULT_KWS_BOOST));
        boostRow = wake.sliderRow(IconDraw.SPEAKER, "关键词增益", normBoost(boost),
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final float v = denormBoost(value);
                        boostRow.subtitle(kwsBoostLabel(v));
                        kwsThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                commitKwsBoost(v);
                            }
                        });
                    }
                });
        boostRow.subtitle(kwsBoostLabel(boost));
    }

    private static float normThreshold(float t) {
        if (!(t > 0.001f)) {
            return 1f; // 0 = 自动，滑块拉到最右
        }
        float v = (t - WakeWords.MIN_KWS_THRESHOLD) / (WakeWords.MAX_KWS_THRESHOLD - WakeWords.MIN_KWS_THRESHOLD);
        return Math.max(0f, Math.min(1f, v));
    }

    private static float denormThreshold(float v) {
        float x = Math.max(0f, Math.min(1f, v));
        if (x >= 0.999f) {
            return 0f; // 自动档
        }
        return Math.round((WakeWords.MIN_KWS_THRESHOLD
                + (WakeWords.MAX_KWS_THRESHOLD - WakeWords.MIN_KWS_THRESHOLD) * x) * 1000f) / 1000f;
    }

    private static float normBoost(float b) {
        float v = (WakeWords.clampKwsBoost(b) - WakeWords.MIN_KWS_BOOST)
                / (WakeWords.MAX_KWS_BOOST - WakeWords.MIN_KWS_BOOST);
        return Math.max(0f, Math.min(1f, v));
    }

    private static float denormBoost(float v) {
        float x = Math.max(0f, Math.min(1f, v));
        return Math.round((WakeWords.MIN_KWS_BOOST
                + (WakeWords.MAX_KWS_BOOST - WakeWords.MIN_KWS_BOOST) * x) * 100f) / 100f;
    }

    private String kwsThresholdLabel(float t) {
        if (!(t > 0.001f)) {
            return "自动 · 跟随灵敏度换算";
        }
        String hint = t <= 0.12f ? " · 很容易叫醒（安静环境）"
                : (t <= 0.20f ? " · 推荐（远场/正常音量）"
                : (t <= 0.32f ? " · 抗误唤醒" : " · 只认很近很清楚的发音"));
        return String.format(Locale.US, "%.3f (%d%%)", t, Math.round(t * 100)) + hint;
    }

    private String kwsBoostLabel(float b) {
        String hint = b >= 3.0f ? " · 极灵敏" : (b >= 2.0f ? " · 推荐" : " · 保守");
        return String.format(Locale.US, ":%.2f", b) + hint;
    }

    private void commitKwsThreshold(float t) {
        String tj = String.format(Locale.US, "%.3f", t);
        // 只落盘：SpeakerService 的 prefsListener 会按新旧配置比对并触发一次 LocalKws.reload()。
        // 这里不再直接 reload，否则一次滑块改动会并发拉起两次加载。
        Prefs.patch(this, "{\"wake\":{\"kwsThreshold\":" + tj + "}}");
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshKwsRow();
            }
        }, 700);
    }

    private void commitKwsBoost(float b) {
        String bj = String.format(Locale.US, "%.2f", b);
        // 同上：reload 交给 prefsListener 统一触发，避免一次修改两次重载。
        Prefs.patch(this, "{\"wake\":{\"kwsScore\":" + bj + "}}");
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshKwsRow();
            }
        }, 700);
    }

    private static float thresholdOf(float s) {
        return 0.74f - 0.22f * Math.max(0f, Math.min(1f, s));
    }

    private String sensitivityLabel(float s) {
        int pct = WakeWords.thresholdPercent(s);
        String mode = WakeWords.clampKwsThreshold(
                Prefs.getFloat(this, "wake.kwsThreshold", WakeWords.DEFAULT_KWS_THRESHOLD)) > 0f
                ? "（当前被手调门限覆盖）" : "";
        return "映射门限 " + pct + "%"
                + (s >= 0.7f ? " · 容易叫醒" : (s <= 0.3f ? " · 抗误唤醒" : " · 均衡")) + mode;
    }

    private void commitSensitivity(float s) {
        String sj = String.format(Locale.US, "%.4f", s);
        String tj = String.format(Locale.US, "%.3f", thresholdOf(s));
        // 动灵敏度 = 回到「自动门限」（0），让灵敏度重新接管；想锁死就用「唤醒门限」滑块。
        Prefs.patch(this, "{\"wake\":{\"sensitivity\":" + sj + ",\"threshold\":" + tj
                + ",\"kwsThreshold\":0}}");
    }

    // ---------------------------------------------------------------- 内置 4 组本地唤醒词 + 自定义

    private void buildKwsSection() {
        SettingsSection sec = page.section("离线唤醒词（内置 " + WakeWords.BUILTIN_WORDS.length + " 组）");
        kwsRow = sec.row(IconDraw.MIC, "唤醒引擎", "", false);
        refreshKwsRow();

        syncWordStateFromPrefs();
        for (int i = 0; i < WakeWords.BUILTIN_WORDS.length; i++) {
            final int idx = i;
            final String word = WakeWords.BUILTIN_WORDS[i];
            SettingsRow r = sec.switchRow(IconDraw.SPEAKER, word,
                    "喊「" + word + "」本地直接唤醒",
                    wordEnabled[idx], new IOSSwitch.OnCheckedChange() {
                        @Override
                        public void onChanged(boolean checked) {
                            onWordToggle(idx, checked);
                        }
                    });
            wordSwitches[idx] = findSwitch(r);
        }
    }

    private void syncWordStateFromPrefs() {
        JSONArray a = Prefs.words(this);
        for (int i = 0; i < WakeWords.BUILTIN_WORDS.length; i++) {
            String target = WakeWords.BUILTIN_WORDS[i];
            boolean found = false;
            if (a != null) {
                for (int j = 0; j < a.length(); j++) {
                    if (target.equals(a.optString(j, "").trim())) {
                        found = true;
                        break;
                    }
                }
            }
            wordEnabled[i] = found;
        }
        boolean any = false;
        for (boolean on : wordEnabled) {
            if (on) {
                any = true;
                break;
            }
        }
        if (!any) {
            for (int i = 0; i < wordEnabled.length; i++) {
                wordEnabled[i] = true;
            }
        }
    }

    private void syncWordSwitches() {
        syncWordStateFromPrefs();
        for (int i = 0; i < wordSwitches.length; i++) {
            if (wordSwitches[i] != null) {
                wordSwitches[i].setChecked(wordEnabled[i], false);
            }
        }
    }

    private void onWordToggle(int idx, boolean checked) {
        if (!checked) {
            int otherOn = 0;
            for (int i = 0; i < wordEnabled.length; i++) {
                if (i != idx && wordEnabled[i]) {
                    otherOn++;
                }
            }
            if (otherOn == 0) {
                if (wordSwitches[idx] != null) {
                    wordSwitches[idx].setChecked(true, false);
                }
                Toast2.show(this, "至少保留一组唤醒词");
                return;
            }
        }
        wordEnabled[idx] = checked;
        JSONArray arr = new JSONArray();
        for (int i = 0; i < WakeWords.BUILTIN_WORDS.length; i++) {
            if (wordEnabled[i]) {
                arr.put(WakeWords.BUILTIN_WORDS[i]);
            }
        }
        // 保留用户自定义唤醒词（中文或音素行），切内置开关不能把它们冲掉
        for (String custom : customWords()) {
            arr.put(custom);
        }
        try {
            Prefs.patch(this, new JSONObject().put("wake", new JSONObject().put("words", arr)));
        } catch (Throwable t) {
            Toast2.show(this, "保存唤醒词失败");
            return;
        }
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshKwsRow();
                refreshCustomRow();
            }
        }, 450);
    }

    // ---------------------------------------------------------------- 自定义唤醒词

    private static boolean isBuiltinWord(String w) {
        for (String b : WakeWords.BUILTIN_WORDS) {
            if (b.equals(w)) {
                return true;
            }
        }
        return false;
    }

    /** 当前配置里的非内置唤醒词（中文自定义词或高级音素行）。 */
    private List<String> customWords() {
        List<String> out = new ArrayList<String>();
        JSONArray arr = Prefs.words(this);
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String w = arr.optString(i, "").trim();
                if (w.length() > 0 && !isBuiltinWord(w) && !out.contains(w)) {
                    out.add(w);
                }
            }
        }
        return out;
    }

    private void buildCustomWakeSection() {
        SettingsSection sec = page.section("自定义唤醒词（中文）");
        customWordsRow = sec.row(IconDraw.MIC, "我的唤醒词", "", true);
        refreshCustomRow();
        Ui.clickable(customWordsRow, new Runnable() {
            @Override
            public void run() {
                showCustomWordsDialog();
            }
        });
    }

    private void refreshCustomRow() {
        if (customWordsRow == null) {
            return;
        }
        List<String> list = customWords();
        if (list.isEmpty()) {
            customWordsRow.subtitle("点击添加中文唤醒词，例如：小爱同学");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String w : list) {
            if (sb.length() > 0) {
                sb.append('、');
            }
            sb.append(w);
        }
        customWordsRow.subtitle("当前：" + sb + "（点击编辑）");
    }

    private void showCustomWordsDialog() {
        final EditText et = new EditText(this);
        et.setSingleLine(false);
        et.setMinLines(2);
        et.setMaxLines(5);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        et.setBackground(Ui.round(Theme.CONTROL_BG, 12));
        int pad = Ui.dp(12);
        et.setPadding(pad, pad, pad, pad);
        et.setHint("多个用逗号或换行分隔，例如：小爱同学，你好小度");
        List<String> cur = customWords();
        StringBuilder init = new StringBuilder();
        for (String w : cur) {
            if (init.length() > 0) {
                init.append('，');
            }
            init.append(w);
        }
        et.setText(init.toString());
        new android.app.AlertDialog.Builder(this)
                .setTitle("自定义唤醒词")
                .setView(et)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        saveCustomWords(et.getText() == null ? "" : et.getText().toString());
                    }
                })
                .show();
    }

    private void saveCustomWords(String raw) {
        java.util.Set<String> tokens = LocalKws.tokens(this);
        String[] parts = raw.split("[,\n，、;；]+");
        List<String> customs = new ArrayList<String>();
        for (String p : parts) {
            String w = p == null ? "" : p.trim();
            if (w.length() == 0) {
                continue;
            }
            if (isBuiltinWord(w)) {
                continue; // 内置词由上方开关管理
            }
            if (w.indexOf(' ') >= 0 || w.indexOf('\t') >= 0) {
                // 高级写法：直接写音素行（x iǎo zh ì @小智）
                String why = WakeWords.validateLine(w, tokens);
                if (why != null) {
                    Toast2.show(this, "自定义唤醒词「" + w + "」无效：" + why);
                    return;
                }
            } else if (!WakePinyin.isChineseWord(w) || w.length() > 10) {
                Toast2.show(this, "「" + w + "」请填写 2~10 个汉字，例如：小爱同学");
                return;
            } else if (WakePinyin.toLine(w) == null) {
                Toast2.show(this, "「" + w + "」里的字暂不支持转成拼音");
                return;
            }
            if (!customs.contains(w)) {
                customs.add(w);
            }
        }
        JSONArray arr = new JSONArray();
        // 保留当前启用的内置词
        JSONArray cur = Prefs.words(this);
        if (cur != null) {
            for (int i = 0; i < cur.length(); i++) {
                String w = cur.optString(i, "").trim();
                if (isBuiltinWord(w) && !contains(arr, w)) {
                    arr.put(w);
                }
            }
        }
        for (String w : customs) {
            arr.put(w);
        }
        if (arr.length() == 0) {
            Toast2.show(this, "至少保留一个唤醒词");
            return;
        }
        try {
            Prefs.patch(this, new JSONObject().put("wake", new JSONObject().put("words", arr)));
        } catch (Throwable t) {
            Toast2.show(this, "保存唤醒词失败");
            return;
        }
        Toast2.show(this, "已保存，正在重载唤醒词");
        refreshCustomRow();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshKwsRow();
            }
        }, 700);
    }

    private static boolean contains(JSONArray arr, String w) {
        for (int i = 0; i < arr.length(); i++) {
            if (w.equals(arr.optString(i, ""))) {
                return true;
            }
        }
        return false;
    }

    private void refreshKwsRow() {
        if (kwsRow == null) {
            return;
        }
        boolean ready = LocalKws.get().isReady();
        kwsRow.value(ready ? "已加载" : "未就绪");
        if (ready) {
            String sub = "生效：" + LocalKws.get().activeWords()
                    + " · 门限 " + Math.round(LocalKws.get().threshold() * 100f) + "%"
                    + " · 增益 :" + String.format(Locale.US, "%.2f", LocalKws.get().boost());
            int dropped = LocalKws.get().droppedFrames();
            if (dropped > 0) {
                sub += " · 丢帧 " + dropped;
            }
            kwsRow.subtitle(sub);
        } else {
            String why = LocalKws.get().reason();
            kwsRow.subtitle(why.length() == 0 ? "正在加载唤醒引擎…" : why);
        }
    }

    // ---------------------------------------------------------------- 麦克风

    private void buildMicSection() {
        SettingsSection mic = page.section("麦克风");

        mic.switchRow(IconDraw.WAVE, "自动增益（远场 AGC）",
                "自动抬升远距离或轻声说话的电平（最高 +30 dB 柔和限幅）",
                Prefs.getBool(this, "audio.autoGain", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(VoiceSettingsActivity.this, "audio.autoGain", checked);
                    }
                });

        float gain = Prefs.getFloat(this, "audio.inputGain", 2.2f);
        gain = Math.max(0.5f, Math.min(4.0f, gain));
        gainRow = mic.sliderRow(IconDraw.VOLUME, "输入增益", (gain - 0.5f) / 3.5f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final float g = Math.round((0.5f + 3.5f * value) * 100f) / 100f;
                        gainRow.subtitle("×" + String.format(Locale.US, "%.2f", g));
                        gainThrottle.submit(new Runnable() {
                            @Override
                            public void run() {
                                Prefs.setFloat(VoiceSettingsActivity.this, "audio.inputGain", g);
                            }
                        });
                    }
                });
        gainRow.subtitle("×" + String.format(Locale.US, "%.2f", gain));

        aecRow = mic.switchRow(IconDraw.SPEAKER, "通话降噪与回声消除（AEC / NS）",
                aecSubtitle(),
                Prefs.getBool(this, "audio.aec", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(VoiceSettingsActivity.this, "audio.aec", checked);
                    }
                });
    }

    /**
     * AcousticEchoCanceler.isAvailable() 只表示 Android 的“效果接口”是否暴露；
     * 很多手机把 AEC 做在 VOICE_COMMUNICATION 的 HAL 通话链路里，此接口返回 false
     * 但硬件回声消除实际可用。这里不能再用它推断“本机没有 AEC”。
     */
    private void refreshAecRow() {
        if (aecRow == null) {
            return;
        }
        aecRow.subtitle(aecSubtitle());
    }

    private static String aecSubtitle() {
        String run = SpeakerService.audioDiagnostics();
        if (run != null && run.length() > 0 && !"麦克风未启动".equals(run)) {
            return run;
        }
        boolean api = AudioInput.effectAecApiAvailable();
        return "播放/对话时自动走系统通话链路（HAL AEC/NS）"
                + (api ? " · AcousticEchoCanceler 接口可用"
                : " · 未暴露效果接口≠没有 AEC，实际以运行链路为准");
    }

    // ---------------------------------------------------------------- 自检电平

    private void buildMeterSection() {
        SettingsSection sec = page.section("麦克风自检");
        meter = new LevelBar(this);
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(6));
        box.addView(meter, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(58)));
        sec.addFull(box);
        meterRow = sec.switchRow(IconDraw.WAVE, "实时输入电平", "每 0.5 秒刷新一次", false,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        setMeter(checked);
                    }
                });
        page.note("说话时电平应在 -30 以上；一直低于 -50 说明麦克风被静音或权限没给。");
    }

    private IOSSwitch findSwitch(View v) {
        if (v instanceof IOSSwitch) {
            return (IOSSwitch) v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                IOSSwitch found = findSwitch(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private void setMeter(boolean on) {
        if (meterOn == on) {
            return;
        }
        meterOn = on;
        if (on) {
            if (!Perms.hasMic(this)) {
                Toast2.show(this, "先给录音权限，才能看到输入电平");
                meterOn = false;
                return;
            }
            ui.removeCallbacks(tick);
            ui.post(tick);
        } else {
            ui.removeCallbacks(tick);
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!meterOn) {
                return;
            }
            bg.execute(new Runnable() {
                @Override
                public void run() {
                    final String raw = CoreBridge.request("{\"cmd\":\"diag\"}");
                    final float db = parseVad(raw);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (meter != null) {
                                meter.setDb(db);
                            }
                            if (meterOn) {
                                ui.postDelayed(tick, 500);
                            }
                        }
                    });
                }
            });
        }
    };

    private float parseVad(String raw) {
        try {
            return (float) new JSONObject(raw).optDouble("vad_db", -60d);
        } catch (Exception e) {
            return -60f;
        }
    }

    private final class LevelBar extends View {
        private float db = -60f;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        LevelBar(Context c) {
            super(c);
            setWillNotDraw(false);
        }

        void setDb(float v) {
            db = Math.max(-60f, Math.min(0f, v));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float top = Ui.dp(24);
            float h = Math.max(Ui.dp(10), getHeight() - Ui.dp(30));
            float rad = h / 2f;

            p.setStyle(Paint.Style.FILL);
            p.setColor(Theme.CONTROL_BG);
            r.set(0, top, w, top + h);
            canvas.drawRoundRect(r, rad, rad, p);

            float t = (db + 60f) / 60f;
            float fill = Math.max(h, w * t);
            int color = db >= -30f ? Theme.GREEN : (db >= -45f ? Theme.YELLOW : Theme.TEXT_FAINT);
            p.setColor(color);
            r.set(0, top, fill, top + h);
            canvas.drawRoundRect(r, rad, rad, p);

            p.setTextSize(Theme.sp(Theme.T_TINY));
            p.setColor(Theme.TEXT_FAINT);
            p.setTextAlign(Paint.Align.LEFT);
            canvas.drawText("-60", 0, top - Ui.dp(7), p);
            p.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("-30", w * 0.5f, top - Ui.dp(7), p);
            p.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText("0 dBFS", w, top - Ui.dp(7), p);
            p.setTextAlign(Paint.Align.LEFT);

            p.setColor(db >= -30f ? Theme.GREEN : Theme.TEXT_DIM);
            p.setTextSize(Theme.sp(Theme.T_SUB));
            p.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(String.format(Locale.US, "%.1f dBFS", db), w, getHeight() - Ui.dp(2), p);
            p.setTextAlign(Paint.Align.LEFT);
        }
    }

    // ---------------------------------------------------------------- 事件 / 工具

    private void registerEvents() {
        evReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (!SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                if (!"kws_ready".equals(i.getStringExtra("type"))) {
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        refreshKwsRow();
                    }
                });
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
        if (code == 102 && !Perms.hasMic(this)) {
            Toast2.show(this, "没有录音权限");
        }
    }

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
