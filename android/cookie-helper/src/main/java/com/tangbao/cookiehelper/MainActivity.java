package com.tangbao.cookiehelper;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.tangbao.cookiehelper.ui.kit.AppDialog;
import com.tangbao.cookiehelper.ui.kit.IconDraw;
import com.tangbao.cookiehelper.ui.kit.IOSSwitch;
import com.tangbao.cookiehelper.ui.kit.SegmentedControl;
import com.tangbao.cookiehelper.ui.kit.SettingsPage;
import com.tangbao.cookiehelper.ui.kit.SettingsRow;
import com.tangbao.cookiehelper.ui.kit.SettingsSection;
import com.tangbao.cookiehelper.ui.kit.Theme;
import com.tangbao.cookiehelper.ui.kit.Toast2;
import com.tangbao.cookiehelper.ui.kit.Toolbar;
import com.tangbao.cookiehelper.ui.kit.Ui;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 糖包 Cookie 助手（与音箱一致的极简苹果风 UI）：
 * - 「取号与推送」：WebView 抓豆包 Cookie / DeepSeek Token、复制/粘贴兜底、局域网扫描并推送；
 * - 「音箱遥控」：套壳 WebView 加载音箱自带 WebUI，可直接在网页里粘贴 Cookie。
 */
public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 0x3101;
    private static final String SP_NAME = "cookie_helper_prefs";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Map<String, LanSpeaker> speakers = new LinkedHashMap<String, LanSpeaker>();
    private final Map<String, SettingsRow> speakerRows = new LinkedHashMap<String, SettingsRow>();
    private SpeakerScanner scanner;
    private SharedPreferences prefs;

    private String currentCookie = "";
    private String currentToken = "";
    private boolean autoPushEnabled = true;
    private boolean applyProviderEnabled = true;

    private SegmentedControl seg;
    private SettingsPage page1;
    private LinearLayout remotePanel;
    private SettingsRow cookieStatusRow;
    private SettingsRow tokenStatusRow;
    private SettingsRow scanRow;
    private SettingsRow netConfigRow;
    private SettingsSection speakerSec;

    // 音箱遥控页控件
    private WebView remoteWeb;
    private SettingsRow remoteTargetRow;
    private String remoteLoadedUrl = "";
    private boolean remoteTabVisible;

    // 自动推送辅助
    private boolean pushAfterScan;
    private String autoPushKindAfterScan;
    private boolean pushing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        prefs = getSharedPreferences(SP_NAME, Context.MODE_PRIVATE);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Theme.BG);

        Toolbar bar = new Toolbar(this, "糖包 Cookie 助手");
        bar.hideBack();
        bar.action(Theme.isDark() ? "浅色" : "深色", new Runnable() {
            @Override
            public void run() {
                Theme.toggle(MainActivity.this);
                recreate();
            }
        });
        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(52)));

        LinearLayout segWrap = Ui.column(this);
        Ui.pad(segWrap, Theme.PAGE_PAD, 6, Theme.PAGE_PAD, 8);
        seg = new SegmentedControl(this);
        seg.setItems(new String[]{"取号与推送", "音箱遥控"}, 0);
        seg.setOnSelect(new SegmentedControl.OnSelect() {
            @Override
            public void onSelect(int index) {
                switchTab(index == 1);
            }
        });
        segWrap.addView(seg);
        root.addView(segWrap);

        FrameLayout body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        buildCredentialPage();
        buildRemotePage();
        body.addView(page1, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        body.addView(remotePanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        remotePanel.setVisibility(View.GONE);

        setContentView(root);

        netConfigRow.value(portValueText());

        // 打开后自动扫描一次局域网音箱
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isFinishing()) startScan(false, null);
            }
        }, 450);
    }

    private void buildCredentialPage() {
        page1 = new SettingsPage(this, "");
        page1.toolbar().setVisibility(View.GONE);

        // ---- 豆包 Cookie 分组 ----
        SettingsSection dbSec = page1.section("豆包 Cookie（对话与语音共用）");
        cookieStatusRow = dbSec.row(IconDraw.KEY, "当前 Cookie", "未设置 · 点击手动粘贴或编辑", true);
        cookieStatusRow.iconColor(Theme.ACCENT);
        Ui.clickable(cookieStatusRow, new Runnable() {
            @Override
            public void run() {
                openCookieEditor();
            }
        });

        SettingsRow loginRow = dbSec.row(IconDraw.WAVE, "WebView 登录抓取", "在官方页面登录后自动提取并推送", true);
        loginRow.iconColor(Theme.ACCENT);
        Ui.clickable(loginRow, new Runnable() {
            @Override
            public void run() {
                startActivityForResult(new Intent(MainActivity.this, LoginCaptureActivity.class)
                        .putExtra(LoginCaptureActivity.EXTRA_KIND, LoginCaptureActivity.KIND_DOUBAO), REQ_CAPTURE);
            }
        });

        SettingsRow copyRow = dbSec.row(IconDraw.TEXT, "复制 Cookie", "复制到剪贴板，去音箱或网页手动粘贴", true);
        copyRow.iconColor(Theme.GREEN);
        Ui.clickable(copyRow, new Runnable() {
            @Override
            public void run() {
                copyCookie();
            }
        });

        SettingsRow pasteRow = dbSec.row(IconDraw.PLUS, "从剪贴板粘贴", "读取剪贴板中的 Cookie 或 cURL 文本填入", true);
        pasteRow.iconColor(Theme.PURPLE);
        Ui.clickable(pasteRow, new Runnable() {
            @Override
            public void run() {
                pasteFromClipboard("doubao");
            }
        });

        SettingsRow clearDbRow = dbSec.row(IconDraw.TRASH, "清空 Cookie", null, false);
        clearDbRow.iconColor(Theme.RED);
        Ui.clickable(clearDbRow, new Runnable() {
            @Override
            public void run() {
                currentCookie = "";
                refreshCredentialRows();
            }
        });

        // ---- DeepSeek Token 分组 ----
        SettingsSection dsSec = page1.section("DeepSeek Token（可选）");
        tokenStatusRow = dsSec.row(IconDraw.KEY, "当前 Token", "未设置 · 点击手动输入", true);
        tokenStatusRow.iconColor(Theme.ACCENT);
        Ui.clickable(tokenStatusRow, new Runnable() {
            @Override
            public void run() {
                openTokenEditor();
            }
        });

        SettingsRow dsLogin = dsSec.row(IconDraw.WAVE, "WebView 登录抓 Token", "登录 chat.deepseek.com 后自动提取 userToken", true);
        dsLogin.iconColor(Theme.ACCENT);
        Ui.clickable(dsLogin, new Runnable() {
            @Override
            public void run() {
                startActivityForResult(new Intent(MainActivity.this, LoginCaptureActivity.class)
                        .putExtra(LoginCaptureActivity.EXTRA_KIND, LoginCaptureActivity.KIND_DEEPSEEK), REQ_CAPTURE);
            }
        });

        SettingsRow dsCopy = dsSec.row(IconDraw.TEXT, "复制 Token", "复制到剪贴板手动使用", true);
        dsCopy.iconColor(Theme.GREEN);
        Ui.clickable(dsCopy, new Runnable() {
            @Override
            public void run() {
                copyToken();
            }
        });

        SettingsRow dsPaste = dsSec.row(IconDraw.PLUS, "从剪贴板粘贴 Token", null, true);
        dsPaste.iconColor(Theme.PURPLE);
        Ui.clickable(dsPaste, new Runnable() {
            @Override
            public void run() {
                pasteFromClipboard("deepseek");
            }
        });

        dsSec.switchRow(IconDraw.BOLT, "推送 Token 时切为 DeepSeek", "开启后同时把音箱大模型切到 DeepSeek 网页版", true,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        applyProviderEnabled = checked;
                    }
                });

        // ---- 局域网音箱分组 ----
        SettingsSection lanSec = page1.section("局域网音箱");
        scanRow = lanSec.row(IconDraw.WIFI, "扫描局域网音箱", "准备扫描…", true);
        scanRow.iconColor(Theme.GREEN);
        Ui.clickable(scanRow, new Runnable() {
            @Override
            public void run() {
                startScan(false, null);
            }
        });

        netConfigRow = lanSec.row(IconDraw.GEAR, "后台端口与密码", null, true);
        netConfigRow.value(portValueText());
        netConfigRow.iconColor(Theme.TEXT_DIM);
        Ui.clickable(netConfigRow, new Runnable() {
            @Override
            public void run() {
                openNetConfigDialog();
            }
        });

        SettingsRow manualRow = lanSec.row(IconDraw.PLUS, "手动添加音箱 IP", "自动发现失败时按 IP:端口 直连添加", true);
        manualRow.iconColor(Theme.ACCENT);
        Ui.clickable(manualRow, new Runnable() {
            @Override
            public void run() {
                openAddManualDialog();
            }
        });

        lanSec.switchRow(IconDraw.BOLT, "抓到凭据自动推送", "自动推送给下方开关打开的音箱", true,
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        autoPushEnabled = checked;
                    }
                });

        // ---- 音箱列表分组 ----
        speakerSec = page1.section("目标音箱（可多选）");
        renderDevices();

        page1.primaryButton("一键推送到选中音箱", new Runnable() {
            @Override
            public void run() {
                pushCredentials(null, false);
            }
        });
        page1.ghostButton("全选 / 取消全选目标音箱", new Runnable() {
            @Override
            public void run() {
                boolean all = true;
                for (LanSpeaker sp : speakers.values()) if (!sp.selected) all = false;
                boolean next = !all;
                for (LanSpeaker sp : speakers.values()) sp.selected = next;
                renderDevices();
            }
        });
        page1.note("若自动发现未生效：点上方「复制 Cookie」，再到「音箱遥控」页的后台网页里手动粘贴保存，或在音箱本机设置页粘贴。");
    }

    private void buildRemotePage() {
        // 遥控器页：上方苹果风控制卡 + 下方圆角卡片内嵌音箱 WebUI WebView
        remotePanel = Ui.column(this);
        remotePanel.setBackgroundColor(Theme.BG);

        LinearLayout listWrap = Ui.column(this);
        Ui.pad(listWrap, Theme.PAGE_PAD, 0, Theme.PAGE_PAD, 0);
        SettingsSection ctrlSec = new SettingsSection(this);
        listWrap.addView(ctrlSec, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        remoteTargetRow = ctrlSec.row(IconDraw.SPEAKER, "当前遥控音箱", "选择一台音箱打开后台 WebUI", true);
        remoteTargetRow.iconColor(Theme.ACCENT);
        Ui.clickable(remoteTargetRow, new Runnable() {
            @Override
            public void run() {
                pickRemoteTargetDialog();
            }
        });

        SettingsRow fillRow = ctrlSec.row(IconDraw.CHECK, "把豆包 Cookie 填进后台保存", "直接写入下方网页的 Cookie 输入框并保存", true);
        fillRow.iconColor(Theme.GREEN);
        Ui.clickable(fillRow, new Runnable() {
            @Override
            public void run() {
                fillCookieIntoWebUi();
            }
        });

        SettingsRow reloadRow = ctrlSec.row(IconDraw.CLOCK, "刷新遥控网页", "重新加载当前音箱 WebUI", true);
        reloadRow.iconColor(Theme.TEXT_DIM);
        Ui.clickable(reloadRow, new Runnable() {
            @Override
            public void run() {
                if (remoteWeb != null) remoteWeb.reload();
            }
        });

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, Ui.dp(2), 0, Ui.dp(10));
        remotePanel.addView(listWrap, cardLp);

        FrameLayout webWrap = new FrameLayout(this);
        webWrap.setBackground(Ui.round(Theme.CARD, Theme.R_CARD));
        webWrap.setClipToOutline(true);
        remoteWeb = new WebView(this);
        WebView.setWebContentsDebuggingEnabled(true);
        WebSettings ws = remoteWeb.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(remoteWeb, true);
        remoteWeb.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
                } catch (Throwable ignored) {
                }
                return true;
            }
        });
        remoteWeb.setWebChromeClient(new WebChromeClient());
        webWrap.addView(remoteWeb, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout webOuter = new LinearLayout(this);
        webOuter.setOrientation(LinearLayout.VERTICAL);
        Ui.pad(webOuter, Theme.PAGE_PAD, 0, Theme.PAGE_PAD, Ui.dp(10));
        webOuter.addView(webWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        remotePanel.addView(webOuter, wl);
    }

    private void switchTab(boolean remote) {
        remoteTabVisible = remote;
        page1.setVisibility(remote ? View.GONE : View.VISIBLE);
        remotePanel.setVisibility(remote ? View.VISIBLE : View.GONE);
        if (remote) {
            ensureRemoteLoaded();
        }
    }

    // ---------------------------------------------------------------- 凭据编辑、复制与粘贴

    private void refreshCredentialRows() {
        if (currentCookie.isEmpty()) {
            cookieStatusRow.subtitle("未设置 · 点击手动粘贴或编辑");
            cookieStatusRow.value("");
        } else {
            boolean auth = CredentialParser.hasDoubaoAuthCookie(currentCookie);
            cookieStatusRow.subtitle("已填入 " + currentCookie.length() + " 字符"
                    + (auth ? "（含登录态）" : "（未含常见 sessionid）") + " · 点击编辑");
        }
        if (currentToken.isEmpty()) {
            tokenStatusRow.subtitle("未设置 · 点击手动输入");
        } else {
            tokenStatusRow.subtitle("已填入 · Token 长度 " + currentToken.length() + " · 点击编辑");
        }
    }

    private void openCookieEditor() {
        AppDialog.input(this, "豆包 Cookie", "支持 Cookie 原文、Cookie: 请求头或 Copy as cURL 整段文本",
                "粘贴 Cookie 或 cURL 文本", currentCookie,
                InputType.TYPE_CLASS_TEXT, 3, true, "填入",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        String c = CredentialParser.extractDoubaoCookie(text);
                        if (c.isEmpty()) {
                            Toast2.show(MainActivity.this, "没识别到 Cookie，请检查格式");
                            return false;
                        }
                        currentCookie = c;
                        refreshCredentialRows();
                        if (autoPushEnabled) pushCredentials("doubao", true);
                        return true;
                    }
                });
    }

    private void openTokenEditor() {
        AppDialog.input(this, "DeepSeek Token", "粘贴 userToken 或 localStorage.userToken 的 JSON 内容",
                "粘贴 Token", currentToken,
                InputType.TYPE_CLASS_TEXT, 2, true, "填入",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        String t = CredentialParser.parseDeepSeekToken(text);
                        if (t.isEmpty()) {
                            Toast2.show(MainActivity.this, "没识别到 Token");
                            return false;
                        }
                        currentToken = t;
                        refreshCredentialRows();
                        return true;
                    }
                });
    }

    private void copyCookie() {
        String c = CredentialParser.extractDoubaoCookie(currentCookie);
        if (c.isEmpty()) {
            Toast2.show(this, "Cookie 为空，请先抓取或粘贴");
            return;
        }
        copyToClipboard("豆包 Cookie", c);
    }

    private void copyToken() {
        String t = CredentialParser.parseDeepSeekToken(currentToken);
        if (t.isEmpty()) {
            Toast2.show(this, "Token 为空，请先抓取或粘贴");
            return;
        }
        copyToClipboard("DeepSeek Token", t);
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast2.show(this, "已复制" + label + "，可到音箱或后台网页粘贴");
        }
    }

    private String readClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return "";
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return "";
        CharSequence cs = clip.getItemAt(0).coerceToText(this);
        return cs == null ? "" : cs.toString();
    }

    private void pasteFromClipboard(String kind) {
        String raw = readClipboard();
        if (raw.trim().isEmpty()) {
            Toast2.show(this, "剪贴板是空的");
            return;
        }
        if ("deepseek".equals(kind)) {
            String t = CredentialParser.parseDeepSeekToken(raw);
            if (t.isEmpty()) {
                Toast2.show(this, "剪贴板里没识别到 Token");
                return;
            }
            currentToken = t;
            refreshCredentialRows();
            Toast2.show(this, "已粘贴 DeepSeek Token");
            if (autoPushEnabled) pushCredentials("deepseek", true);
        } else {
            String c = CredentialParser.extractDoubaoCookie(raw);
            if (c.isEmpty()) {
                Toast2.show(this, "剪贴板里没识别到 Cookie");
                return;
            }
            currentCookie = c;
            refreshCredentialRows();
            Toast2.show(this, "已粘贴豆包 Cookie");
            if (autoPushEnabled) pushCredentials("doubao", true);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE || resultCode != RESULT_OK || data == null) return;
        String kind = data.getStringExtra(LoginCaptureActivity.EXTRA_KIND);
        String cred = data.getStringExtra(LoginCaptureActivity.EXTRA_CREDENTIAL);
        if (cred == null || cred.isEmpty()) return;
        if (LoginCaptureActivity.KIND_DEEPSEEK.equals(kind)) {
            currentToken = CredentialParser.parseDeepSeekToken(cred);
            refreshCredentialRows();
            Toast2.show(this, "已抓到 DeepSeek Token");
            if (autoPushEnabled) pushCredentials("deepseek", true);
        } else {
            currentCookie = CredentialParser.extractDoubaoCookie(cred);
            refreshCredentialRows();
            Toast2.show(this, "已抓到豆包 Cookie");
            if (autoPushEnabled) pushCredentials("doubao", true);
        }
    }

    // ---------------------------------------------------------------- 扫描与推送

    private String portValueText() {
        int port = prefs.getInt("port", 8080);
        String pin = prefs.getString("pin", "");
        return port + " · " + (pin.isEmpty() ? "免密" : "已设密码");
    }

    private void openNetConfigDialog() {
        LinearLayout box = Ui.column(this);
        Ui.pad(box, 20, 4, 20, 0);
        final EditText portEt = dialogField(box, "端口（默认 8080）",
                String.valueOf(prefs.getInt("port", 8080)), InputType.TYPE_CLASS_NUMBER, false);
        final EditText pinEt = dialogField(box, "后台访问密码（免密留空）",
                prefs.getString("pin", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, false);
        AppDialog.panel(this, "后台端口与密码", box, "取消", null, "保存",
                new Runnable() {
                    @Override
                    public void run() {
                        int p = NetScanPlan.parsePort(portEt.getText().toString(), 8080);
                        String pin = pinEt.getText().toString().trim();
                        prefs.edit().putInt("port", p).putString("pin", pin).apply();
                        netConfigRow.value(portValueText());
                    }
                });
    }

    private EditText dialogField(LinearLayout parent, String hint, String value, int type, boolean multi) {
        final EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value);
        et.setTextSize(15);
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setSingleLine(!multi);
        et.setInputType(type);
        et.setBackground(Ui.roundStroke(Theme.CONTROL_BG, 12f, Theme.STROKE, 0.8f));
        Ui.pad(et, 12, 12, 12, 12);
        LinearLayout.LayoutParams lp = Ui.llp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(10);
        parent.addView(et, lp);
        return et;
    }

    private void openAddManualDialog() {
        AppDialog.input(this, "手动添加音箱", "输入音箱局域网 IP，例如 192.168.1.5 或 192.168.1.5:8080",
                "192.168.1.5", InputType.TYPE_CLASS_TEXT, 0, false, "添加",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        int defaultPort = prefs.getInt("port", 8080);
                        final String[] hp = NetScanPlan.parseManualEndpoint(text, defaultPort);
                        if (hp == null) {
                            Toast2.show(MainActivity.this, "IP 格式不正确");
                            return false;
                        }
                        addSpeakerByProbe(hp[0], Integer.parseInt(hp[1]));
                        return true;
                    }
                });
    }

    private void addSpeakerByProbe(final String host, final int port) {
        scanRow.subtitle("正在验证 " + host + ":" + port + " …");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final LanClient.ProbeResult r = LanClient.probe(host, port, 2500);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (r.found) {
                            addSpeakerToModel(new LanSpeaker(host, port, r.model, r.authRequired));
                            renderDevices();
                            scanRow.subtitle("已添加 " + host + ":" + port);
                        } else {
                            Toast2.show(MainActivity.this, host + ":" + port + " 未识别到音箱后台");
                        }
                    }
                });
            }
        });
    }

    private void addSpeakerToModel(LanSpeaker sp) {
        LanSpeaker old = speakers.get(sp.key());
        if (old != null) {
            sp.selected = old.selected;
            sp.status = old.status;
        }
        speakers.put(sp.key(), sp);
    }

    private void startScan(final boolean pushWhenDone, final String kindAfter) {
        if (scanner != null) scanner.cancel();
        final int port = prefs.getInt("port", 8080);
        pushAfterScan = pushWhenDone;
        autoPushKindAfterScan = kindAfter;
        scanRow.subtitle("正在扫描局域网（端口 " + port + "）…");

        scanner = new SpeakerScanner(this);
        scanner.start(port, new SpeakerScanner.Callback() {
            @Override
            public void onProgress(String text) {
                scanRow.subtitle(text);
            }

            @Override
            public void onFound(LanSpeaker speaker) {
                if (!speakers.containsKey(speaker.key())) {
                    addSpeakerToModel(speaker);
                    renderDevices();
                }
            }

            @Override
            public void onFinished(int totalFound) {
                scanRow.subtitle(speakers.isEmpty()
                        ? "未扫到音箱：点这里重扫，或手动添加 IP"
                        : ("共发现 " + speakers.size() + " 台音箱，已自动勾选"));
                boolean doPush = pushAfterScan;
                String k = autoPushKindAfterScan;
                pushAfterScan = false;
                autoPushKindAfterScan = null;
                if (doPush) pushCredentials(k, true);
            }
        });
    }

    private void renderDevices() {
        speakerSec.clearRows();
        speakerRows.clear();
        if (speakers.isEmpty()) {
            SettingsRow empty = speakerSec.row(IconDraw.INFO, "尚未发现音箱", "扫描后会显示在这里，默认自动勾选", false);
            speakerRows.put("__empty__", empty);
            return;
        }
        for (final LanSpeaker sp : speakers.values()) {
            SettingsRow r = speakerSec.switchRow(IconDraw.SPEAKER, sp.title(), speakerSub(sp), sp.selected,
                    new IOSSwitch.OnCheckedChange() {
                        @Override
                        public void onChanged(boolean checked) {
                            sp.selected = checked;
                        }
                    });
            r.iconColor(sp.status.startsWith("✅") ? Theme.GREEN : Theme.ACCENT);
            speakerRows.put(sp.key(), r);
        }
    }

    private String speakerSub(LanSpeaker sp) {
        if (sp.status != null && !sp.status.isEmpty()) return sp.status;
        return sp.authLabel();
    }

    private void refreshSpeakerStatusRows() {
        for (Map.Entry<String, LanSpeaker> e : speakers.entrySet()) {
            LanSpeaker sp = e.getValue();
            SettingsRow r = speakerRows.get(e.getKey());
            if (r != null) {
                r.subtitle(speakerSub(sp));
                r.iconColor(sp.status.startsWith("✅") ? Theme.GREEN
                        : (sp.status.startsWith("⚠") ? Theme.RED : Theme.ACCENT));
            }
        }
    }

    private void pushCredentials(String kindFilter, boolean autoTriggered) {
        if (pushing) return;
        List<LanSpeaker> targets = new ArrayList<>();
        for (LanSpeaker sp : speakers.values()) {
            if (sp.selected) targets.add(sp);
        }
        if (targets.isEmpty()) {
            if (autoTriggered) {
                Toast2.show(this, "凭据已就绪，正在自动扫描音箱后填入…");
                startScan(true, kindFilter);
            } else {
                Toast2.show(this, "请先扫描或添加至少一台音箱");
            }
            return;
        }

        final String cookie = kindFilter == null || "doubao".equals(kindFilter)
                ? CredentialParser.extractDoubaoCookie(currentCookie) : "";
        final String token = kindFilter == null || "deepseek".equals(kindFilter)
                ? CredentialParser.parseDeepSeekToken(currentToken) : "";
        if (cookie.isEmpty() && token.isEmpty()) {
            if (!autoTriggered) Toast2.show(this, "还没有可推送的 Cookie 或 Token");
            return;
        }

        final String pin = prefs.getString("pin", "");
        final boolean applyProvider = applyProviderEnabled;
        pushing = true;
        scanRow.subtitle("正在向 " + targets.size() + " 台音箱推送凭据…");

        bg.execute(new Runnable() {
            @Override
            public void run() {
                for (final LanSpeaker sp : targets) {
                    final StringBuilder sb = new StringBuilder();
                    boolean allOk = true;
                    if (!cookie.isEmpty()) {
                        LanClient.PushResult r = LanClient.pushDoubao(sp.host, sp.port, pin, cookie, 8000);
                        if (!r.ok) allOk = false;
                        sb.append("豆包：").append(r.message);
                    }
                    if (!token.isEmpty()) {
                        LanClient.PushResult r = LanClient.pushDeepSeek(sp.host, sp.port, pin, token, applyProvider, 8000);
                        if (!r.ok) allOk = false;
                        if (sb.length() > 0) sb.append("  |  ");
                        sb.append("DeepSeek：").append(r.message);
                    }
                    sp.status = (allOk ? "✅ " : "⚠ ") + sb.toString();
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        pushing = false;
                        scanRow.subtitle(speakers.isEmpty() ? "" : ("共发现 " + speakers.size() + " 台音箱 · 最近推送已完成"));
                        refreshSpeakerStatusRows();
                        Toast2.show(MainActivity.this, "推送完成");
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 音箱遥控 WebUI

    private String pickRemoteUrl() {
        for (LanSpeaker sp : speakers.values()) {
            if (sp.selected) return "http://" + sp.host + ":" + sp.port + "/";
        }
        if (!speakers.isEmpty()) {
            LanSpeaker sp = speakers.values().iterator().next();
            return "http://" + sp.host + ":" + sp.port + "/";
        }
        return null;
    }

    private void ensureRemoteLoaded() {
        String url = pickRemoteUrl();
        if (url == null) {
            remoteTargetRow.subtitle("尚未选择音箱 · 点击这里手动输入音箱 IP");
            return;
        }
        updateRemoteTargetRow(url);
        if (!url.equals(remoteLoadedUrl)) {
            remoteLoadedUrl = url;
            remoteWeb.loadUrl(url);
        } else {
            remoteWeb.reload();
        }
    }

    private void updateRemoteTargetRow(String url) {
        remoteTargetRow.subtitle(url + " · 若设密码请在网页内登录");
    }

    private void pickRemoteTargetDialog() {
        final List<LanSpeaker> list = new ArrayList<>(speakers.values());
        List<String> labels = new ArrayList<>();
        for (LanSpeaker sp : list) labels.add(sp.title() + "（" + sp.authLabel() + "）");
        labels.add("手动输入音箱 IP:端口…");
        AppDialog.pick(this, "选择音箱打开 WebUI", labels, 0, new AppDialog.OnPick() {
            @Override
            public void onPick(int index) {
                if (index < list.size()) {
                    LanSpeaker sp = list.get(index);
                    String url = "http://" + sp.host + ":" + sp.port + "/";
                    remoteLoadedUrl = url;
                    updateRemoteTargetRow(url);
                    remoteWeb.loadUrl(url);
                } else {
                    openManualRemoteDialog();
                }
            }
        });
    }

    private void openManualRemoteDialog() {
        AppDialog.input(this, "手动遥控地址", "输入音箱 IP 或 IP:端口",
                "192.168.1.5:8080", InputType.TYPE_CLASS_TEXT, 0, false, "打开",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        String[] hp = NetScanPlan.parseManualEndpoint(text, prefs.getInt("port", 8080));
                        if (hp == null) {
                            Toast2.show(MainActivity.this, "IP 格式不正确");
                            return false;
                        }
                        String url = "http://" + hp[0] + ":" + hp[1] + "/";
                        remoteLoadedUrl = url;
                        updateRemoteTargetRow(url);
                        remoteWeb.loadUrl(url);
                        return true;
                    }
                });
    }

    private void fillCookieIntoWebUi() {
        String cookie = CredentialParser.extractDoubaoCookie(currentCookie);
        if (cookie.isEmpty()) {
            Toast2.show(this, "请先抓取或粘贴豆包 Cookie");
            return;
        }
        if (remoteLoadedUrl.isEmpty()) ensureRemoteLoaded();
        String js = "(function(){var el=document.getElementById('db-cookie-input');"
                + "var btn=document.getElementById('btn-db-cookie-save');"
                + "if(!el||!btn)return 'no-input';"
                + "el.value=" + JSONObject.quote(cookie) + ";"
                + "el.dispatchEvent(new Event('input'));"
                + "btn.click();return 'clicked';})()";
        remoteWeb.evaluateJavascript(js, new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                Toast2.show(MainActivity.this,
                        "\"clicked\"".equals(value) ? "已填入 WebUI 并点击保存，请查看下方网页提示"
                                : "网页还在加载中，请稍等页面打开后再点");
            }
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("curCookie", currentCookie);
        out.putString("curToken", currentToken);
    }

    @Override
    protected void onRestoreInstanceState(Bundle savedInstanceState) {
        super.onRestoreInstanceState(savedInstanceState);
        currentCookie = savedInstanceState.getString("curCookie", "");
        currentToken = savedInstanceState.getString("curToken", "");
        refreshCredentialRows();
    }

    @Override
    protected void onDestroy() {
        if (scanner != null) scanner.cancel();
        ui.removeCallbacksAndMessages(null);
        bg.shutdownNow();
        if (remoteWeb != null) {
            try {
                ViewGroup p = (ViewGroup) remoteWeb.getParent();
                if (p != null) p.removeView(remoteWeb);
                remoteWeb.destroy();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (remoteTabVisible) {
            if (remoteWeb != null && remoteWeb.canGoBack()) {
                remoteWeb.goBack();
                return;
            }
            seg.setSelected(0, true);
            return;
        }
        super.onBackPressed();
    }

}
