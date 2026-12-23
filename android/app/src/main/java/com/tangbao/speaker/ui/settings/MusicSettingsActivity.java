package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.MusicPlayer;
import com.tangbao.speaker.service.SpeakerService;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SegmentedControl;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.SoftCard;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 极简洛雪音乐源设置页：无需安装洛雪音乐 App，导入音源 JSON 文件即可语音点歌与试播。
 */
public class MusicSettingsActivity extends Activity {

    private static final int REQ_IMPORT_JSON = 1501;
    private static final int MAX_IMPORT_BYTES = 2 * 1024 * 1024;
    private static final String[] MODES = {"lx_api", "lx_source", "direct"};
    private static final String[] SOURCES = {"all", "kw", "wy", "tx", "kg", "mg"};
    private static final String[] QUALITIES = {"128k", "320k", "flac"};
    private static final String[] PLAY_MODES = {
            MusicPlayer.MODE_ORDER, MusicPlayer.MODE_SINGLE, MusicPlayer.MODE_SHUFFLE
    };

    private static final String SAMPLE_JSON = "{\n"
            + "  \"name\": \"洛雪自定义音源\",\n"
            + "  \"apiUrl\": \"https://your-music-source.example.com\",\n"
            + "  \"apiKey\": \"可选密钥（没有留空）\",\n"
            + "  \"source\": \"kw\",\n"
            + "  \"quality\": \"320k\"\n"
            + "}";

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private String curMode = "lx_source";
    private String manualMode = "lx_api";
    private String curSource = "all";
    private String curQuality = "320k";

    private SettingsRow sourceStatusRow;
    private IOSSwitch bookSwitch;
    private SegmentedControl modeSeg;
    private SegmentedControl sourceSeg;
    private SegmentedControl qualitySeg;
    private SegmentedControl playModeSeg;

    private EditText baseInput;
    private EditText apiKeyInput;
    private EditText searchInput;
    private EditText urlInput;
    private EditText directInput;
    private EditText timeoutInput;
    private EditText keywordInput;
    private EditText playlistKeywordInput;
    private EditText bookBaseInput;
    private EditText bookTokenInput;
    private EditText bookKeywordInput;

    private TextView statusText;
    private TextView playlistStatusText;
    private TextView bookStatusText;
    private SoftCard resultsCard;
    private LinearLayout resultsBox;
    private SoftCard playlistResultsCard;
    private LinearLayout playlistResultsBox;
    private LinearLayout sourcesBox;
    private LinearLayout advContainer;
    private SettingsRow advToggleRow;
    private boolean advOpen;

    private BroadcastReceiver evReceiver;
    private int searchGen;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "音乐与技能");
        setContentView(page);

        buildBookSection();
        buildImportCard();
        buildSourcesSection();
        buildPreferenceSection();
        buildSearchCard();
        buildSkillsSection();
        buildAdvancedSection();

        registerEvents();
        refreshSummary();
        renderSources();
        updatePlayerStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncInputsFromPrefs();
        refreshSummary();
        renderSources();
        updateBookSummary();
        updatePlayerStatus();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        unregisterEvents();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 家庭绘本馆（ListenBook）

    private void buildBookSection() {
        SettingsSection sec = page.section("家庭绘本馆（ListenBook 直连）");
        boolean enabled = Prefs.getBool(this, "book.enabled", false);
        SettingsRow bRow = sec.switchRow(IconDraw.MUSIC, "启用绘本直连点播",
                "对糖包音箱说「播放小猪佩奇绘本」或「随便放一本绘本」直接播 MP3",
                enabled,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        saveBookConfig(checked, false);
                    }
                });
        bookSwitch = findSwitch(bRow);

        bookBaseInput = input("http://192.168.1.21:3002 或 https://...",
                Prefs.getString(this, "book.baseUrl", ""));
        bookTokenInput = input("访问 Token（服务端未启用可留空）",
                Prefs.getString(this, "book.token", ""));
        sec.addFull(field("绘本服务地址（book.baseUrl）", bookBaseInput));
        sec.addFull(field("访问 Token（可选）", bookTokenInput));

        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(16), Ui.dp(6), Ui.dp(16), Ui.dp(14));

        bookStatusText = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        bookStatusText.setLineSpacing(Ui.dp(3), 1f);
        box.addView(bookStatusText, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        updateBookSummary();

        LinearLayout btnRow = Ui.row(this);
        LinearLayout.LayoutParams brp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        brp.topMargin = Ui.dp(10);

        TextView testBtn = Ui.text(this, "保存并测试连接", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
        testBtn.setGravity(Gravity.CENTER);
        testBtn.setPadding(Ui.dp(10), Ui.dp(11), Ui.dp(10), Ui.dp(11));
        testBtn.setMinHeight(Ui.dp(42));
        Ui.pressable(testBtn, 12, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.16f));
        Ui.clickable(testBtn, new Runnable() {
            @Override
            public void run() {
                saveBookConfig(Prefs.getBool(MusicSettingsActivity.this, "book.enabled", false), true);
            }
        });
        LinearLayout.LayoutParams b1p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        b1p.rightMargin = Ui.dp(10);
        btnRow.addView(testBtn, b1p);

        TextView saveBtn = smallSecondaryBtn("仅保存配置");
        Ui.clickable(saveBtn, new Runnable() {
            @Override
            public void run() {
                saveBookConfig(Prefs.getBool(MusicSettingsActivity.this, "book.enabled", false), false);
            }
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(btnRow, brp);

        bookKeywordInput = input("输入绘本名试播，如：小猪佩奇", "");
        LinearLayout.LayoutParams bkp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bkp.topMargin = Ui.dp(10);
        box.addView(bookKeywordInput, bkp);

        LinearLayout playRow = Ui.row(this);
        LinearLayout.LayoutParams prp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        prp.topMargin = Ui.dp(10);

        TextView playKwBtn = smallSecondaryBtn("搜索试播绘本");
        Ui.clickable(playKwBtn, new Runnable() {
            @Override
            public void run() {
                String kw = text(bookKeywordInput);
                triggerBookPlay(kw, kw.length() == 0);
            }
        });
        LinearLayout.LayoutParams pk1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        pk1.rightMargin = Ui.dp(10);
        playRow.addView(playKwBtn, pk1);

        TextView randBtn = smallSecondaryBtn("随便放一本");
        Ui.clickable(randBtn, new Runnable() {
            @Override
            public void run() {
                triggerBookPlay("", true);
            }
        });
        playRow.addView(randBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(playRow, prp);

        sec.addFull(box);
    }

    private void saveBookConfig(boolean enabled, boolean runTest) {
        final String base = text(bookBaseInput).replaceAll("/+$", "");
        final String tok = text(bookTokenInput);
        if ((enabled || runTest) && !Prefs.isValidHttpUrl(base)) {
            if (bookSwitch != null) {
                bookSwitch.setChecked(false, false);
            }
            Toast2.show(this, "请填写完整的 http:// 或 https:// 绘本服务地址");
            return;
        }
        try {
            JSONObject b = new JSONObject()
                    .put("enabled", enabled)
                    .put("baseUrl", base)
                    .put("token", tok);
            Prefs.patch(this, new JSONObject().put("book", b));
            updateBookSummary();
            if (!runTest) {
                Toast2.show(this, "已保存绘本服务配置");
                return;
            }
            bookStatusText.setTextColor(Theme.TEXT_DIM);
            bookStatusText.setText("正在连接绘本服务测试…");
            JSONObject cmd = new JSONObject()
                    .put("cmd", "book_test")
                    .put("baseUrl", base)
                    .put("token", tok);
            SpeakerService.command(this, cmd.toString());
        } catch (Throwable t) {
            Toast2.show(this, "保存绘本配置失败");
        }
    }

    private void triggerBookPlay(String query, boolean random) {
        String base = text(bookBaseInput).replaceAll("/+$", "");
        if (!Prefs.isValidHttpUrl(base)) {
            Toast2.show(this, "请先填写并保存有效的绘本服务地址");
            return;
        }
        if (bookSwitch != null) {
            bookSwitch.setChecked(true, false);
        }
        saveBookConfig(true, false);
        try {
            JSONObject cmd = new JSONObject()
                    .put("cmd", "book_play")
                    .put("query", query == null ? "" : query)
                    .put("random", random || query == null || query.trim().length() == 0);
            bookStatusText.setTextColor(Theme.TEXT_DIM);
            bookStatusText.setText(random ? "正在随机选取绘本…" : "正在查找「" + query + "」…");
            SpeakerService.command(this, cmd.toString());
        } catch (Throwable t) {
            Toast2.show(this, "发送绘本播放请求失败");
        }
    }

    private void updateBookSummary() {
        if (bookStatusText == null) {
            return;
        }
        boolean en = Prefs.getBool(this, "book.enabled", false);
        String base = Prefs.getString(this, "book.baseUrl", "");
        if (en && Prefs.isValidHttpUrl(base)) {
            bookStatusText.setTextColor(Theme.GREEN);
            bookStatusText.setText("已就绪 · " + base + "（支持语音点播与自动连播）");
        } else if (Prefs.isValidHttpUrl(base)) {
            bookStatusText.setTextColor(Theme.ORANGE);
            bookStatusText.setText("已填地址但未启用开关 · 可先点「保存并测试连接」");
        } else {
            bookStatusText.setTextColor(Theme.TEXT_FAINT);
            bookStatusText.setText("填好 ListenBook 地址后，即可让糖包音箱直接播放家庭绘本 MP3");
        }
    }

    // ---------------------------------------------------------------- 一键导入 .js / JSON

    private void buildImportCard() {
        SettingsSection sec = page.section("洛雪音乐源（支持多源 · 自动故障切换）");

        sourceStatusRow = sec.row(IconDraw.MUSIC, "当前首选音源", "支持导入多个 .js / .json 音源并自动切换", false);

        LinearLayout actBox = Ui.column(this);
        actBox.setPadding(Ui.dp(16), Ui.dp(6), Ui.dp(16), Ui.dp(14));

        TextView importBtn = Ui.text(this, "导入洛雪源文件（.js / .json）", Theme.T_BODY, 0xFFFFFFFF, Theme.medium());
        importBtn.setGravity(Gravity.CENTER);
        importBtn.setPadding(Ui.dp(14), Ui.dp(13), Ui.dp(14), Ui.dp(13));
        importBtn.setMinHeight(Ui.dp(44));
        Ui.pressable(importBtn, 12, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.16f));
        Ui.clickable(importBtn, new Runnable() {
            @Override
            public void run() {
                pickJsonFile();
            }
        });
        actBox.addView(importBtn, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout subBtns = Ui.row(this);
        LinearLayout.LayoutParams srp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        srp.topMargin = Ui.dp(10);

        TextView pasteBtn = smallSecondaryBtn("粘贴 .js / JSON");
        Ui.clickable(pasteBtn, new Runnable() {
            @Override
            public void run() {
                showPasteDialog();
            }
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        plp.rightMargin = Ui.dp(10);
        subBtns.addView(pasteBtn, plp);

        TextView guideBtn = smallSecondaryBtn("格式说明");
        Ui.clickable(guideBtn, new Runnable() {
            @Override
            public void run() {
                showGuideDialog();
            }
        });
        subBtns.addView(guideBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        actBox.addView(subBtns, srp);
        sec.addFull(actBox);
    }

    private TextView smallSecondaryBtn(String label) {
        TextView b = Ui.text(this, label, Theme.T_SUB, Theme.TEXT, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(10), Ui.dp(11), Ui.dp(10), Ui.dp(11));
        b.setMinHeight(Ui.dp(42));
        Ui.pressable(b, 12, Theme.CONTROL_BG, Theme.CARD_PRESS);
        return b;
    }

    private void pickJsonFile() {
        Intent doc = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        doc.addCategory(Intent.CATEGORY_OPENABLE);
        doc.setType("*/*");
        doc.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/json", "text/plain", "application/javascript", "text/*"
        });
        try {
            startActivityForResult(doc, REQ_IMPORT_JSON);
            return;
        } catch (Throwable ignored) {
        }
        Intent get = new Intent(Intent.ACTION_GET_CONTENT);
        get.addCategory(Intent.CATEGORY_OPENABLE);
        get.setType("*/*");
        try {
            startActivityForResult(Intent.createChooser(get, "选择洛雪音源 JSON 文件"), REQ_IMPORT_JSON);
        } catch (Throwable t) {
            Toast2.show(this, "当前系统没有文件选择器，请改用「粘贴 JSON 内容」");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_IMPORT_JSON || resultCode != RESULT_OK || data == null) {
            return;
        }
        final Uri uri = data.getData();
        if (uri == null) {
            return;
        }
        Toast2.show(this, "正在解析音源配置…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final String raw = readUriUtf8(uri);
                if (raw == null) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast2.show(MusicSettingsActivity.this, "读取文件失败或文件过大");
                        }
                    });
                    return;
                }
                importContentOnBg(raw);
            }
        });
    }

    private String readUriUtf8(Uri uri) {
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in == null) {
                return null;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_IMPORT_BYTES) {
                    return null;
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void buildSourcesSection() {
        SettingsSection sec = page.section("已保存音源列表（失效自动顺延切换）");
        sourcesBox = Ui.column(this);
        sourcesBox.setPadding(Ui.dp(14), Ui.dp(8), Ui.dp(14), Ui.dp(12));
        sec.addFull(sourcesBox);
    }

    private void renderSources() {
        if (sourcesBox == null) {
            return;
        }
        sourcesBox.removeAllViews();
        JSONObject music = Prefs.config(this).optJSONObject("music");
        JSONArray list = music == null ? null : music.optJSONArray("sources");
        String activeId = music == null ? "" : music.optString("activeSourceId", "");
        if (list == null || list.length() == 0) {
            TextView empty = Ui.text(this,
                    "暂无已保存音源。可在上方导入明文 .js / JSON，或在下方「手动接口参数」添加。",
                    Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
            empty.setLineSpacing(Ui.dp(3), 1f);
            sourcesBox.addView(empty, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            return;
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) {
                continue;
            }
            final String id = s.optString("id", "");
            final String name = s.optString("name", "");
            final String mode = s.optString("mode", "lx_source");
            final String base = s.optString("base", "");
            final String direct = s.optString("directUrl", "");
            final String scriptFile = s.optString("scriptFile", "");
            final JSONArray platArr = s.optJSONArray("platforms");
            final boolean enabled = s.optBoolean("enabled", true);
            final boolean isActive = id.equals(activeId);
            final boolean isJsScript = "lx_script".equals(mode);
            String urlShow;
            if (isJsScript) {
                StringBuilder plats = new StringBuilder();
                if (platArr != null) {
                    for (int pi = 0; pi < platArr.length(); pi++) {
                        String pt = platArr.optString(pi, "").trim();
                        if (!pt.isEmpty()) {
                            if (plats.length() > 0) {
                                plats.append('/');
                            }
                            plats.append(pt);
                        }
                    }
                }
                urlShow = scriptFile.length() > 0
                        ? ("内置 JS 沙箱 · " + scriptFile + (plats.length() > 0 ? "（平台：" + plats + "）" : ""))
                        : "(脚本缺失)";
            } else {
                urlShow = "direct".equals(mode) ? direct : (base.length() > 0 ? base : direct);
                if (!Prefs.isValidHttpUrl(urlShow)) {
                    urlShow = urlShow.length() == 0 ? "(未填写网址)" : urlShow + " (地址无效)";
                }
            }
            String modeTag = isJsScript ? "洛雪 JS 脚本"
                    : ("direct".equals(mode) ? "直链" : ("lx_api".equals(mode) ? "聚合 API" : "自定义源 (HTTP)"));
            final String displayName = name.length() > 0 ? name : urlShow;

            LinearLayout card = Ui.column(this);
            card.setBackground(Ui.round(Theme.CONTROL_BG, 12));
            card.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
            LinearLayout.LayoutParams clp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                clp.topMargin = Ui.dp(10);
            }

            String badge = !enabled ? "[已停用] " : (isActive ? "[首选] " : "[备用] ");
            TextView title = Ui.text(this, badge + displayName + " · " + modeTag,
                    Theme.T_BODY, !enabled ? Theme.TEXT_FAINT : (isActive ? Theme.GREEN : Theme.TEXT), Theme.medium());
            card.addView(title);

            TextView urlTv = Ui.text(this, (isJsScript ? "运行方式：" : "地址：") + urlShow,
                    Theme.T_TINY, Theme.TEXT_DIM, Theme.regular());
            urlTv.setLineSpacing(Ui.dp(2), 1f);
            LinearLayout.LayoutParams ulp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            ulp.topMargin = Ui.dp(3);
            card.addView(urlTv, ulp);

            LinearLayout ops = Ui.row(this);
            LinearLayout.LayoutParams olp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            olp.topMargin = Ui.dp(8);

            if (!isActive) {
                ops.addView(chipBtn("设首选", Theme.ACCENT, 0xFFFFFFFF, new Runnable() {
                    @Override
                    public void run() {
                        musicSourceOpOnBg("music_source_select", id, null);
                    }
                }));
            }
            ops.addView(chipBtn("测速", Theme.CARD, Theme.TEXT, new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast2.show(MusicSettingsActivity.this, "正在测试「" + displayName + "」…");
                        SpeakerService.command(MusicSettingsActivity.this,
                                new JSONObject().put("cmd", "music_source_test").put("id", id).toString());
                    } catch (Throwable ignored) {
                    }
                }
            }));
            ops.addView(chipBtn(enabled ? "停用" : "启用", Theme.CARD,
                    enabled ? Theme.ORANGE : Theme.GREEN, new Runnable() {
                        @Override
                        public void run() {
                            musicSourceOpOnBg("music_source_toggle", id, !enabled);
                        }
                    }));
            ops.addView(chipBtn("删除", Theme.CARD, Theme.RED, new Runnable() {
                @Override
                public void run() {
                    new AlertDialog.Builder(MusicSettingsActivity.this)
                            .setTitle("删除音源")
                            .setMessage("确定删除「" + displayName + "」？")
                            .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    musicSourceOpOnBg("music_source_delete", id, null);
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                }
            }));

            card.addView(ops, olp);
            sourcesBox.addView(card, clp);
        }
    }

    private TextView chipBtn(String label, int bgColor, int textColor, Runnable onClick) {
        TextView b = Ui.text(this, label, Theme.T_TINY, textColor, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(10), Ui.dp(6), Ui.dp(10), Ui.dp(6));
        b.setMinHeight(Ui.dp(30));
        Ui.pressable(b, 8, bgColor, Theme.CARD_PRESS);
        Ui.clickable(b, onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private void musicSourceOpOnBg(final String cmdName, final String id, final Boolean enabledVal) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject cmd = new JSONObject().put("cmd", cmdName).put("id", id);
                    if (enabledVal != null) {
                        cmd.put("enabled", enabledVal.booleanValue());
                    }
                    CoreBridge.get().ensureInit(MusicSettingsActivity.this);
                    String res = CoreBridge.request(cmd.toString());
                    final JSONObject o = new JSONObject(res);
                    if (!o.optBoolean("ok", false)) {
                        final String msg = o.optString("msg", "操作失败");
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                Toast2.show(MusicSettingsActivity.this, msg);
                            }
                        });
                        return;
                    }
                    final JSONObject music = o.optJSONObject("music");
                    if (music != null) {
                        Prefs.patch(MusicSettingsActivity.this, new JSONObject().put("music", music));
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            syncInputsFromPrefs();
                            refreshSummary();
                            renderSources();
                            Toast2.show(MusicSettingsActivity.this, "已更新音源列表");
                        }
                    });
                } catch (Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast2.show(MusicSettingsActivity.this, "操作音源失败");
                        }
                    });
                }
            }
        });
    }

    private void showPasteDialog() {
        final EditText et = new EditText(this);
        et.setHint("粘贴洛雪 .js 脚本文本或 JSON 配置（支持多条 JSON 数组）");
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_SUB));
        et.setBackground(Ui.round(Theme.CONTROL_BG, 12));
        et.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        et.setMinLines(5);
        et.setMaxLines(10);
        et.setGravity(Gravity.TOP | Gravity.START);
        new AlertDialog.Builder(this)
                .setTitle("粘贴 .js / JSON 音源")
                .setView(et)
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        final String content = et.getText() == null ? "" : et.getText().toString().trim();
                        if (content.length() == 0) {
                            Toast2.show(MusicSettingsActivity.this, "请先粘贴音源内容");
                            return;
                        }
                        bg.execute(new Runnable() {
                            @Override
                            public void run() {
                                importContentOnBg(content);
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showGuideDialog() {
        new AlertDialog.Builder(this)
                .setTitle("如何使用洛雪音源（支持完整 JS 脚本 & 多源切换）")
                .setMessage("不需要在设备上安装洛雪音乐 App！\n\n"
                        + "1. 直接导入洛雪 .js 自定义源脚本（含多子源聚合/动态签名脚本）或 JSON 配置文件，支持一键启用。\n"
                        + "2. 当前首选源失效时，会自动切换到列表中下一个已启用的备用音源，并在脚本内多平台兜底。\n"
                        + "3. 也可以在底部手动添加聚合 API 或直链测试。\n\n"
                        + "JSON 示例：\n" + SAMPLE_JSON)
                .setPositiveButton("复制示例 JSON", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        try {
                            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newPlainText("music-source.json", SAMPLE_JSON));
                                Toast2.show(MusicSettingsActivity.this, "已复制示例 JSON");
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                })
                .setNegativeButton("知道了", null)
                .show();
    }

    private void importContentOnBg(String raw) {
        try {
            JSONObject cmd = new JSONObject()
                    .put("cmd", "music_import")
                    .put("content", raw);
            CoreBridge.get().ensureInit(MusicSettingsActivity.this);
            String res = CoreBridge.request(cmd.toString());
            final JSONObject o = new JSONObject(res);
            if (!o.optBoolean("ok", false)) {
                final String msg = o.optString("msg", "无法识别音源格式");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        Toast2.show(MusicSettingsActivity.this, msg);
                    }
                });
                return;
            }
            final JSONObject music = o.optJSONObject("music");
            final int count = o.optInt("count", 1);
            if (music != null) {
                Prefs.patch(MusicSettingsActivity.this, new JSONObject().put("music", music));
            }
            ui.post(new Runnable() {
                @Override
                public void run() {
                    syncInputsFromPrefs();
                    refreshSummary();
                    renderSources();
                    String title = music == null ? "" : music.optString("sourceName", "");
                    Toast2.show(MusicSettingsActivity.this,
                            count > 1 ? "已导入 " + count + " 个音源，已设为首选"
                                    : (title.length() > 0 ? "已导入「" + title + "」" : "已导入洛雪音源配置"));
                }
            });
        } catch (Throwable t) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    Toast2.show(MusicSettingsActivity.this, "导入失败，请检查 .js / JSON 格式");
                }
            });
        }
    }

    private void refreshSummary() {
        curMode = Prefs.getString(this, "music.mode", "lx_api");
        curSource = Prefs.getString(this, "music.source", "all");
        curQuality = Prefs.getString(this, "music.quality", "320k");
        String base = Prefs.getString(this, "music.base", "");
        String direct = Prefs.getString(this, "music.directUrl", "");
        String name = Prefs.getString(this, "music.sourceName", "");
        String scriptFile = Prefs.getString(this, "music.scriptFile", "");
        JSONObject m = Prefs.config(this).optJSONObject("music");
        JSONArray srcs = m == null ? null : m.optJSONArray("sources");
        int srcCount = srcs == null ? 0 : srcs.length();

        if (sourceStatusRow == null) {
            return;
        }
        boolean ready;
        if ("lx_script".equals(curMode)) {
            ready = scriptFile.trim().length() > 0;
        } else if ("direct".equals(curMode)) {
            ready = Prefs.isValidHttpUrl(direct);
        } else {
            ready = Prefs.isValidHttpUrl(base) || Prefs.isValidHttpUrl(direct);
        }
        if (!ready) {
            sourceStatusRow.value("未就绪");
            sourceStatusRow.subtitle(srcCount > 0
                    ? "当前音源地址无效或已全部停用 · 请在下方列表中检查/切换"
                    : "导入 .js / JSON 后即可多源顺延语音点歌");
        } else {
            String modeLabel = "lx_script".equals(curMode) ? "洛雪 JS 脚本"
                    : ("direct".equals(curMode) ? "直链模式"
                    : ("lx_source".equals(curMode) ? "自定义源" : "聚合 API"));
            String displayName = name.length() > 0 ? name
                    : ("lx_script".equals(curMode) ? scriptFile : ("direct".equals(curMode) ? "音频直链" : base));
            sourceStatusRow.value(srcCount > 1 ? ("共 " + srcCount + " 源") : "已就绪");
            sourceStatusRow.subtitle(displayName + " · " + modeLabel + "（首选）");
        }
    }

    // ---------------------------------------------------------------- 播放偏好

    private void buildPreferenceSection() {
        SettingsSection sec = page.section("播放偏好");

        curSource = Prefs.getString(this, "music.source", "all");
        curQuality = Prefs.getString(this, "music.quality", "320k");

        SettingsRow sRow = sec.segmentRow(IconDraw.LIST, "搜索 / 默认平台",
                new String[]{"聚合", "酷我", "网易云", "QQ", "酷狗", "咪咕"},
                indexOf(SOURCES, curSource), new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        curSource = SOURCES[idx];
                        patchPrefsField("source", curSource);
                    }
                });
        sourceSeg = findSeg(sRow);

        SettingsRow qRow = sec.segmentRow(IconDraw.SPEAKER, "音质偏好",
                new String[]{"128k", "320k", "FLAC"},
                indexOf(QUALITIES, curQuality), new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        curQuality = QUALITIES[idx];
                        patchPrefsField("quality", curQuality);
                    }
                });
        qualitySeg = findSeg(qRow);

        String curPlayMode = MusicPlayer.get(this).playMode();
        SettingsRow pmRow = sec.segmentRow(IconDraw.REPEAT_ALL, "播放模式",
                new String[]{"顺序播放", "单曲循环", "随机播放"},
                indexOf(PLAY_MODES, curPlayMode), new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        MusicPlayer mp = MusicPlayer.get(MusicSettingsActivity.this);
                        mp.setPlayMode(PLAY_MODES[idx]);
                        Toast2.show(MusicSettingsActivity.this, "已切换为" + mp.playModeText());
                    }
                });
        playModeSeg = findSeg(pmRow);
    }

    private void patchPrefsField(String key, String value) {
        try {
            JSONObject curMusic = Prefs.config(this).optJSONObject("music");
            JSONObject patch = new JSONObject().put(key, value);
            if (curMusic != null) {
                String activeId = curMusic.optString("activeSourceId", "");
                JSONArray srcs = curMusic.optJSONArray("sources");
                if (activeId.length() > 0 && srcs != null) {
                    JSONArray nextSrcs = new JSONArray();
                    boolean changed = false;
                    for (int i = 0; i < srcs.length(); i++) {
                        JSONObject orig = srcs.optJSONObject(i);
                        if (orig == null) {
                            continue;
                        }
                        JSONObject copy = new JSONObject(orig.toString());
                        if (activeId.equals(copy.optString("id", ""))) {
                            String mode = copy.optString("mode", "");
                            JSONArray plats = copy.optJSONArray("platforms");
                            boolean multiPlatScript = "lx_script".equals(mode)
                                    && (plats == null || plats.length() != 1);
                            if ("quality".equals(key)) {
                                copy.put("quality", value);
                                changed = true;
                            } else if ("source".equals(key) && !multiPlatScript && !"direct".equals(mode)) {
                                copy.put("source", value);
                                changed = true;
                            }
                        }
                        nextSrcs.put(copy);
                    }
                    if (changed) {
                        patch.put("sources", nextSrcs);
                    }
                }
            }
            Prefs.patch(this, new JSONObject().put("music", patch));
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 搜歌试听

    private void buildSearchCard() {
        SettingsSection sec = page.section("搜歌试播");

        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(16), Ui.dp(12), Ui.dp(16), Ui.dp(14));

        keywordInput = input("输入歌名或歌手，如：晴天 周杰伦", "");
        box.addView(keywordInput, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        statusText = Ui.text(this, "导入音源后，点下方即可搜歌并直接播放。",
                Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        statusText.setLineSpacing(Ui.dp(3), 1f);
        LinearLayout.LayoutParams sp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = Ui.dp(8);
        box.addView(statusText, sp);

        LinearLayout row = Ui.row(this);
        LinearLayout.LayoutParams rp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.topMargin = Ui.dp(10);

        TextView playNow = Ui.text(this, "搜索并试播", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
        playNow.setGravity(Gravity.CENTER);
        playNow.setPadding(Ui.dp(10), Ui.dp(11), Ui.dp(10), Ui.dp(11));
        playNow.setMinHeight(Ui.dp(42));
        Ui.pressable(playNow, 12, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.16f));
        Ui.clickable(playNow, new Runnable() {
            @Override
            public void run() {
                String kw = text(keywordInput);
                if (kw.length() == 0) {
                    Toast2.show(MusicSettingsActivity.this, "先输入歌名");
                    return;
                }
                MusicPlayer.get(MusicSettingsActivity.this).playByQuery(kw, curSource);
                statusText.setTextColor(Theme.TEXT_DIM);
                statusText.setText("正在搜索并解析「" + kw + "」…");
            }
        });
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        p1.rightMargin = Ui.dp(10);
        row.addView(playNow, p1);

        TextView stopBtn = smallSecondaryBtn("停止播放");
        Ui.clickable(stopBtn, new Runnable() {
            @Override
            public void run() {
                MusicPlayer.get(MusicSettingsActivity.this).stop();
                updatePlayerStatus();
            }
        });
        row.addView(stopBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(row, rp);
        sec.addFull(box);

        sec.valueRow(IconDraw.LIST, "聚合搜歌 / 列出结果", "按当前所选平台搜歌并选曲播放（最多 20 首）", new Runnable() {
            @Override
            public void run() {
                doSearch();
            }
        });

        resultsCard = new SoftCard(this);
        resultsCard.fill(Theme.CARD);
        resultsCard.setVisibility(View.GONE);
        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, "搜索结果", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular()));
        resultsBox = Ui.column(this);
        LinearLayout.LayoutParams rlp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Ui.dp(6);
        col.addView(resultsBox, rlp);
        resultsCard.addView(col, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        page.custom(resultsCard);

        SettingsSection plSec = page.section("搜歌单（模糊搜索 · 顺序 / 随机播放）");
        LinearLayout plBox = Ui.column(this);
        plBox.setPadding(Ui.dp(16), Ui.dp(12), Ui.dp(16), Ui.dp(14));

        playlistKeywordInput = input("输入主题或心情，如：睡前、助眠、开车、老歌", "");
        plBox.addView(playlistKeywordInput, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        playlistStatusText = Ui.text(this, "支持模糊匹配，搜索后返回前 5 个歌单供选播。",
                Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        playlistStatusText.setLineSpacing(Ui.dp(3), 1f);
        LinearLayout.LayoutParams psp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        psp.topMargin = Ui.dp(8);
        plBox.addView(playlistStatusText, psp);

        TextView plSearchBtn = Ui.text(this, "模糊搜索歌单", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
        plSearchBtn.setGravity(Gravity.CENTER);
        plSearchBtn.setPadding(Ui.dp(10), Ui.dp(11), Ui.dp(10), Ui.dp(11));
        plSearchBtn.setMinHeight(Ui.dp(42));
        Ui.pressable(plSearchBtn, 12, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.16f));
        Ui.clickable(plSearchBtn, new Runnable() {
            @Override
            public void run() {
                doPlaylistSearch();
            }
        });
        LinearLayout.LayoutParams pbp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        pbp.topMargin = Ui.dp(10);
        plBox.addView(plSearchBtn, pbp);
        plSec.addFull(plBox);

        playlistResultsCard = new SoftCard(this);
        playlistResultsCard.fill(Theme.CARD);
        playlistResultsCard.setVisibility(View.GONE);
        LinearLayout plCol = Ui.column(this);
        plCol.addView(Ui.text(this, "歌单结果", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular()));
        playlistResultsBox = Ui.column(this);
        LinearLayout.LayoutParams prlp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        prlp.topMargin = Ui.dp(6);
        plCol.addView(playlistResultsBox, prlp);
        playlistResultsCard.addView(plCol, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        page.custom(playlistResultsCard);
    }

    // ---------------------------------------------------------------- 语音技能

    private void buildSkillsSection() {
        SettingsSection sec = page.section("语音技能");

        sec.switchRow(IconDraw.HEART, "播报歌名",
                "本地点歌前念一遍歌名与歌手",
                Prefs.getBool(this, "skills.announceTrack", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(MusicSettingsActivity.this, "skills.announceTrack", checked);
                    }
                });

        sec.switchRow(IconDraw.BOLT, "本地技能总开关",
                "关闭后所有口令直接交给 AI 大模型处理",
                Prefs.getBool(this, "skills.enabled", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(MusicSettingsActivity.this, "skills.enabled", checked);
                    }
                });
    }

    // ---------------------------------------------------------------- 折叠高级配置

    private void buildAdvancedSection() {
        SettingsSection toggleSec = page.section("手动调试（一般无需填写）");
        advToggleRow = toggleSec.valueRow(IconDraw.GEAR, "手动接口参数", "点击展开", new Runnable() {
            @Override
            public void run() {
                advOpen = !advOpen;
                advContainer.setVisibility(advOpen ? View.VISIBLE : View.GONE);
                advToggleRow.value(advOpen ? "收起" : "点击展开");
            }
        });

        advContainer = Ui.column(this);
        advContainer.setVisibility(View.GONE);

        SettingsSection sec = new SettingsSection(this);
        curMode = Prefs.getString(this, "music.mode", "lx_api");
        manualMode = "lx_script".equals(curMode) ? "lx_api" : curMode;
        SettingsRow mRow = sec.segmentRow(IconDraw.WAVE, "接口模式",
                new String[]{"聚合 API", "自定义源", "音频直链"},
                indexOf(MODES, manualMode), new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        manualMode = MODES[idx];
                    }
                });
        modeSeg = findSeg(mRow);

        baseInput = input("http://192.168.1.9:3000", "");
        apiKeyInput = input("X-Request-Key 鉴权密钥（可留空）", "");
        searchInput = input("/search?keyword={keyword}&source={source}&page=1&limit={limit}", "");
        urlInput = input("/url?id={id}&source={source}&quality={quality}", "");
        directInput = input("http://…/song.mp3（可留空）", "");
        timeoutInput = input("15000", "");
        timeoutInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        syncInputsFromPrefs();

        sec.addFull(field("服务根地址（music.base）", baseInput));
        sec.addFull(field("鉴权密钥（X-Request-Key）", apiKeyInput));
        sec.addFull(field("搜索路径模板", searchInput));
        sec.addFull(field("取流路径模板", urlInput));
        sec.addFull(field("音频直链（directUrl）", directInput));
        sec.addFull(field("超时毫秒", timeoutInput));

        sec.valueRow(IconDraw.CHECK, "保存并加入音源列表", "校检地址后写入多源列表并设首选", new Runnable() {
            @Override
            public void run() {
                saveManual();
            }
        });

        advContainer.addView(sec, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        page.custom(advContainer);
    }

    private void syncInputsFromPrefs() {
        curMode = Prefs.getString(this, "music.mode", "lx_api");
        manualMode = "lx_script".equals(curMode) ? "lx_api" : curMode;
        curSource = Prefs.getString(this, "music.source", "all");
        curQuality = Prefs.getString(this, "music.quality", "320k");
        if (modeSeg != null) {
            modeSeg.setSelected(indexOf(MODES, manualMode), false);
        }
        if (sourceSeg != null) {
            sourceSeg.setSelected(indexOf(SOURCES, curSource), false);
        }
        if (qualitySeg != null) {
            qualitySeg.setSelected(indexOf(QUALITIES, curQuality), false);
        }
        if (playModeSeg != null) {
            playModeSeg.setSelected(indexOf(PLAY_MODES, MusicPlayer.get(this).playMode()), false);
        }
        if (baseInput != null) {
            baseInput.setText(Prefs.getString(this, "music.base", ""));
        }
        if (apiKeyInput != null) {
            apiKeyInput.setText(Prefs.getString(this, "music.apiKey", ""));
        }
        if (searchInput != null) {
            searchInput.setText(Prefs.getString(this, "music.searchPath",
                    "/search?keyword={keyword}&source={source}&page=1&limit={limit}"));
        }
        if (urlInput != null) {
            urlInput.setText(Prefs.getString(this, "music.urlPath",
                    "/url?id={id}&source={source}&quality={quality}"));
        }
        if (directInput != null) {
            directInput.setText(Prefs.getString(this, "music.directUrl", ""));
        }
        if (timeoutInput != null) {
            timeoutInput.setText(String.valueOf(Prefs.getInt(this, "music.timeoutMs", 15000)));
        }
    }

    private void saveManual() {
        int timeout = parseInt(text(timeoutInput), 15000);
        if (timeout < 1000) {
            timeout = 1000;
        }
        if (timeout > 120000) {
            timeout = 120000;
        }
        final String base = text(baseInput).replaceAll("/+$", "");
        final String direct = text(directInput);
        final String saveMode = MODES[indexOf(MODES, manualMode)];
        if ("direct".equals(saveMode)) {
            if (!Prefs.isValidHttpUrl(direct)) {
                Toast2.show(this, "直链模式下请填写完整的 http:// 或 https:// 地址");
                return;
            }
        } else if (!Prefs.isValidHttpUrl(base)) {
            Toast2.show(this, "请填写完整的 http:// 或 https:// 服务根地址");
            return;
        }
        final int finalTimeout = timeout;
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject curMusic = Prefs.config(MusicSettingsActivity.this).optJSONObject("music");
                    String activeId = curMusic == null ? "" : curMusic.optString("activeSourceId", "");
                    String activeMode = curMusic == null ? "" : curMusic.optString("mode", "");
                    boolean activeIsScript = "lx_script".equals(activeMode);
                    if (!activeIsScript && curMusic != null && activeId.length() > 0) {
                        JSONArray list = curMusic.optJSONArray("sources");
                        if (list != null) {
                            for (int i = 0; i < list.length(); i++) {
                                JSONObject item = list.optJSONObject(i);
                                if (item != null && activeId.equals(item.optString("id", ""))
                                        && "lx_script".equals(item.optString("mode", ""))) {
                                    activeIsScript = true;
                                    break;
                                }
                            }
                        }
                    }
                    String targetId = activeIsScript ? "" : activeId;
                    String curName = activeIsScript ? ""
                            : Prefs.getString(MusicSettingsActivity.this, "music.sourceName", "");
                    JSONObject src = new JSONObject()
                            .put("id", targetId)
                            .put("name", curName.length() > 0 ? curName : ("direct".equals(saveMode) ? "手动直链" : base))
                            .put("mode", saveMode)
                            .put("source", curSource)
                            .put("quality", curQuality)
                            .put("base", base)
                            .put("apiKey", text(apiKeyInput))
                            .put("searchPath", orDefault(searchInput,
                                    "/search?keyword={keyword}&source={source}&page=1&limit={limit}"))
                            .put("urlPath", orDefault(urlInput,
                                    "/url?id={id}&source={source}&quality={quality}"))
                            .put("directUrl", direct)
                            .put("enabled", true);
                    Prefs.patch(MusicSettingsActivity.this, new JSONObject().put("music",
                            new JSONObject().put("timeoutMs", finalTimeout)));
                    CoreBridge.get().ensureInit(MusicSettingsActivity.this);
                    String res = CoreBridge.request(new JSONObject()
                            .put("cmd", "music_source_save")
                            .put("source", src)
                            .toString());
                    final JSONObject o = new JSONObject(res);
                    if (!o.optBoolean("ok", false)) {
                        final String msg = o.optString("msg", "保存失败");
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                Toast2.show(MusicSettingsActivity.this, msg);
                            }
                        });
                        return;
                    }
                    JSONObject music = o.optJSONObject("music");
                    if (music != null) {
                        Prefs.patch(MusicSettingsActivity.this, new JSONObject().put("music", music));
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            syncInputsFromPrefs();
                            refreshSummary();
                            renderSources();
                            Toast2.show(MusicSettingsActivity.this, "已保存并同步到音源列表");
                        }
                    });
                } catch (Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast2.show(MusicSettingsActivity.this, "保存失败：" + t.getClass().getSimpleName());
                        }
                    });
                }
            }
        });
    }

    // ---------------------------------------------------------------- 搜索结果

    private void doSearch() {
        String kw = text(keywordInput);
        if (kw.length() == 0) {
            Toast2.show(this, "先输入一个关键词");
            return;
        }
        final int gen = ++searchGen;
        statusText.setTextColor(Theme.TEXT_DIM);
        statusText.setText("正在搜索「" + kw + "」…");
        try {
            JSONObject req = new JSONObject();
            req.put("cmd", "music_search");
            req.put("keyword", kw);
            req.put("source", curSource);
            SpeakerService.command(this, req.toString());
        } catch (Throwable t) {
            statusText.setTextColor(Theme.RED);
            statusText.setText("搜索请求发送失败");
            return;
        }
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen == searchGen && statusText != null
                        && statusText.getText().toString().startsWith("正在搜索")) {
                    statusText.setTextColor(Theme.ORANGE);
                    statusText.setText("搜索超时：请检查音源 JSON 配置或网络连接。");
                }
            }
        }, 15000L);
        clearResults();
    }

    private void clearResults() {
        if (resultsBox != null) {
            resultsBox.removeAllViews();
        }
        if (resultsCard != null) {
            resultsCard.setVisibility(View.GONE);
        }
    }

    private void renderResults(JSONArray tracks) {
        if (resultsBox == null || resultsCard == null) {
            return;
        }
        resultsBox.removeAllViews();
        if (tracks == null || tracks.length() == 0) {
            resultsCard.setVisibility(View.GONE);
            return;
        }
        resultsCard.setVisibility(View.VISIBLE);
        int n = Math.min(20, tracks.length());
        for (int i = 0; i < n; i++) {
            final JSONObject t = tracks.optJSONObject(i);
            if (t == null) {
                continue;
            }
            final String name = t.optString("name", "未知曲目");
            final String artist = t.optString("artist", "");
            final String plat = platLabel(t.optString("source", ""));
            final String interval = t.optString("interval", "");
            StringBuilder subSb = new StringBuilder();
            if (plat.length() > 0) {
                subSb.append('[').append(plat).append("] ");
            }
            subSb.append(artist.length() > 0 ? artist : "未知歌手");
            if (interval.length() > 0) {
                subSb.append(" · ").append(interval);
            }
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Ui.dp(48));
            row.setPadding(Ui.dp(2), Ui.dp(4), 0, Ui.dp(4));

            LinearLayout texts = Ui.column(this);
            TextView title = Ui.text(this, name, Theme.T_BODY, Theme.TEXT, Theme.regular());
            title.setSingleLine(true);
            TextView sub = Ui.text(this, subSb.toString(),
                    Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
            sub.setSingleLine(true);
            texts.addView(title);
            texts.addView(sub);
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView loopBtn = Ui.text(this, "循环", Theme.T_SUB, Theme.ACCENT, Theme.medium());
            loopBtn.setGravity(Gravity.CENTER);
            loopBtn.setMinWidth(Ui.dp(52));
            loopBtn.setMinHeight(Ui.dp(40));
            loopBtn.setPadding(Ui.dp(10), Ui.dp(10), Ui.dp(10), Ui.dp(10));
            Ui.pressable(loopBtn, 10, Theme.alpha(Theme.ACCENT, 0.14f), Theme.alpha(Theme.ACCENT, 0.28f));
            Ui.clickable(loopBtn, new Runnable() {
                @Override
                public void run() {
                    MusicPlayer mp = MusicPlayer.get(MusicSettingsActivity.this);
                    mp.setPlayMode(MusicPlayer.MODE_SINGLE);
                    mp.playTrack(t);
                    if (playModeSeg != null) {
                        playModeSeg.setSelected(indexOf(PLAY_MODES, MusicPlayer.MODE_SINGLE), false);
                    }
                    statusText.setTextColor(Theme.TEXT_DIM);
                    statusText.setText("正在单曲循环「" + name
                            + (artist.length() > 0 ? " - " + artist : "") + "」…");
                }
            });
            LinearLayout.LayoutParams lbp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lbp.rightMargin = Ui.dp(6);
            row.addView(loopBtn, lbp);

            TextView play = Ui.text(this, "播放", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
            play.setGravity(Gravity.CENTER);
            play.setMinWidth(Ui.dp(56));
            play.setMinHeight(Ui.dp(40));
            play.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
            Ui.pressable(play, 10, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
            Ui.clickable(play, new Runnable() {
                @Override
                public void run() {
                    MusicPlayer.get(MusicSettingsActivity.this).playTrack(t);
                    statusText.setTextColor(Theme.TEXT_DIM);
                    statusText.setText("正在播放「" + name
                            + (artist.length() > 0 ? " - " + artist : "") + "」…");
                }
            });
            row.addView(play);
            resultsBox.addView(row, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            if (i < n - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(Theme.HAIRLINE);
                resultsBox.addView(divider, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        Math.max(1, Ui.dp(0.7f))));
            }
        }
    }

    private void doPlaylistSearch() {
        String kw = text(playlistKeywordInput);
        if (kw.length() == 0) {
            Toast2.show(this, "先输入歌单关键词，如：睡前");
            return;
        }
        playlistStatusText.setTextColor(Theme.TEXT_DIM);
        playlistStatusText.setText("正在模糊搜索「" + kw + "」相关歌单…");
        try {
            JSONObject req = new JSONObject();
            req.put("cmd", "music_playlist_search");
            req.put("keyword", kw);
            req.put("source", curSource);
            req.put("limit", 5);
            SpeakerService.command(this, req.toString());
        } catch (Throwable t) {
            playlistStatusText.setTextColor(Theme.RED);
            playlistStatusText.setText("歌单搜索请求失败");
        }
        if (playlistResultsCard != null) {
            playlistResultsCard.setVisibility(View.GONE);
        }
    }

    private void renderPlaylistResults(JSONArray playlists) {
        if (playlistResultsBox == null || playlistResultsCard == null) {
            return;
        }
        playlistResultsBox.removeAllViews();
        if (playlists == null || playlists.length() == 0) {
            playlistResultsCard.setVisibility(View.GONE);
            return;
        }
        playlistResultsCard.setVisibility(View.VISIBLE);
        int n = Math.min(10, playlists.length());
        for (int i = 0; i < n; i++) {
            final JSONObject p = playlists.optJSONObject(i);
            if (p == null) {
                continue;
            }
            final String id = p.optString("id", "");
            final String source = p.optString("source", "");
            final String name = p.optString("name", "未命名歌单");
            final String author = p.optString("author", "");
            final int count = p.optInt("trackCount", 0);
            StringBuilder subSb = new StringBuilder();
            String pl = platLabel(source);
            if (pl.length() > 0) {
                subSb.append('[').append(pl).append("] ");
            }
            subSb.append(count).append(" 首");
            if (author.length() > 0) {
                subSb.append(" · ").append(author);
            }

            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Ui.dp(48));
            row.setPadding(Ui.dp(2), Ui.dp(4), 0, Ui.dp(4));

            LinearLayout texts = Ui.column(this);
            TextView title = Ui.text(this, (i + 1) + ". " + name, Theme.T_BODY, Theme.TEXT, Theme.regular());
            title.setSingleLine(true);
            TextView sub = Ui.text(this, subSb.toString(), Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
            sub.setSingleLine(true);
            texts.addView(title);
            texts.addView(sub);
            row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView shufBtn = Ui.text(this, "随机", Theme.T_SUB, Theme.ACCENT, Theme.medium());
            shufBtn.setGravity(Gravity.CENTER);
            shufBtn.setMinWidth(Ui.dp(48));
            shufBtn.setMinHeight(Ui.dp(38));
            shufBtn.setPadding(Ui.dp(10), Ui.dp(8), Ui.dp(10), Ui.dp(8));
            Ui.pressable(shufBtn, 10, Theme.alpha(Theme.ACCENT, 0.14f), Theme.alpha(Theme.ACCENT, 0.28f));
            Ui.clickable(shufBtn, new Runnable() {
                @Override
                public void run() {
                    triggerPlaylistPlay(id, source, name, MusicPlayer.MODE_SHUFFLE);
                }
            });
            LinearLayout.LayoutParams sbp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            sbp.rightMargin = Ui.dp(6);
            row.addView(shufBtn, sbp);

            TextView ordBtn = Ui.text(this, "顺序", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
            ordBtn.setGravity(Gravity.CENTER);
            ordBtn.setMinWidth(Ui.dp(48));
            ordBtn.setMinHeight(Ui.dp(38));
            ordBtn.setPadding(Ui.dp(10), Ui.dp(8), Ui.dp(10), Ui.dp(8));
            Ui.pressable(ordBtn, 10, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
            Ui.clickable(ordBtn, new Runnable() {
                @Override
                public void run() {
                    triggerPlaylistPlay(id, source, name, MusicPlayer.MODE_ORDER);
                }
            });
            row.addView(ordBtn);
            playlistResultsBox.addView(row, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            if (i < n - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(Theme.HAIRLINE);
                playlistResultsBox.addView(divider, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        Math.max(1, Ui.dp(0.7f))));
            }
        }
    }

    private void triggerPlaylistPlay(String id, String source, String name, String playMode) {
        try {
            MusicPlayer.get(this).setPlayMode(playMode);
            if (playModeSeg != null) {
                playModeSeg.setSelected(indexOf(PLAY_MODES, playMode), false);
            }
            JSONObject cmd = new JSONObject()
                    .put("cmd", "music_playlist_play")
                    .put("id", id)
                    .put("source", source)
                    .put("name", name)
                    .put("playMode", playMode);
            playlistStatusText.setTextColor(Theme.TEXT_DIM);
            playlistStatusText.setText("正在加载《" + name + "》("
                    + (MusicPlayer.MODE_SHUFFLE.equals(playMode) ? "随机" : "顺序") + ")…");
            SpeakerService.command(this, cmd.toString());
        } catch (Throwable t) {
            Toast2.show(this, "播放歌单请求失败");
        }
    }

    // ---------------------------------------------------------------- 状态 & 事件

    private void updatePlayerStatus() {
        if (statusText == null) {
            return;
        }
        MusicPlayer m = MusicPlayer.get(this);
        if (playModeSeg != null) {
            playModeSeg.setSelected(indexOf(PLAY_MODES, m.playMode()), false);
        }
        String text = m.stateText();
        if (m.state() == MusicPlayer.S_PLAYING && m.currentName().length() > 0) {
            String artist = m.currentArtist();
            text = "正在播放：" + m.currentName() + (artist.length() > 0 ? " - " + artist : "")
                    + " · " + m.playModeText();
        }
        statusText.setTextColor(m.isPlaying() ? Theme.GREEN : Theme.TEXT_FAINT);
        statusText.setText(text);
    }

    private void registerEvents() {
        evReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                final String t = i.getStringExtra("type");
                final String r = i.getStringExtra("json");
                if (t == null || r == null) {
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        onAsyncEvent(t, r);
                    }
                });
            }
        };
        IntentFilter f = new IntentFilter(SpeakerService.ACTION_EVENT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(evReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(evReceiver, f);
            }
        } catch (Throwable ignored) {
            evReceiver = null;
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

    private void onAsyncEvent(String type, String raw) {
        try {
            JSONObject o = new JSONObject(raw);
            if ("musicResult".equals(type) || "music_result".equals(type)) {
                JSONArray tracks = o.optJSONArray("tracks");
                int n = tracks == null ? 0 : tracks.length();
                if (n == 0) {
                    statusText.setTextColor(Theme.ORANGE);
                    statusText.setText("没有搜到「" + o.optString("keyword", "") + "」");
                    clearResults();
                } else {
                    statusText.setTextColor(Theme.GREEN);
                    statusText.setText("搜到 " + n + " 首，点右侧「播放」试试");
                    renderResults(tracks);
                }
            } else if ("music_state".equals(type)) {
                boolean playing = o.optBoolean("playing", false);
                boolean paused = o.optBoolean("paused", false);
                String name = o.optString("name", "");
                String artist = o.optString("artist", "");
                String pm = o.optString("playMode", "");
                String pmText = o.optString("playModeText", "");
                if (playModeSeg != null && pm.length() > 0) {
                    playModeSeg.setSelected(indexOf(PLAY_MODES, pm), false);
                }
                statusText.setTextColor(playing ? Theme.GREEN : Theme.TEXT_DIM);
                if (name.length() > 0 && (playing || paused)) {
                    statusText.setText((paused ? "已暂停：" : "正在播放：") + name
                            + (artist.length() > 0 ? " - " + artist : "")
                            + (pmText.length() > 0 ? " · " + pmText : ""));
                } else {
                    statusText.setText(o.optString("text", "未播放"));
                }
            } else if ("error".equals(type) && "music".equals(o.optString("code", ""))) {
                statusText.setTextColor(Theme.RED);
                statusText.setText("音乐出错：" + o.optString("msg", "未知错误"));
            } else if ("error".equals(type) && "book".equals(o.optString("code", "")) && bookStatusText != null) {
                bookStatusText.setTextColor(Theme.RED);
                bookStatusText.setText("绘本出错：" + o.optString("msg", "未知错误"));
            } else if ("cmd_result".equals(type)) {
                String cmd = o.optString("cmd", "");
                boolean ok = o.optBoolean("ok", false);
                String reply = o.optString("reply", "");
                if ("music_source_test".equals(cmd)) {
                    Toast2.show(this, reply.length() > 0 ? reply : (ok ? "音源测试通过" : "音源不可用"));
                } else if ("music_playlist_search".equals(cmd) && playlistStatusText != null) {
                    if (ok) {
                        JSONArray list = o.optJSONArray("playlists");
                        int cnt = list == null ? 0 : list.length();
                        playlistStatusText.setTextColor(cnt > 0 ? Theme.GREEN : Theme.ORANGE);
                        playlistStatusText.setText(cnt > 0
                                ? "找到 " + cnt + " 个相关歌单，点击右侧「顺序」或「随机」播放"
                                : "没有找到匹配歌单");
                        renderPlaylistResults(list);
                    } else {
                        playlistStatusText.setTextColor(Theme.RED);
                        playlistStatusText.setText(reply.length() > 0 ? reply : "歌单搜索失败");
                        renderPlaylistResults(null);
                    }
                } else if ("music_playlist_play".equals(cmd) && playlistStatusText != null) {
                    playlistStatusText.setTextColor(ok ? Theme.GREEN : Theme.RED);
                    playlistStatusText.setText(reply.length() > 0 ? reply : (ok ? "正在播放歌单" : "歌单播放失败"));
                } else if ("book_test".equals(cmd) && bookStatusText != null) {
                    bookStatusText.setTextColor(ok ? Theme.GREEN : Theme.RED);
                    bookStatusText.setText(reply.length() > 0 ? reply : (ok ? "连接成功" : "连接失败"));
                } else if ("book_play".equals(cmd) && bookStatusText != null) {
                    bookStatusText.setTextColor(ok ? Theme.GREEN : Theme.RED);
                    bookStatusText.setText(reply.length() > 0 ? reply : (ok ? "开始播放绘本" : "播放失败"));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 工具控件

    private EditText input(String hint, String value) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(value == null ? "" : value);
        e.setHint(hint);
        e.setTextColor(Theme.TEXT);
        e.setHintTextColor(Theme.TEXT_FAINT);
        e.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        e.setBackground(Ui.round(Theme.CONTROL_BG, 12));
        e.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        e.setMinHeight(Ui.dp(44));
        return e;
    }

    private View field(String label, EditText e) {
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(6));
        col.addView(Ui.text(this, label, Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular()));
        LinearLayout.LayoutParams ep = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ep.topMargin = Ui.dp(6);
        col.addView(e, ep);
        return col;
    }

    private static IOSSwitch findSwitch(View v) {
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

    private static SegmentedControl findSeg(View v) {
        if (v instanceof SegmentedControl) {
            return (SegmentedControl) v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                SegmentedControl s = findSeg(g.getChildAt(i));
                if (s != null) {
                    return s;
                }
            }
        }
        return null;
    }

    private static int indexOf(String[] arr, String target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(target)) {
                return i;
            }
        }
        return 0;
    }

    private static String platLabel(String code) {
        if (code == null) {
            return "";
        }
        switch (code.trim().toLowerCase()) {
            case "tx":
                return "QQ";
            case "wy":
                return "网易云";
            case "kw":
                return "酷我";
            case "kg":
                return "酷狗";
            case "mg":
                return "咪咕";
            default:
                return code.trim();
        }
    }

    private static String text(EditText e) {
        return e == null ? "" : e.getText().toString().trim();
    }

    private static String orDefault(EditText e, String def) {
        String v = text(e);
        return v.length() == 0 ? def : v;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }
}
