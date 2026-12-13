package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.LocalKws;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.service.WakeWords;
import com.xiaozhi.speaker.ui.kit.IOSSlider;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.util.Perms;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 唤醒与语音：唤醒开关、灵敏度、唤醒词录制/删除、麦克风增益、硬件 AEC、实时电平自检。
 *
 * <p>录制时序：UI 发 {@code enroll_start} → Rust 每采到一次发 {@code enroll} 广播
 * （stage=start/sampling/ok/fail）→ 三段采完 UI 发 {@code enroll_stop}；
 * 页面不可见时发 {@code enroll_cancel}，不会留下半截模板。
 */
public class VoiceSettingsActivity extends Activity {

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private LinearLayout wordsBox;
    /** 离线唤醒词（KWS）输入框与状态行。 */
    private EditText kwsInput;
    private com.xiaozhi.speaker.ui.kit.SettingsRow kwsRow;
    private final Handler debounce = new Handler(Looper.getMainLooper());
    private Runnable pendingWords;
    private SettingsRow sensRow;
    private SettingsRow gainRow;
    private final Throttle sensThrottle = new Throttle();
    private final Throttle gainThrottle = new Throttle();

    private Dialog enrollDlg;
    private EditText enrollInput;
    private TextView enrollHint;
    private TextView enrollStep;
    private TextView enrollStartBtn;
    private boolean enrolling;
    private boolean finishing;
    private int samples;

    private LevelBar meter;
    private SettingsRow meterRow;
    private boolean meterOn;

    private BroadcastReceiver evReceiver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.immersive(this);
        page = new SettingsPage(this, "唤醒与语音");
        setContentView(page);

        buildWakeSection();
        buildKwsSection();
        wordsBox = Ui.column(this);
        page.custom(wordsBox);
        renderWords(null, false);
        page.primaryButton("录制唤醒词（备用方案）", new Runnable() {
            @Override
            public void run() {
                showEnrollDialog(defaultWord());
            }
        });
        buildMicSection();
        buildMeterSection();
        page.note("灵敏度越高越容易被叫醒，但嘈杂环境更容易误唤醒；调到刚好能叫醒就行。");
        page.note("唤醒判断全在本机完成，麦克风数据不出设备："
                + "默认走离线唤醒模型（不用录音），录制模板只作老系统/特殊口音的备用。");

        registerEvents();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshKwsRow();
        loadWords();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (enrollDlg != null && enrollDlg.isShowing()) {
            enrollDlg.dismiss();
        }
        setMeter(false);
        IOSSwitch sw = findSwitch(meterRow);
        if (sw != null) {
            sw.setChecked(false, false);
        }
    }

    @Override
    protected void onDestroy() {
        sensThrottle.stop();
        gainThrottle.stop();
        debounce.removeCallbacksAndMessages(null);
        pendingWords = null;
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

        float s = Prefs.getFloat(this, "wake.sensitivity", 0.5f);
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
    }

    /** 灵敏度 → 命中阈值的映射（契约固定：threshold = 0.74 - 0.22 * sensitivity）。 */
    private static float thresholdOf(float s) {
        return 0.74f - 0.22f * Math.max(0f, Math.min(1f, s));
    }

    private String sensitivityLabel(float s) {
        float t = thresholdOf(s);
        return "命中阈值 " + String.format(Locale.US, "%.3f", t)
                + (s >= 0.7f ? " · 容易叫醒" : (s <= 0.3f ? " · 抗误唤醒" : " · 均衡"));
    }

    private void commitSensitivity(float s) {
        String sj = String.format(Locale.US, "%.4f", s);
        String tj = String.format(Locale.US, "%.3f", thresholdOf(s));
        Prefs.patch(this, "{\"wake\":{\"sensitivity\":" + sj + ",\"threshold\":" + tj + "}}");
    }

    private String defaultWord() {
        String[] cur = currentWords();
        if (cur.length > 0 && cur[0] != null && cur[0].length() > 0) {
            return cur[0];
        }
        return "小智小智";
    }

    private String[] currentWords() {
        JSONArray a = Prefs.words(this);
        String[] out = new String[a.length()];
        for (int i = 0; i < a.length(); i++) {
            out[i] = a.optString(i, "");
        }
        return out;
    }

    // ---------------------------------------------------------------- 离线唤醒词（KWS）

    /** 免录制的唤醒词：填词 → 引擎直接把拼音音素喂给 KWS 模型。 */
    private void buildKwsSection() {
        SettingsSection sec = page.section("离线唤醒词（不用录音）");
        kwsRow = sec.row(IconDraw.MIC, "唤醒引擎", "", false);
        refreshKwsRow();

        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(12));
        col.addView(Ui.text(this, "唤醒词（逗号分隔）", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular()));

        kwsInput = new EditText(this);
        kwsInput.setSingleLine(true);
        kwsInput.setText(joinWords(Prefs.words(this)));
        kwsInput.setHint("小智小智,你好小智");
        kwsInput.setTextColor(Theme.TEXT);
        kwsInput.setHintTextColor(Theme.TEXT_FAINT);
        kwsInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        kwsInput.setBackground(Ui.round(0x1FFFFFFF, 12));
        kwsInput.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = Ui.dp(6);
        col.addView(kwsInput, ilp);

        TextView hint = Ui.text(this,
                "内置：小智小智 / 你好小智 / 小智同学 / 你好小咩 / 嗨小智。"
                        + "自定义按拼音写音素，如 x iǎo zh ì @小智（@ 后面是显示名）。",
                Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        hint.setLineSpacing(Ui.dp(2), 1f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(6);
        col.addView(hint, hlp);
        sec.addFull(col);

        kwsInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(android.text.Editable e) {
                scheduleWords(e == null ? "" : e.toString());
            }
        });
    }

    private void refreshKwsRow() {
        if (kwsRow == null) {
            return;
        }
        boolean ready = LocalKws.get().isReady();
        kwsRow.value(ready ? "已加载" : "未就绪");
        if (ready) {
            kwsRow.subtitle("生效：" + LocalKws.get().activeWords()
                    + " · 门限 " + Math.round(LocalKws.get().threshold() * 100f) + "%");
        } else {
            String why = LocalKws.get().reason();
            kwsRow.subtitle(why.length() == 0 ? "正在加载唤醒引擎…" : why);
        }
    }

    private void scheduleWords(final String raw) {
        if (pendingWords != null) {
            debounce.removeCallbacks(pendingWords);
        }
        pendingWords = new Runnable() {
            @Override
            public void run() {
                pendingWords = null;
                commitWords(raw);
            }
        };
        debounce.postDelayed(pendingWords, 400);
    }

    private void commitWords(String raw) {
        JSONArray arr = new JSONArray();
        String[] parts = raw == null ? new String[0] : raw.split("[,\n，;；]");
        for (String p : parts) {
            String t = p == null ? "" : p.trim();
            if (t.length() > 0) {
                arr.put(t);
            }
        }
        if (arr.length() == 0) {
            arr.put("小智小智");
        }
        try {
            JSONObject patch = new JSONObject();
            patch.put("wake", new JSONObject().put("words", arr));
            Prefs.patch(this, patch);
        } catch (Throwable t) {
            Toast2.show(this, "保存唤醒词失败");
            return;
        }
        // 配置变化会通知常驻服务重载 KWS；这里稍等再刷新状态
        debounce.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshKwsRow();
            }
        }, 600);
    }

    private static String joinWords(JSONArray a) {
        StringBuilder sb = new StringBuilder();
        int n = a == null ? 0 : a.length();
        for (int i = 0; i < n; i++) {
            String w = a.optString(i, "").trim();
            if (w.length() == 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(w);
        }
        return sb.length() == 0 ? WakeWords.DEFAULT_WAKE_WORDS : sb.toString();
    }

    // ---------------------------------------------------------------- 唤醒词列表

    private void loadWords() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final String raw = CoreBridge.request("{\"cmd\":\"templates\"}");
                String[] names = new String[0];
                boolean ready = false;
                try {
                    JSONObject o = new JSONObject(raw);
                    JSONArray a = o.optJSONArray("words");
                    if (a != null) {
                        names = new String[a.length()];
                        for (int i = 0; i < a.length(); i++) {
                            names[i] = a.optString(i, "");
                        }
                    }
                    ready = o.optBoolean("ready", false);
                } catch (Exception ignored) {
                }
                final String[] fn = names;
                final boolean fr = ready;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        renderWords(fn, fr);
                    }
                });
            }
        });
    }

    private void renderWords(final String[] names, final boolean ready) {
        if (wordsBox == null) {
            return;
        }
        wordsBox.removeAllViews();
        SettingsSection sec = new SettingsSection(this);
        if (names == null) {
            sec.row(IconDraw.INFO, "正在读取唤醒词…", null, false);
        } else if (names.length == 0) {
            sec.row(IconDraw.INFO, "还没有录制模板", "上面填唤醒词就能用，这栏只是老系统/特殊口音的备用方案", false);
        } else {
            for (final String n : names) {
                SettingsRow r = sec.row(IconDraw.SPEAKER, n,
                        ready ? "已就绪，可以直接叫它" : "未录制完成，建议重新录一次", false);
                TextView del = Ui.text(this, "删除", Theme.T_SUB, Theme.RED, Theme.regular());
                del.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(4), Ui.dp(10));
                Ui.clickable(del, new Runnable() {
                    @Override
                    public void run() {
                        deleteWord(n);
                    }
                });
                r.right(del);
                Ui.clickable(r, new Runnable() {
                    @Override
                    public void run() {
                        showEnrollDialog(n);
                    }
                });
            }
        }
        wordsBox.addView(sec, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void deleteWord(final String name) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.request("{\"cmd\":\"delete_template\",\"name\":" + JSONObject.quote(name) + "}");
                loadWords();
            }
        });
        Toast2.show(this, "已删除「" + name + "」");
    }

    // ---------------------------------------------------------------- 录制对话框

    private void showEnrollDialog(String preset) {
        if (enrollDlg != null && enrollDlg.isShowing()) {
            return;
        }
        enrollDlg = new Dialog(this);
        enrollDlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_SHEET).fill(Theme.CARD_HI);
        LinearLayout col = Ui.column(this);

        TextView title = Ui.text(this, "录制唤醒词", Theme.T_HEAD, Theme.TEXT, Theme.medium());
        col.addView(title);

        TextView tip = Ui.text(this, "对着音箱，用平时叫它的语气说 3 次。", Theme.T_SUB,
                Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams tp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tp.topMargin = Ui.dp(6);
        col.addView(tip, tp);

        enrollInput = new EditText(this);
        enrollInput.setSingleLine(true);
        enrollInput.setText(preset);
        enrollInput.setHint("例如：小智小智");
        enrollInput.setTextColor(Theme.TEXT);
        enrollInput.setHintTextColor(Theme.TEXT_FAINT);
        enrollInput.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        enrollInput.setBackground(Ui.round(0x1FFFFFFF, 12));
        enrollInput.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        LinearLayout.LayoutParams ip = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ip.topMargin = Ui.dp(14);
        col.addView(enrollInput, ip);

        enrollStep = Ui.text(this, "第 0/3 次", Theme.T_SUB, Theme.ACCENT, Theme.medium());
        LinearLayout.LayoutParams sp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = Ui.dp(14);
        col.addView(enrollStep, sp);

        enrollHint = Ui.text(this, "点「开始录制」，然后跟着提示说 3 次。", Theme.T_SUB,
                Theme.TEXT_DIM, Theme.regular());
        enrollHint.setLineSpacing(Ui.dp(2), 1f);
        LinearLayout.LayoutParams hp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.topMargin = Ui.dp(4);
        col.addView(enrollHint, hp);

        LinearLayout btns = Ui.row(this);
        LinearLayout.LayoutParams bp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bp.topMargin = Ui.dp(18);
        col.addView(btns, bp);

        TextView cancel = pill("取消", 0x1FFFFFFF, Theme.TEXT);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        clp.rightMargin = Ui.dp(8);
        btns.addView(cancel, clp);
        Ui.clickable(cancel, new Runnable() {
            @Override
            public void run() {
                if (enrollDlg != null) {
                    enrollDlg.dismiss();
                }
            }
        });

        enrollStartBtn = pill("开始录制", Theme.ACCENT, 0xFFFFFFFF);
        btns.addView(enrollStartBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f));
        Ui.clickable(enrollStartBtn, new Runnable() {
            @Override
            public void run() {
                if (enrolling) {
                    if (enrollDlg != null) {
                        enrollDlg.dismiss();
                    }
                } else {
                    startEnroll();
                }
            }
        });

        card.addView(col, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        enrollDlg.setContentView(card);
        enrollDlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (enrolling) {
                    cancelEnroll();
                }
                enrolling = false;
                finishing = false;
                enrollDlg = null;
                enrollInput = null;
            }
        });

        Window w = enrollDlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0xB3000000));
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        enrollDlg.show();
        w = enrollDlg.getWindow();
        if (w != null) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int width = Math.min((int) (dm.widthPixels * 0.88f), Ui.dp(460));
            w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private TextView pill(String text, int bg, int fg) {
        TextView t = Ui.text(this, text, Theme.T_BODY, fg, Theme.medium());
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Ui.dp(13), 0, Ui.dp(13));
        t.setBackground(Ui.round(bg, 14));
        return t;
    }

    private void startEnroll() {
        if (!Perms.hasMic(this)) {
            Perms.ensure(this, 102, "mic");
            Toast2.show(this, "需要录音权限才能录制唤醒词");
            return;
        }
        String name = enrollInput == null ? "" : enrollInput.getText().toString().trim();
        if (name.length() == 0) {
            name = "小智小智";
        }
        final String word = name;
        hideKeyboard();
        samples = 0;
        finishing = false;
        enrollStartBtn.setEnabled(false);
        enrollStartBtn.setText("录制中…");
        enrollStep.setText("第 1/3 次");
        enrollHint.setText("保持安静，马上开始听「" + word + "」");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final String raw = CoreBridge.request(
                        "{\"cmd\":\"enroll_start\",\"name\":" + JSONObject.quote(word) + "}");
                boolean ok = true;
                String msg = "";
                try {
                    JSONObject o = new JSONObject(raw);
                    ok = o.optBoolean("ok", true);
                    msg = o.optString("msg", "");
                } catch (Exception ignored) {
                }
                final boolean fok = ok;
                final String fmsg = msg;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (enrollDlg == null) {
                            // 对话框已经被关掉：把刚启动的录制撤掉，别让核心停在录制态
                            cancelEnroll();
                            return;
                        }
                        if (!fok) {
                            enrolling = false;
                            if (enrollStartBtn != null) {
                                enrollStartBtn.setEnabled(true);
                                enrollStartBtn.setText("重试");
                            }
                            if (enrollHint != null) {
                                enrollHint.setText("没能开始录制："
                                        + (fmsg.length() > 0 ? fmsg : "核心未就绪"));
                            }
                            return;
                        }
                        enrolling = true;
                        if (enrollStartBtn != null) {
                            enrollStartBtn.setText("取消录制");
                        }
                    }
                });
            }
        });
    }

    /** 收到 {@code enroll} 广播：start → sampling（每次提示一次）→ ok / fail。 */
    private void onEnrollEvent(JSONObject o) {
        if (enrollDlg == null) {
            return;
        }
        String stage = o.optString("stage", "");
        String msg = o.optString("msg", "");
        if ("start".equals(stage)) {
            enrollStep.setText("第 1/3 次");
            enrollHint.setText(msg.length() > 0 ? msg : "准备中，请靠近音箱");
        } else if ("sampling".equals(stage)) {
            samples = Math.min(3, samples + 1);
            enrollStep.setText("第 " + Math.max(1, samples) + "/3 次");
            enrollHint.setText(msg.length() > 0 ? msg : "请再说一次");
        } else if ("ok".equals(stage)) {
            samples = 3;
            enrollStep.setText("第 3/3 次 · 完成");
            enrollHint.setText(msg.length() > 0 ? msg : "已经记住这个声音了");
            finishEnroll();
        } else if ("fail".equals(stage)) {
            enrolling = false;
            enrollHint.setText(msg.length() > 0 ? msg : "这次没听清，点「重试」再来一次");
            if (enrollStartBtn != null) {
                enrollStartBtn.setEnabled(true);
                enrollStartBtn.setText("重试");
            }
        }
    }

    private void finishEnroll() {
        if (finishing) {
            return;
        }
        finishing = true;
        enrolling = false;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.request("{\"cmd\":\"enroll_stop\"}");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!Prefs.getBool(VoiceSettingsActivity.this, "wake.enabled", true)) {
                            Prefs.setBool(VoiceSettingsActivity.this, "wake.enabled", true);
                        }
                        Toast2.show(VoiceSettingsActivity.this, "已保存，试着说一声");
                        loadWords();
                        if (enrollDlg != null) {
                            enrollDlg.dismiss();
                        }
                    }
                });
            }
        });
    }

    private void cancelEnroll() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.request("{\"cmd\":\"enroll_cancel\"}");
            }
        });
    }

    private void hideKeyboard() {
        try {
            InputMethodManager im = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (im != null && enrollInput != null) {
                im.hideSoftInputFromWindow(enrollInput.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 麦克风

    private void buildMicSection() {
        SettingsSection mic = page.section("麦克风");

        float gain = Prefs.getFloat(this, "audio.inputGain", 1f);
        gain = Math.max(0.5f, Math.min(2f, gain));
        gainRow = mic.sliderRow(IconDraw.VOLUME, "输入增益", (gain - 0.5f) / 1.5f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(float value, boolean fromUser) {
                        final float g = Math.round((0.5f + 1.5f * value) * 100f) / 100f;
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

        boolean aecOk;
        try {
            aecOk = AcousticEchoCanceler.isAvailable();
        } catch (Throwable t) {
            aecOk = false;
        }
        mic.switchRow(IconDraw.SPEAKER, "硬件回声消除",
                aecOk ? "本机支持 AcousticEchoCanceler，建议保持开启" : "本机不支持硬件 AEC，改用软件回声门",
                Prefs.getBool(this, "audio.aec", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(VoiceSettingsActivity.this, "audio.aec", checked);
                    }
                });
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

    /** 在行里找到右侧开关（SettingsSection 的查找方法是私有的，这里自己找一遍）。 */
    private IOSSwitch findSwitch(View row) {
        if (!(row instanceof android.view.ViewGroup)) {
            return null;
        }
        android.view.ViewGroup g = (android.view.ViewGroup) row;
        for (int i = 0; i < g.getChildCount(); i++) {
            View ch = g.getChildAt(i);
            if (ch instanceof android.view.ViewGroup) {
                android.view.ViewGroup grp = (android.view.ViewGroup) ch;
                for (int j = 0; j < grp.getChildCount(); j++) {
                    if (grp.getChildAt(j) instanceof IOSSwitch) {
                        return (IOSSwitch) grp.getChildAt(j);
                    }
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

    /** 自绘电平条 -60..0 dBFS。 */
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
            p.setColor(0x24FFFFFF);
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
                if (!"enroll".equals(i.getStringExtra("type"))) {
                    return;
                }
                try {
                    final JSONObject o = new JSONObject(i.getStringExtra("json"));
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            onEnrollEvent(o);
                        }
                    });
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
        if (code == 102 && !Perms.hasMic(this)) {
            Toast2.show(this, "没有录音权限，无法录制唤醒词");
        }
    }

    /** 滑块节流：~60ms 一次，松手后补最后一次，避免每帧都落盘。 */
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
