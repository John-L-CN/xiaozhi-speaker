package com.tangbao.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;

import com.tangbao.remote.ui.kit.AppDialog;
import com.tangbao.remote.ui.kit.IconDraw;
import com.tangbao.remote.ui.kit.IOSSwitch;
import com.tangbao.remote.ui.kit.SettingsPage;
import com.tangbao.remote.ui.kit.SettingsRow;
import com.tangbao.remote.ui.kit.SettingsSection;
import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;
import com.tangbao.remote.ui.kit.Ui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Cookie / Token 抓取与推送工具页（作为遥控器的凭据子工具，不占主界面）。 */
public class CredentialsActivity extends Activity {

    private static final int REQ_CAPTURE = 0x4101;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Map<String, LanSpeaker> pushSpeakers = new LinkedHashMap<String, LanSpeaker>();
    private final Map<String, SettingsRow> pushRows = new LinkedHashMap<String, SettingsRow>();
    private SpeakerScanner scanner;

    private SettingsRow cookieStatusRow;
    private SettingsRow tokenStatusRow;
    private SettingsSection speakerSec;
    private boolean autoPush = true;
    private boolean applyProvider = true;
    private boolean pushing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        autoPush = RemoteSession.prefs(this).getBoolean("cred_auto_push", true);
        applyProvider = RemoteSession.prefs(this).getBoolean("cred_apply_provider", true);

        SettingsPage p = new SettingsPage(this, "Cookie 与 Token");
        setContentView(p);

        // 默认带上当前绑定的音箱，推送立即可用
        if (RemoteSession.hasTarget(this)) {
            String h = RemoteSession.targetHost(this);
            int port = RemoteSession.targetPort(this);
            LanSpeaker sp = new LanSpeaker(h, port, RemoteSession.prefs(this).getString("target_model", ""), !RemoteSession.targetPin(this).isEmpty());
            sp.selected = true;
            pushSpeakers.put(sp.key(), sp);
        }

        SettingsSection dbSec = p.section("豆包 Cookie（对话与语音共用）");
        cookieStatusRow = dbSec.row(IconDraw.KEY, "当前 Cookie", null, true);
        cookieStatusRow.iconColor(Theme.ACCENT);
        Ui.clickable(cookieStatusRow, new Runnable() {
            @Override
            public void run() {
                openCookieEditor();
            }
        });
        SettingsRow loginRow = dbSec.row(IconDraw.WAVE, "WebView 登录抓取", "WebView 打开豆包登录页，成功自动填入并推送", true);
        loginRow.iconColor(Theme.ACCENT);
        Ui.clickable(loginRow, new Runnable() {
            @Override
            public void run() {
                startActivityForResult(new Intent(CredentialsActivity.this, LoginCaptureActivity.class)
                        .putExtra(LoginCaptureActivity.EXTRA_KIND, LoginCaptureActivity.KIND_DOUBAO), REQ_CAPTURE);
            }
        });
        SettingsRow copyRow = dbSec.row(IconDraw.TEXT, "复制 Cookie", "复制到剪贴板手动粘贴", true);
        copyRow.iconColor(Theme.GREEN);
        Ui.clickable(copyRow, new Runnable() {
            @Override
            public void run() {
                copyCookie();
            }
        });
        SettingsRow pasteRow = dbSec.row(IconDraw.PLUS, "从剪贴板粘贴", "自动解析 Cookie 或 cURL 文本", true);
        pasteRow.iconColor(Theme.PURPLE);
        Ui.clickable(pasteRow, new Runnable() {
            @Override
            public void run() {
                pasteClipboard("doubao");
            }
        });
        SettingsRow clearRow = dbSec.row(IconDraw.TRASH, "清空豆包 Cookie", "只清本机保存的 Cookie，保留 WebView 登录页会话", false);
        clearRow.iconColor(Theme.RED);
        Ui.clickable(clearRow, new Runnable() {
            @Override
            public void run() {
                RemoteSession.setCapturedCookie(CredentialsActivity.this, "");
                refreshStatus();
                Toast2.show(CredentialsActivity.this, "已清空本机保存的豆包 Cookie");
            }
        });

        SettingsSection dsSec = p.section("DeepSeek Token（可选）");
        tokenStatusRow = dsSec.row(IconDraw.KEY, "当前 Token", null, true);
        tokenStatusRow.iconColor(Theme.ACCENT);
        Ui.clickable(tokenStatusRow, new Runnable() {
            @Override
            public void run() {
                openTokenEditor();
            }
        });
        SettingsRow dsLogin = dsSec.row(IconDraw.WAVE, "WebView 登录抓 Token", "登录 chat.deepseek.com 自动提取 userToken", true);
        dsLogin.iconColor(Theme.ACCENT);
        Ui.clickable(dsLogin, new Runnable() {
            @Override
            public void run() {
                startActivityForResult(new Intent(CredentialsActivity.this, LoginCaptureActivity.class)
                        .putExtra(LoginCaptureActivity.EXTRA_KIND, LoginCaptureActivity.KIND_DEEPSEEK), REQ_CAPTURE);
            }
        });
        SettingsRow dsCopy = dsSec.row(IconDraw.TEXT, "复制 Token", null, true);
        dsCopy.iconColor(Theme.GREEN);
        Ui.clickable(dsCopy, new Runnable() {
            @Override
            public void run() {
                copyToken();
            }
        });
        SettingsRow dsPaste = dsSec.row(IconDraw.PLUS, "从剪贴板粘贴 Token", null, true);
        Ui.clickable(dsPaste, new Runnable() {
            @Override
            public void run() {
                pasteClipboard("deepseek");
            }
        });
        SettingsRow dsClear = dsSec.row(IconDraw.TRASH, "清空 DeepSeek Token", "只清本机保存的 Token，保留 WebView 登录页会话", false);
        dsClear.iconColor(Theme.RED);
        Ui.clickable(dsClear, new Runnable() {
            @Override
            public void run() {
                RemoteSession.setCapturedToken(CredentialsActivity.this, "");
                refreshStatus();
                Toast2.show(CredentialsActivity.this, "已清空本机保存的 DeepSeek Token");
            }
        });
        dsSec.switchRow(IconDraw.BOLT, "推送 Token 时切为 DeepSeek 网页版", null, applyProvider, new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                applyProvider = checked;
                RemoteSession.prefs(CredentialsActivity.this).edit()
                        .putBoolean("cred_apply_provider", checked).apply();
            }
        });

        SettingsSection netSec = p.section("推送目标与选项");
        SettingsRow scanRow = netSec.row(IconDraw.WIFI, "扫描局域网音箱加入多选", "默认已选中当前遥控器绑定的音箱", true);
        scanRow.setTag("scan");
        Ui.clickable(scanRow, new Runnable() {
            @Override
            public void run() {
                startScan();
            }
        });
        SettingsRow manualAdd = netSec.row(IconDraw.PLUS, "手动添加音箱 IP", null, true);
        Ui.clickable(manualAdd, new Runnable() {
            @Override
            public void run() {
                AppDialog.input(CredentialsActivity.this, "添加音箱 IP", "如 192.168.1.5 或 192.168.1.5:8080",
                        "192.168.1.5", InputType.TYPE_CLASS_TEXT, 0, false, "添加",
                        new AppDialog.OnSubmit() {
                            @Override
                            public boolean onSubmit(String text) {
                                String[] hp = NetScanPlan.parseManualEndpoint(text, 8080);
                                if (hp == null) return false;
                                probeManual(hp[0], Integer.parseInt(hp[1]));
                                return true;
                            }
                        });
            }
        });
        netSec.switchRow(IconDraw.BOLT, "抓到凭据后自动推送", "推送给下方开关打开的音箱", autoPush, new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                autoPush = checked;
                RemoteSession.prefs(CredentialsActivity.this).edit()
                        .putBoolean("cred_auto_push", checked).apply();
            }
        });

        speakerSec = p.section("推送目标音箱（可多选）");
        renderSpeakers();
        p.primaryButton("一键推送到选中音箱", new Runnable() {
            @Override
            public void run() {
                pushCredentials(null, false);
            }
        });
        p.note("如果音箱开了 Web 后台密码，密码统一在「遥控器 → 设置 → 后台密码」里维护；默认免密音箱直接推。");
        refreshStatus();
    }

    private String scanRowText = "扫描局域网音箱加入多选";

    private void refreshStatus() {
        String cookie = RemoteSession.getCapturedCookie(this);
        String token = RemoteSession.getCapturedToken(this);
        cookieStatusRow.subtitle(cookie.isEmpty() ? "未设置 · 点击手动粘贴或编辑"
                : ("已保存 · " + cookie.length() + " 字符（" + (CredentialParser.hasDoubaoAuthCookie(cookie) ? "含登录态" : "待确认") + "）"));
        tokenStatusRow.subtitle(token.isEmpty() ? "未设置 · 点击手动输入"
                : ("已保存 · Token 长度 " + token.length()));
    }

    private void openCookieEditor() {
        AppDialog.input(this, "豆包 Cookie", "支持 Cookie 原文、请求头或 Copy as cURL",
                "粘贴 Cookie", RemoteSession.getCapturedCookie(this), InputType.TYPE_CLASS_TEXT, 3, true, "填入",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        String c = CredentialParser.extractDoubaoCookie(text);
                        if (c.isEmpty()) return false;
                        RemoteSession.setCapturedCookie(CredentialsActivity.this, c);
                        refreshStatus();
                        if (autoPush) pushCredentials("doubao", true);
                        return true;
                    }
                });
    }

    private void openTokenEditor() {
        AppDialog.input(this, "DeepSeek Token", "粘贴 userToken 或 localStorage.userToken JSON",
                "粘贴 Token", RemoteSession.getCapturedToken(this), InputType.TYPE_CLASS_TEXT, 2, true, "填入",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        String t = CredentialParser.parseDeepSeekToken(text);
                        if (t.isEmpty()) return false;
                        RemoteSession.setCapturedToken(CredentialsActivity.this, t);
                        refreshStatus();
                        if (autoPush) pushCredentials("deepseek", true);
                        return true;
                    }
                });
    }

    private void copyCookie() {
        String c = CredentialParser.extractDoubaoCookie(RemoteSession.getCapturedCookie(this));
        if (c.isEmpty()) { Toast2.show(this, "Cookie 为空"); return; }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("豆包 Cookie", c));
        Toast2.show(this, "已复制豆包 Cookie");
    }

    private void copyToken() {
        String t = CredentialParser.parseDeepSeekToken(RemoteSession.getCapturedToken(this));
        if (t.isEmpty()) { Toast2.show(this, "Token 为空"); return; }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("DeepSeek Token", t));
        Toast2.show(this, "已复制 DeepSeek Token");
    }

    private void pasteClipboard(String kind) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        String raw = "";
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            raw = cs == null ? "" : cs.toString();
        }
        if (raw.isEmpty()) { Toast2.show(this, "剪贴板是空的"); return; }
        if ("deepseek".equals(kind)) {
            String t = CredentialParser.parseDeepSeekToken(raw);
            if (t.isEmpty()) { Toast2.show(this, "剪贴板里没识别到 Token"); return; }
            RemoteSession.setCapturedToken(this, t);
            refreshStatus();
            if (autoPush) pushCredentials("deepseek", true);
        } else {
            String c = CredentialParser.extractDoubaoCookie(raw);
            if (c.isEmpty()) { Toast2.show(this, "剪贴板里没识别到 Cookie"); return; }
            RemoteSession.setCapturedCookie(this, c);
            refreshStatus();
            if (autoPush) pushCredentials("doubao", true);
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
            RemoteSession.setCapturedToken(this, CredentialParser.parseDeepSeekToken(cred));
            refreshStatus();
            Toast2.show(this, "已抓到 DeepSeek Token");
            if (autoPush) pushCredentials("deepseek", true);
        } else {
            RemoteSession.setCapturedCookie(this, CredentialParser.extractDoubaoCookie(cred));
            refreshStatus();
            Toast2.show(this, "已抓到豆包 Cookie");
            if (autoPush) pushCredentials("doubao", true);
        }
    }

    private void probeManual(final String host, final int port) {
        Toast2.show(this, "正在验证 " + host + ":" + port + "…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                LanClient.ProbeResult r = LanClient.probe(host, port, 2500);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (r.found) {
                            LanSpeaker sp = new LanSpeaker(host, port, r.model, r.authRequired);
                            pushSpeakers.put(sp.key(), sp);
                            renderSpeakers();
                        } else {
                            Toast2.show(CredentialsActivity.this, "未识别到该地址的音箱后台");
                        }
                    }
                });
            }
        });
    }

    private void startScan() {
        if (scanner != null) scanner.cancel();
        scanRowText = "正在扫描局域网音箱…";
        Toast2.show(this, "开始扫描局域网音箱");
        scanner = new SpeakerScanner(this);
        scanner.start(8080, new SpeakerScanner.Callback() {
            @Override
            public void onProgress(String text) {
            }

            @Override
            public void onFound(LanSpeaker speaker) {
                if (!pushSpeakers.containsKey(speaker.key())) {
                    speaker.selected = false;
                    pushSpeakers.put(speaker.key(), speaker);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            renderSpeakers();
                        }
                    });
                }
            }

            @Override
            public void onFinished(int totalFound) {
                // 扫描只更新列表，由用户选择目标。
            }
        });
    }

    private void renderSpeakers() {
        if (speakerSec == null) return;
        speakerSec.clearRows();
        pushRows.clear();
        if (pushSpeakers.isEmpty()) {
            pushRows.put("__empty", speakerSec.row(IconDraw.INFO, "暂无目标音箱", "点上方扫描或手动添加", false));
            return;
        }
        for (final LanSpeaker sp : pushSpeakers.values()) {
            String sub = sp.status.isEmpty() ? sp.authLabel() : sp.status;
            SettingsRow r = speakerSec.switchRow(IconDraw.SPEAKER, sp.title(), sub, sp.selected, new IOSSwitch.OnCheckedChange() {
                @Override
                public void onChanged(boolean checked) {
                    sp.selected = checked;
                }
            });
            pushRows.put(sp.key(), r);
        }
    }

    private void pushCredentials(String kindFilter, boolean autoTriggered) {
        if (pushing) return;
        List<LanSpeaker> targets = new ArrayList<>();
        for (LanSpeaker sp : pushSpeakers.values()) if (sp.selected) targets.add(sp);
        if (targets.isEmpty()) {
            Toast2.show(this, "请先勾选至少一台目标音箱");
            return;
        }
        final String cookie = kindFilter == null || "doubao".equals(kindFilter)
                ? CredentialParser.extractDoubaoCookie(RemoteSession.getCapturedCookie(this)) : "";
        final String token = kindFilter == null || "deepseek".equals(kindFilter)
                ? CredentialParser.parseDeepSeekToken(RemoteSession.getCapturedToken(this)) : "";
        if (cookie.isEmpty() && token.isEmpty()) {
            if (!autoTriggered) Toast2.show(this, "还没有可推送的 Cookie 或 Token");
            return;
        }
        pushing = true;
        Toast2.show(this, "正在推送给 " + targets.size() + " 台音箱…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String pin = RemoteSession.targetPin(CredentialsActivity.this);
                for (LanSpeaker sp : targets) {
                    StringBuilder sb = new StringBuilder();
                    boolean ok = true;
                    if (!cookie.isEmpty()) {
                        LanClient.PushResult r = LanClient.pushDoubao(sp.host, sp.port, pin, cookie, 8000);
                        if (!r.ok) ok = false;
                        sb.append("豆包：").append(r.message);
                    }
                    if (!token.isEmpty()) {
                        LanClient.PushResult r = LanClient.pushDeepSeek(sp.host, sp.port, pin, token, applyProvider, 8000);
                        if (!r.ok) ok = false;
                        if (sb.length() > 0) sb.append(" | ");
                        sb.append("DeepSeek：").append(r.message);
                    }
                    sp.status = (ok ? "✅ " : "⚠ ") + sb.toString();
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        pushing = false;
                        renderSpeakers();
                        Toast2.show(CredentialsActivity.this, "推送完成");
                    }
                });
            }
        });
    }

    @Override
    protected void onDestroy() {
        if (scanner != null) scanner.cancel();
        bg.shutdownNow();
        super.onDestroy();
    }
}
