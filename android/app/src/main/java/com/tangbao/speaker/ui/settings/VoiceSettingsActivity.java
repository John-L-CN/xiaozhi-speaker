package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.AudioInput;
import com.tangbao.speaker.service.LocalKws;
import com.tangbao.speaker.service.SpeakerService;
import com.tangbao.speaker.service.WakePinyin;
import com.tangbao.speaker.service.WakeWords;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SegmentedControl;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.util.Perms;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 唤醒与语音：唤醒开关、一个灵敏度档位（更灵敏 / 标准 / 更保守）、内置 4 组本地关键词开关
 * + 中文自定义唤醒词。增益、门限、AGC 与 AEC 已由算法自动管理，界面不再暴露调节旋钮；
 * 仅保留只读的麦克风自检（默认折叠）。
 */
public class VoiceSettingsActivity extends Activity {

    /** 档位分段控件顺序：更灵敏 / 标准 / 更保守。 */
    private static final String[] LEVELS = {
            WakeWords.LEVEL_SENSITIVE, WakeWords.LEVEL_STANDARD, WakeWords.LEVEL_CONSERVATIVE
    };

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private SettingsRow kwsRow;
    private LinearLayout wordGridBox;
    private final boolean[] wordEnabled = new boolean[WakeWords.BUILTIN_WORDS.length];
    private SettingsRow levelRow;
    private SettingsRow aecRow;

    private LevelBar meter;
    private SettingsRow meterRow;
    private boolean meterOn;

    private final LocalKws.Listener kwsListener = new LocalKws.Listener() {
        @Override
        public void onKwsChanged() {
            refreshKwsRow();
            rebuildWordGrid();
        }
    };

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
        buildAdvancedSection();
        page.note("唤醒只需要一个灵敏度档位：标准适合大多数场景；远场或小声叫不醒选「更灵敏」，"
                + "电视/聊天误唤醒多选「更保守」。增益、门限与回声消除已自动管理，无需手动调节。");
        page.note("端侧仅运行轻量唤醒词识别，内置三组中文唤醒词：糖包糖包、你好糖包、糖包你好；"
                + "还支持用中文添加自定义唤醒词，唤醒后再走云端对话。");

        registerEvents();
    }

    @Override
    protected void onResume() {
        super.onResume();
        LocalKws.get().addListener(kwsListener);
        refreshKwsRow();
        rebuildWordGrid();
        refreshAecRow();
    }

    @Override
    protected void onPause() {
        LocalKws.get().removeListener(kwsListener);
        super.onPause();
        setMeter(false);
        IOSSwitch sw = findSwitch(meterRow);
        if (sw != null) {
            sw.setChecked(false, false);
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        unregisterEvents();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 唤醒

    private void buildWakeSection() {
        SettingsSection wake = page.section("唤醒");

        wake.switchRow(IconDraw.MIC, "语音唤醒", "说唤醒词即可叫醒糖包音箱",
                Prefs.getBool(this, "wake.enabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(VoiceSettingsActivity.this, "wake.enabled", checked);
                    }
                });

        // 唯一的唤醒灵敏度旋钮：三档，门限/加权等由档位统一换算（旧的自定义参数在选档后接管）
        final String cur = currentLevel();
        String[] labels = {"更灵敏", "标准", "更保守"};
        levelRow = wake.segmentRow(IconDraw.WAVE, "唤醒灵敏度", labels, levelIndex(cur),
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        final String level = LEVELS[index];
                        Prefs.patch(VoiceSettingsActivity.this, WakeWords.patchForLevel(level));
                        levelRow.subtitle(levelSubtitle(level));
                        ui.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                refreshKwsRow();
                            }
                        }, 500);
                    }
                });
        levelRow.subtitle(levelSubtitle(cur));
    }

    private static int levelIndex(String level) {
        String l = WakeWords.normalizeLevel(level);
        if (WakeWords.LEVEL_SENSITIVE.equals(l)) {
            return 0;
        }
        if (WakeWords.LEVEL_CONSERVATIVE.equals(l)) {
            return 2;
        }
        return 1;
    }

    /** 当前回显的档位：显式档位优先；旧配置按灵敏度推断最接近的一档。 */
    private String currentLevel() {
        String l = WakeWords.normalizeLevel(Prefs.getString(this, "wake.level", ""));
        if (l.length() > 0) {
            return l;
        }
        return WakeWords.levelOf(Prefs.getFloat(this, "wake.sensitivity", 0.62f));
    }

    private String levelSubtitle(String level) {
        String l = WakeWords.normalizeLevel(level);
        String text;
        if (WakeWords.LEVEL_SENSITIVE.equals(l)) {
            text = "更容易叫醒 · 适合远场或说话轻声";
        } else if (WakeWords.LEVEL_CONSERVATIVE.equals(l)) {
            text = "更抗误唤醒 · 适合电视/聊天声较多的环境";
        } else {
            text = "推荐 · 兼顾远场拾音与抗误唤醒";
        }
        if (hasLegacyCustomTuning()) {
            text += " · 当前沿用旧的自定义门限/增益，选一次档位后统一接管";
        }
        return text;
    }

    /** 旧配置（没有 level 字段）是否改过门限/增益/灵敏度，用于提示一次「选档归一化」。 */
    private boolean hasLegacyCustomTuning() {
        if (WakeWords.isValidLevel(Prefs.getString(this, "wake.level", ""))) {
            return false;
        }
        float sens = Prefs.getFloat(this, "wake.sensitivity", 0.62f);
        String inferred = WakeWords.levelOf(sens);
        float kt = WakeWords.clampKwsThreshold(
                Prefs.getFloat(this, "wake.kwsThreshold", WakeWords.DEFAULT_KWS_THRESHOLD));
        float ks = WakeWords.clampKwsBoost(
                Prefs.getFloat(this, "wake.kwsScore", WakeWords.DEFAULT_KWS_BOOST));
        if (Math.abs(sens - WakeWords.levelSensitivity(inferred)) > 0.02f) {
            return true;
        }
        if (kt > 0.001f && Math.abs(kt - WakeWords.levelKwsThreshold(inferred)) > 0.005f) {
            return true;
        }
        return Math.abs(ks - WakeWords.DEFAULT_KWS_BOOST) > 0.005f;
    }

    // ---------------------------------------------------------------- 离线唤醒词（内置 + 自定义紧凑标签网格）

    private void buildKwsSection() {
        SettingsSection sec = page.section("离线唤醒词");
        kwsRow = sec.row(IconDraw.MIC, "唤醒引擎", "", false);
        refreshKwsRow();

        wordGridBox = Ui.column(this);
        Ui.pad(wordGridBox, 14f, 10f, 14f, 14f);
        sec.addFull(wordGridBox);
        rebuildWordGrid();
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
        boolean any = !customWords().isEmpty();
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

    /** 以 2~3 列紧凑苹果风胶囊网格展示内置唤醒词 + 已添加的自定义唤醒词 + 添加入口。 */
    private void rebuildWordGrid() {
        if (wordGridBox == null) {
            return;
        }
        syncWordStateFromPrefs();
        List<String> customs = customWords();
        wordGridBox.removeAllViews();

        DisplayMetrics dm = getResources().getDisplayMetrics();
        float widthDp = dm.widthPixels / Math.max(1f, dm.density);
        int cols = widthDp >= 520f ? 3 : 2;

        List<View> chips = new ArrayList<View>();
        for (int i = 0; i < WakeWords.BUILTIN_WORDS.length; i++) {
            final int idx = i;
            final String word = WakeWords.BUILTIN_WORDS[i];
            final boolean on = wordEnabled[i];
            chips.add(buildWordChip(word, on ? "✓" : "", on, false, new Runnable() {
                @Override
                public void run() {
                    onWordToggle(idx, !wordEnabled[idx]);
                }
            }));
        }
        for (final String cw : customs) {
            String display = cw;
            int at = display.indexOf('@');
            if (at >= 0 && at + 1 < display.length()) {
                display = display.substring(at + 1).trim();
            }
            chips.add(buildWordChip(display, "×", true, true, new Runnable() {
                @Override
                public void run() {
                    removeCustomWord(cw);
                }
            }));
        }
        chips.add(buildAddChip());

        int gap = Ui.dp(8f);
        for (int i = 0; i < chips.size(); i += cols) {
            LinearLayout row = Ui.row(this);
            LinearLayout.LayoutParams rlp = Ui.llp(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                rlp.topMargin = gap;
            }
            for (int c = 0; c < cols; c++) {
                int pos = i + c;
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (c > 0) {
                    clp.leftMargin = gap;
                }
                if (pos < chips.size()) {
                    row.addView(chips.get(pos), clp);
                } else {
                    row.addView(new View(this), clp);
                }
            }
            wordGridBox.addView(row, rlp);
        }

        TextView hint = Ui.text(this,
                "点按内置词开关；点按绿色自定义词可移除，或点「+ 自定义」批量编辑",
                Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        LinearLayout.LayoutParams hlp = Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(10f);
        wordGridBox.addView(hint, hlp);
    }

    private View buildWordChip(String label, String badge, boolean active, boolean isCustom,
                               Runnable onClick) {
        LinearLayout chip = Ui.row(this);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setMinimumHeight(Ui.dp(40f));
        Ui.pad(chip, 12f, 8f, 12f, 8f);
        int accent = isCustom ? Theme.GREEN : Theme.ACCENT;
        if (active) {
            Ui.bg(chip, Ui.roundStroke(
                    Theme.alpha(accent, Theme.isDark() ? 0.22f : 0.12f),
                    12f, Theme.alpha(accent, 0.45f), 0.9f));
        } else {
            Ui.bg(chip, Ui.roundStroke(Theme.CONTROL_BG, 12f, Theme.STROKE, 0.6f));
        }
        TextView tv = Ui.text(this, label, Theme.T_SUB,
                active ? accent : Theme.TEXT_DIM, active ? Theme.medium() : Theme.regular());
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        chip.addView(tv, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (badge != null && badge.length() > 0) {
            TextView bv = Ui.text(this, badge, Theme.T_SUB,
                    Theme.alpha(accent, 0.85f), Theme.medium());
            LinearLayout.LayoutParams blp = Ui.llp(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = Ui.dp(6f);
            chip.addView(bv, blp);
        }
        Ui.clickable(chip, onClick);
        return chip;
    }

    private View buildAddChip() {
        LinearLayout chip = Ui.row(this);
        chip.setGravity(Gravity.CENTER);
        chip.setMinimumHeight(Ui.dp(40f));
        Ui.pad(chip, 12f, 8f, 12f, 8f);
        Ui.bg(chip, Ui.roundStroke(Theme.CONTROL_BG, 12f, Theme.alpha(Theme.ACCENT, 0.4f), 0.8f));
        TextView tv = Ui.text(this, "+ 自定义", Theme.T_SUB, Theme.ACCENT, Theme.medium());
        tv.setSingleLine(true);
        chip.addView(tv);
        Ui.clickable(chip, new Runnable() {
            @Override
            public void run() {
                showCustomWordsDialog();
            }
        });
        return chip;
    }

    private void onWordToggle(int idx, boolean checked) {
        syncWordStateFromPrefs();
        List<String> customs = customWords();
        if (!checked) {
            int otherOn = customs.size();
            for (int i = 0; i < wordEnabled.length; i++) {
                if (i != idx && wordEnabled[i]) {
                    otherOn++;
                }
            }
            if (otherOn == 0) {
                Toast2.show(this, "至少保留一组唤醒词");
                return;
            }
        }
        wordEnabled[idx] = checked;
        persistWakeWords(customs);
    }

    private void removeCustomWord(String word) {
        syncWordStateFromPrefs();
        List<String> customs = customWords();
        customs.remove(word);
        int enabledBuiltins = 0;
        for (boolean on : wordEnabled) {
            if (on) {
                enabledBuiltins++;
            }
        }
        if (enabledBuiltins + customs.size() == 0) {
            Toast2.show(this, "至少保留一组唤醒词");
            return;
        }
        persistWakeWords(customs);
        Toast2.show(this, "已移除唤醒词「" + word + "」");
    }

    private void persistWakeWords(List<String> customs) {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < WakeWords.BUILTIN_WORDS.length; i++) {
            if (wordEnabled[i]) {
                arr.put(WakeWords.BUILTIN_WORDS[i]);
            }
        }
        for (String custom : customs) {
            arr.put(custom);
        }
        try {
            Prefs.patch(this, new JSONObject().put("wake", new JSONObject().put("words", arr)));
        } catch (Throwable t) {
            Toast2.show(this, "保存唤醒词失败");
            return;
        }
        rebuildWordGrid();
        refreshKwsRow();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshKwsRow();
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

    /** 纯苹果风圆角弹窗，替代原生老安卓 AlertDialog。 */
    private void showCustomWordsDialog() {
        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = Ui.column(this);
        Ui.bg(card, Ui.roundStroke(Theme.CARD, 20f, Theme.STROKE, 0.8f));

        LinearLayout body = Ui.column(this);
        Ui.pad(body, 20f, 20f, 20f, 18f);

        TextView title = Ui.text(this, "自定义唤醒词", 17f, Theme.TEXT, Theme.medium());
        title.setGravity(Gravity.CENTER);
        body.addView(title, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView sub = Ui.text(this, "支持 2~10 个汉字，多个用逗号或换行分隔",
                Theme.T_TINY, Theme.TEXT_DIM, Theme.regular());
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(6f);
        slp.bottomMargin = Ui.dp(14f);
        body.addView(sub, slp);

        final EditText et = new EditText(this);
        et.setSingleLine(false);
        et.setMinLines(2);
        et.setMaxLines(4);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        et.setBackground(Ui.roundStroke(Theme.CONTROL_BG, 12f, Theme.STROKE, 0.8f));
        int pad = Ui.dp(12f);
        et.setPadding(pad, pad, pad, pad);
        et.setHint("例如：小爱同学，你好小度");
        List<String> cur = customWords();
        StringBuilder init = new StringBuilder();
        for (String w : cur) {
            if (init.length() > 0) {
                init.append('，');
            }
            init.append(w);
        }
        et.setText(init.toString());
        et.setSelection(et.getText().length());
        body.addView(et, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        card.addView(body, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        View hDiv = new View(this);
        hDiv.setBackgroundColor(Theme.STROKE);
        card.addView(hDiv, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(0.6f))));

        LinearLayout actions = Ui.row(this);
        TextView cancelBtn = Ui.text(this, "取消", Theme.T_BODY, Theme.TEXT_DIM, Theme.regular());
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setMinimumHeight(Ui.dp(46f));
        Ui.clickable(cancelBtn, new Runnable() {
            @Override
            public void run() {
                dlg.dismiss();
            }
        });
        actions.addView(cancelBtn, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        View vDiv = new View(this);
        vDiv.setBackgroundColor(Theme.STROKE);
        actions.addView(vDiv, Ui.llp(Math.max(1, Ui.dp(0.6f)), Ui.dp(46f)));

        TextView saveBtn = Ui.text(this, "保存", Theme.T_BODY, Theme.ACCENT, Theme.medium());
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setMinimumHeight(Ui.dp(46f));
        Ui.clickable(saveBtn, new Runnable() {
            @Override
            public void run() {
                if (saveCustomWords(et.getText() == null ? "" : et.getText().toString())) {
                    dlg.dismiss();
                }
            }
        });
        actions.addView(saveBtn, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(actions, Ui.llp(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        dlg.setContentView(card);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int dialogW = Math.min(dm.widthPixels - Ui.dp(48f), Ui.dp(400f));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dialogW;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.dimAmount = 0.45f;
            w.setAttributes(lp);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dlg.show();
    }

    private boolean saveCustomWords(String raw) {
        java.util.Set<String> tokens = LocalKws.tokens(this);
        String[] parts = raw.split("[,\n，、;；]+");
        List<String> customs = new ArrayList<String>();
        for (String p : parts) {
            String w = p == null ? "" : p.trim();
            if (w.length() == 0) {
                continue;
            }
            if (isBuiltinWord(w)) {
                continue; // 内置词由上方标签管理
            }
            if (w.indexOf(' ') >= 0 || w.indexOf('\t') >= 0) {
                // 高级写法：直接写音素行（t áng b āo @糖包）
                String why = WakeWords.validateLine(w, tokens);
                if (why != null) {
                    Toast2.show(this, "自定义唤醒词「" + w + "」无效：" + why);
                    return false;
                }
            } else if (!WakePinyin.isChineseWord(w) || w.length() > 10) {
                Toast2.show(this, "「" + w + "」请填写 2~10 个汉字，例如：小爱同学");
                return false;
            } else if (WakePinyin.toLine(w) == null) {
                Toast2.show(this, "「" + w + "」里的字暂不支持转成拼音");
                return false;
            }
            if (!customs.contains(w)) {
                customs.add(w);
            }
        }
        JSONArray arr = new JSONArray();
        int builtinCount = 0;
        // 保留当前启用的内置词
        JSONArray cur = Prefs.words(this);
        if (cur != null) {
            for (int i = 0; i < cur.length(); i++) {
                String w = cur.optString(i, "").trim();
                if (isBuiltinWord(w) && !contains(arr, w)) {
                    arr.put(w);
                    builtinCount++;
                }
            }
        }
        for (String w : customs) {
            arr.put(w);
        }
        if (arr.length() == 0) {
            Toast2.show(this, "至少保留一个唤醒词");
            return false;
        }
        try {
            Prefs.patch(this, new JSONObject().put("wake", new JSONObject().put("words", arr)));
        } catch (Throwable t) {
            Toast2.show(this, "保存唤醒词失败");
            return false;
        }
        Toast2.show(this, builtinCount == 0
                ? "已保存（未勾选内置词，内置唤醒词不会生效）"
                : "已保存，正在重载唤醒词");
        rebuildWordGrid();
        refreshKwsRow();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshKwsRow();
            }
        }, 700);
        return true;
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
        LocalKws kws = LocalKws.get();
        if (kws.isLoading()) {
            kwsRow.value("正在更新");
            kwsRow.subtitle("正在应用唤醒词：" + kws.targetWordsLabel() + "…");
            return;
        }
        boolean ready = kws.isReady();
        kwsRow.value(ready ? "已加载" : "未就绪");
        if (ready) {
            String sub = "生效：" + kws.activeWords()
                    + " · 门限 " + Math.round(kws.threshold() * 100f) + "%"
                    + " · 增益 :" + String.format(Locale.US, "%.2f", kws.boost());
            int dropped = kws.droppedFrames();
            if (dropped > 0) {
                sub += " · 丢帧 " + dropped;
            }
            if (kws.loadError().length() > 0) {
                sub += "\n" + kws.loadError();
            } else if (!kws.warnings().isEmpty()) {
                sub += "\n" + kws.warnings().get(0);
            }
            kwsRow.subtitle(sub);
        } else {
            String why = kws.reason();
            kwsRow.subtitle(why.length() == 0 ? "正在加载唤醒引擎…" : why);
        }
    }

    // ---------------------------------------------------------------- 诊断工具（只读自检，默认折叠）

    private SettingsSection buildDiagInfoSection() {
        SettingsSection mic = page.section("采集状态");
        aecRow = mic.row(IconDraw.SPEAKER, "当前采集链路", aecSubtitle(), false);
        return mic;
    }

    /** 诊断工具默认折叠：仅展示只读链路状态与输入电平，不提供任何需要用户手动微调的参数。 */
    private void buildAdvancedSection() {
        final SettingsSection[] hidden = new SettingsSection[2];
        SettingsSection sec = page.section("诊断工具");
        sec.switchRow(IconDraw.INFO, "显示硬件自检",
                "查看麦克风实时输入电平与采集链路状态；日常无需打开",
                false, new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        for (SettingsSection s : hidden) {
                            if (s != null) {
                                s.setVisibility(checked ? View.VISIBLE : View.GONE);
                            }
                        }
                    }
                });
        SettingsSection info = buildDiagInfoSection();
        SettingsSection meter = buildMeterSection();
        info.setVisibility(View.GONE);
        meter.setVisibility(View.GONE);
        hidden[0] = info;
        hidden[1] = meter;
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

    private SettingsSection buildMeterSection() {
        SettingsSection sec = page.section("麦克风自检");
        meter = new LevelBar(this);
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(6));
        box.addView(meter, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(58)));
        sec.addFull(box);
        meterRow = sec.switchRow(IconDraw.WAVE, "实时输入电平",
                "每 0.5 秒刷新；说话时应在 -30 以上，低于 -50 多为静音或权限未给", false,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        setMeter(checked);
                    }
                });
        return sec;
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
}
