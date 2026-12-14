package com.xiaozhi.speaker.ui.settings;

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

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.MusicPlayer;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SegmentedControl;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;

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
    private static final int MAX_IMPORT_BYTES = 512 * 1024;
    private static final String[] MODES = {"lx_api", "lx_source", "direct"};
    private static final String[] SOURCES = {"kw", "wy", "tx", "kg", "mg"};
    private static final String[] QUALITIES = {"128k", "320k", "flac"};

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
    private String curSource = "kw";
    private String curQuality = "320k";

    private SettingsRow sourceStatusRow;
    private SegmentedControl modeSeg;
    private SegmentedControl sourceSeg;
    private SegmentedControl qualitySeg;

    private EditText baseInput;
    private EditText apiKeyInput;
    private EditText searchInput;
    private EditText urlInput;
    private EditText directInput;
    private EditText timeoutInput;
    private EditText keywordInput;

    private TextView statusText;
    private SoftCard resultsCard;
    private LinearLayout resultsBox;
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

        buildImportCard();
        buildPreferenceSection();
        buildSearchCard();
        buildSkillsSection();
        buildAdvancedSection();

        registerEvents();
        refreshSummary();
        updatePlayerStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSummary();
        updatePlayerStatus();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        unregisterEvents();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 一键导入 JSON

    private void buildImportCard() {
        SettingsSection sec = page.section("洛雪音乐源（免装 App，直接可用）");

        sourceStatusRow = sec.row(IconDraw.MUSIC, "当前音源", "内置搜歌引擎 · 导入 JSON 即可语音点歌", false);

        LinearLayout actBox = Ui.column(this);
        actBox.setPadding(Ui.dp(16), Ui.dp(6), Ui.dp(16), Ui.dp(14));

        TextView importBtn = Ui.text(this, "导入 JSON 配置文件", Theme.T_BODY, 0xFFFFFFFF, Theme.medium());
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

        TextView pasteBtn = smallSecondaryBtn("粘贴 JSON 内容");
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

    private void showPasteDialog() {
        final EditText et = new EditText(this);
        et.setHint("粘贴音源 JSON 配置（支持 apiUrl / base / apiKey 等字段）");
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_SUB));
        et.setBackground(Ui.round(Theme.CONTROL_BG, 12));
        et.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        et.setMinLines(5);
        et.setMaxLines(10);
        et.setGravity(Gravity.TOP | Gravity.START);
        new AlertDialog.Builder(this)
                .setTitle("粘贴音源 JSON")
                .setView(et)
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        final String content = et.getText() == null ? "" : et.getText().toString().trim();
                        if (content.length() == 0) {
                            Toast2.show(MusicSettingsActivity.this, "请先粘贴 JSON 内容");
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
                .setTitle("如何使用洛雪音源 JSON")
                .setMessage("不需要在设备上安装洛雪音乐 App！\n\n"
                        + "本应用内置了酷我/酷狗/网易云搜歌引擎，只要通过上方导入含有接口地址的 JSON 配置文件，"
                        + "喊「小智小智，播放晴天」就会直接联网搜歌、取流并播放。\n\n"
                        + "推荐 JSON 格式示例：\n" + SAMPLE_JSON)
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
            if (music != null) {
                Prefs.patch(MusicSettingsActivity.this, new JSONObject().put("music", music));
            }
            ui.post(new Runnable() {
                @Override
                public void run() {
                    syncInputsFromPrefs();
                    refreshSummary();
                    String title = music == null ? "" : music.optString("sourceName", "");
                    Toast2.show(MusicSettingsActivity.this,
                            title.length() > 0 ? "已导入「" + title + "」" : "已导入洛雪音源配置");
                }
            });
        } catch (Throwable t) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    Toast2.show(MusicSettingsActivity.this, "导入失败，请检查 JSON 格式");
                }
            });
        }
    }

    private void refreshSummary() {
        curMode = Prefs.getString(this, "music.mode", "lx_api");
        curSource = Prefs.getString(this, "music.source", "kw");
        curQuality = Prefs.getString(this, "music.quality", "320k");
        String base = Prefs.getString(this, "music.base", "");
        String direct = Prefs.getString(this, "music.directUrl", "");
        String name = Prefs.getString(this, "music.sourceName", "");

        if (sourceStatusRow == null) {
            return;
        }
        boolean ready = "direct".equals(curMode) ? direct.length() > 0 : (base.length() > 0 || direct.length() > 0);
        if (!ready) {
            sourceStatusRow.value("未导入");
            sourceStatusRow.subtitle("无需安装洛雪 App · 点下方导入 JSON 即可直接语音点歌");
        } else {
            String modeLabel = "direct".equals(curMode) ? "直链模式"
                    : ("lx_source".equals(curMode) ? "自定义源" : "聚合 API");
            String displayName = name.length() > 0 ? name : ("direct".equals(curMode) ? "音频直链" : base);
            sourceStatusRow.value("已就绪");
            sourceStatusRow.subtitle(displayName + " · " + modeLabel);
        }
    }

    // ---------------------------------------------------------------- 播放偏好

    private void buildPreferenceSection() {
        SettingsSection sec = page.section("播放偏好");

        curSource = Prefs.getString(this, "music.source", "kw");
        curQuality = Prefs.getString(this, "music.quality", "320k");

        SettingsRow sRow = sec.segmentRow(IconDraw.LIST, "默认平台",
                new String[]{"酷我", "网易云", "QQ", "酷狗", "咪咕"},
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
    }

    private void patchPrefsField(String key, String value) {
        try {
            Prefs.patch(this, new JSONObject().put("music", new JSONObject().put(key, value)));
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
                MusicPlayer.get(MusicSettingsActivity.this).playByQuery(kw);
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

        sec.valueRow(IconDraw.LIST, "列出前 5 首搜索结果", "手工点选其中一首播放", new Runnable() {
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
                "关闭后所有口令都交由小智云端处理",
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
        SettingsRow mRow = sec.segmentRow(IconDraw.WAVE, "接口模式",
                new String[]{"聚合 API", "自定义源", "音频直链"},
                indexOf(MODES, curMode), new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        curMode = MODES[idx];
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

        sec.valueRow(IconDraw.CHECK, "保存手动配置", "写入并即时生效", new Runnable() {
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
        curSource = Prefs.getString(this, "music.source", "kw");
        curQuality = Prefs.getString(this, "music.quality", "320k");
        if (modeSeg != null) {
            modeSeg.setSelected(indexOf(MODES, curMode), false);
        }
        if (sourceSeg != null) {
            sourceSeg.setSelected(indexOf(SOURCES, curSource), false);
        }
        if (qualitySeg != null) {
            qualitySeg.setSelected(indexOf(QUALITIES, curQuality), false);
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
        try {
            JSONObject music = new JSONObject()
                    .put("mode", curMode)
                    .put("source", curSource)
                    .put("quality", curQuality)
                    .put("base", text(baseInput))
                    .put("apiKey", text(apiKeyInput))
                    .put("searchPath", orDefault(searchInput,
                            "/search?keyword={keyword}&source={source}&page=1&limit={limit}"))
                    .put("urlPath", orDefault(urlInput,
                            "/url?id={id}&source={source}&quality={quality}"))
                    .put("directUrl", text(directInput))
                    .put("timeoutMs", timeout);
            Prefs.patch(this, new JSONObject().put("music", music));
            refreshSummary();
            Toast2.show(this, "已保存手动配置");
        } catch (Throwable t) {
            Toast2.show(this, "保存失败：" + t.getClass().getSimpleName());
        }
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
        int n = Math.min(5, tracks.length());
        for (int i = 0; i < n; i++) {
            final JSONObject t = tracks.optJSONObject(i);
            if (t == null) {
                continue;
            }
            final String name = t.optString("name", "未知曲目");
            final String artist = t.optString("artist", "");
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Ui.dp(48));
            row.setPadding(Ui.dp(2), Ui.dp(4), 0, Ui.dp(4));

            LinearLayout texts = Ui.column(this);
            TextView title = Ui.text(this, name, Theme.T_BODY, Theme.TEXT, Theme.regular());
            title.setSingleLine(true);
            TextView sub = Ui.text(this, artist.length() > 0 ? artist : "未知歌手",
                    Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
            sub.setSingleLine(true);
            texts.addView(title);
            texts.addView(sub);
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView play = Ui.text(this, "播放", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
            play.setGravity(Gravity.CENTER);
            play.setMinWidth(Ui.dp(60));
            play.setMinHeight(Ui.dp(40));
            play.setPadding(Ui.dp(14), Ui.dp(10), Ui.dp(14), Ui.dp(10));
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

    // ---------------------------------------------------------------- 状态 & 事件

    private void updatePlayerStatus() {
        if (statusText == null) {
            return;
        }
        MusicPlayer m = MusicPlayer.get(this);
        String text = m.stateText();
        if (m.state() == MusicPlayer.S_PLAYING && m.currentName().length() > 0) {
            String artist = m.currentArtist();
            text = "正在播放：" + m.currentName() + (artist.length() > 0 ? " - " + artist : "");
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
                statusText.setTextColor(playing ? Theme.GREEN : Theme.TEXT_DIM);
                if (name.length() > 0 && (playing || paused)) {
                    statusText.setText((paused ? "已暂停：" : "正在播放：") + name
                            + (artist.length() > 0 ? " - " + artist : ""));
                } else {
                    statusText.setText(o.optString("text", "未播放"));
                }
            } else if ("error".equals(type) && "music".equals(o.optString("code", ""))) {
                statusText.setTextColor(Theme.RED);
                statusText.setText("音乐出错：" + o.optString("msg", "未知错误"));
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
