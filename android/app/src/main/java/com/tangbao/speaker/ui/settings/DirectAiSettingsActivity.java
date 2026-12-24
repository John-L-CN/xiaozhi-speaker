package com.tangbao.speaker.ui.settings;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.SpeakerService;
import com.tangbao.speaker.ui.kit.AppDialog;
import com.tangbao.speaker.ui.kit.IOSSlider;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SegmentedControl;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.update.UpdatePolicy;
import com.tangbao.speaker.util.Perms;
import com.tangbao.speaker.util.WebViewSupport;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 直连 AI 模式设置页（面向普通用户精简设计）：
 * - 第 1 步 · 选择 AI 大模型（默认逆向豆包网页，第二选项为逆向 DeepSeek 网页，也可选官方 API）；
 * - 第 2 步 · 语音播报（默认豆包语音，支持扫码登录 / 粘贴 Cookie / 选声 / 试听）；
 * - 常用功能：长期记忆（含查看与管理弹窗）、联网搜索、AI 拍照、打断与追问；
 * - 高级设置（默认折叠）：语音识别方式、播报声音来源、接口地址、思考深度、人设、视觉模型、自定义搜索源。
 */
public class DirectAiSettingsActivity extends Activity {

    private static final int REQ_CAMERA = 0x5850;
    private static final int REQ_DEEPSEEK_LOGIN = 0x5851;
    private static final int REQ_DOUBAO_WEB_LOGIN = 0x5852;
    private static final int REQ_WEB_UPDATE = 0x5853;
    private int pendingLogin;

    private static final String[] PROVIDER_IDS = {
            "doubao_web", "deepseek_web", "deepseek", "qwen", "siliconflow", "ark", "tokenrhythm", "openai", "custom"
    };
    private static final String[] PROVIDER_LABELS = {
            "豆包网页版（逆向 · 默认，与语音共用登录）",
            "DeepSeek 网页版（逆向 · 一键登录自动获取）",
            "DeepSeek 官方 API",
            "通义千问（阿里云）",
            "硅基流动（SiliconFlow）",
            "火山方舟（字节跳动）",
            "基元律动（TokenRhythm）",
            "OpenAI",
            "其他 / 自定义地址"
    };
    private static final String[] PROVIDER_ENDPOINTS = {
            "",
            "",
            "https://api.deepseek.com/v1",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://api.siliconflow.cn/v1",
            "https://ark.cn-beijing.volces.com/api/v3",
            "https://tokenrhythm.studio/v1",
            "https://api.openai.com/v1",
            ""
    };
    private static final String[] PROVIDER_MODELS = {
            "doubao-fast",
            "deepseek-web",
            "deepseek-chat",
            "qwen-plus",
            "Qwen/Qwen2.5-7B-Instruct",
            "",
            "gpt-4o-mini",
            "gpt-4o-mini",
            ""
    };

    private static final String[] EFFORT_IDS = {
            "default", "none", "low", "medium", "high"
    };
    private static final String[] EFFORT_LABELS = {
            "模型默认（不传参数，按模型自带设置）",
            "关闭思考（默认 · 回复最快，推荐语音）",
            "轻度思考（low）",
            "中等思考（medium）",
            "深度思考（high）"
    };

    private static final String[] SEARCH_MODE_IDS = {"auto", "native", "tool"};
    private static final String[] SEARCH_MODE_LABELS = {
            "自动选择（逆向豆包/DeepSeek 与通义用自带联网，其余用内置搜索）",
            "仅使用模型自带联网",
            "仅使用内置搜索工具"
    };

    private static final String[] SEARCH_PROV_IDS = {"builtin", "bocha", "tavily", "searxng"};
    private static final String[] SEARCH_PROV_LABELS = {
            "内置免配置（推荐）",
            "博查搜索（Bocha）",
            "Tavily 搜索",
            "自建 SearXNG"
    };

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Map<String, Runnable> pendingWrites = new HashMap<>();

    private BroadcastReceiver evReceiver;

    // Step 1: LLM
    private SettingsRow providerRow;
    private SettingsRow dsLoginRow;
    private EditText llmApiKeyEdit;
    private EditText llmModelEdit;
    private TextView llmTestResult;
    private String dsSmsMobile = "";
    private String dsSmsAreaCode = "+86";

    // Step 2: TTS
    private View ttsDoubaoBox;
    private View ttsCloudBox;
    private View ttsSystemBox;
    private SettingsRow doubaoStatusRow;
    private SettingsRow doubaoVoiceRow;
    private TextView ttsTestResult;

    // Step 3: 常用功能
    private SettingsRow memoryManageRow;
    private IOSSwitch photoSwitch;
    private boolean syncingPhoto;
    private boolean photoPermPending;

    // 高级设置（默认折叠）
    private View advancedBox;
    private SettingsRow advancedToggleRow;
    private boolean advancedOpen;
    private View asrDoubaoBox;
    private View asrCustomBox;
    private TextView asrTestResult;
    private EditText llmEndpointEdit;
    private SettingsRow effortRow;
    private SettingsRow searchModeRow;
    private SettingsRow searchProvRow;
    private View searchCustomBox;

    // 扫码弹窗
    private Dialog qrDialog;
    private ImageView qrImageView;
    private TextView qrStatusText;
    private String activeQrToken = "";
    private boolean qrPolling;
    private final Runnable qrPollTick = new Runnable() {
        @Override
        public void run() {
            if (!qrPolling || activeQrToken.isEmpty()) {
                return;
            }
            sendCmdAsync("{\"cmd\":\"doubao_tts_qr_poll\",\"token\":"
                    + JSONObject.quote(activeQrToken) + "}");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) pendingLogin = savedInstanceState.getInt("pendingLogin");
        Theme.apply(this);
        Theme.applySystemBars(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        page = new SettingsPage(this, "AI 对话服务");
        setContentView(page);

        ensureDefaultEndpoint();
        buildLlmSection();
        buildTtsSection();
        buildCommonFeaturesSection();
        buildAdvancedSection();

        page.note("使用指南：第 1 步默认用豆包网页版（第 2 步点「豆包网页登录」用手机号验证码、扫码或抖音授权登录，二次认证在官方页直接完成，豆包对话与语音共用同一份 Cookie）；切 DeepSeek 网页版可点「DeepSeek 网页版一键登录」，用手机号验证码、密码或扫码登录后自动填入 Token。");
        registerEvents();
        refreshDoubaoStatusAsync();
        refreshMemoryCountAsync();
    }

    private void ensureDefaultEndpoint() {
        String prov = Prefs.getString(this, "llm.provider", "doubao_web");
        if ("deepseek_web".equalsIgnoreCase(prov) || "doubao_web".equalsIgnoreCase(prov)) {
            return;
        }
        String ep = Prefs.getString(this, "llm.endpoint", "").trim();
        if (ep.isEmpty()) {
            String preset = Prefs.presetEndpointForProvider(prov);
            if (!preset.isEmpty()) {
                Prefs.setString(this, "llm.endpoint", preset);
            }
        }
    }

    @Override
    protected void onPause() {
        flushWrites();
        stopQrPolling();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopQrPolling();
        if (qrDialog != null && qrDialog.isShowing()) {
            try {
                qrDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        unregisterEvents();
        bg.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        out.putInt("pendingLogin", pendingLogin);
        super.onSaveInstanceState(out);
    }

    private void openLogin(int request) {
        Class<?> page = request == REQ_DEEPSEEK_LOGIN ? DeepSeekLoginActivity.class : DoubaoLoginActivity.class;
        startActivityForResult(new Intent(this, page), request);
    }

    private void checkBrowser(int request) {
        int major = WebViewSupport.systemWebViewMajor(this);
        if (!WebViewSupport.isOld(major) || GeckoLoginBridge.useGecko(this)) {
            openLogin(request);
            return;
        }
        boolean updatable = Build.VERSION.SDK_INT >= 21;
        String provider = WebViewSupport.providerPackage();
        boolean store = "com.google.android.webview".equals(provider) || "com.android.chrome".equals(provider);
        String help = updatable
                ? (store ? "可在应用商店检查更新，返回后会自动检测。" : "请在音箱的系统设置中检查更新，返回后会自动检测。")
                : "此系统无法单独更新网页组件，糖包兼容版也不支持此系统。";
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("网页可能无法正常显示")
                .setMessage(WebViewSupport.oldWebViewTip(major) + "\n\n" + help)
                .setNegativeButton("仍然尝试", (d, w) -> openLogin(request));
        if (updatable) {
            dialog.setPositiveButton(store ? "检查更新" : "打开系统设置", (d, w) -> {
                pendingLogin = request;
                if (store && openUpdate(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=" + provider)))) return;
                if (!openUpdate(new Intent(Settings.ACTION_SETTINGS))) {
                    pendingLogin = 0;
                    Toast2.show(this, "无法打开设置，请在音箱上手动检查系统更新");
                }
            });
        } else {
            dialog.setPositiveButton("返回", null);
        }
        if (!WebViewSupport.isFull() && WebViewSupport.supportsFull()) {
            dialog.setNeutralButton("兼容版发布页", (d, w) -> {
                if (!openUpdate(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/" + UpdatePolicy.REPO + "/releases")))) {
                    Toast2.show(this, "请在手机后台的设备信息中查看兼容版");
                }
            });
        }
        dialog.show();
    }

    private boolean openUpdate(Intent intent) {
        try {
            startActivityForResult(intent, REQ_WEB_UPDATE);
            return true;
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_WEB_UPDATE && pendingLogin != 0) {
            int request = pendingLogin;
            pendingLogin = 0;
            checkBrowser(request);
            return;
        }
        if (requestCode == REQ_DOUBAO_WEB_LOGIN) {
            if (resultCode == RESULT_OK) {
                refreshDoubaoStatusAsync();
                Toast2.show(this, "豆包登录成功，凭据已保存");
            }
            return;
        }
        if (requestCode != REQ_DEEPSEEK_LOGIN || resultCode != RESULT_OK) {
            return;
        }
        String token = Prefs.getString(this, "llm.apiKey", "").trim();
        if (providerRow != null) {
            providerRow.subtitle(providerLabelOf("deepseek_web"));
        }
        if (llmApiKeyEdit != null) {
            llmApiKeyEdit.setText(token);
        }
        if (llmModelEdit != null) {
            llmModelEdit.setText("deepseek-web");
        }
        if (llmEndpointEdit != null) {
            llmEndpointEdit.setText("");
        }
        if (llmTestResult != null) {
            llmTestResult.setText("已通过 DeepSeek 站内登录自动保存 Token，可点「测试能否对话」");
            llmTestResult.setTextColor(Theme.GREEN);
        }
        Toast2.show(this, "DeepSeek 登录成功，已自动填入 Token");
    }

    // ---------------------------------------------------------------- 第 1 步：AI 大模型

    private void buildLlmSection() {
        SettingsSection sec = page.section("第 1 步 · 选择 AI 大模型（回答你的问题）");
        String curProv = Prefs.getString(this, "llm.provider", "doubao_web");
        providerRow = sec.row(IconDraw.WAVE, "选择服务商", providerLabelOf(curProv), true);
        Ui.clickable(providerRow, new Runnable() {
            @Override
            public void run() {
                showProviderPicker();
            }
        });

        LinearLayout basicBox = Ui.column(this);
        llmApiKeyEdit = addInput(basicBox, "API Key / 登录 Token（按服务商填写）", "llm.apiKey",
                "官方 API 填 sk-...；DeepSeek 网页版点下方一键登录自动填，也支持粘贴 userToken 或 copy(localStorage.userToken) 的整段内容；豆包网页版共用第 2 步登录", true);
        llmModelEdit = addInput(basicBox, "对话模型", "llm.model", "doubao-fast", false);
        sec.addFull(basicBox);

        dsLoginRow = sec.row(IconDraw.INFO, "DeepSeek 网页版一键登录",
                "手机号验证码 / 密码 / 扫码登录，成功后自动填入 Token 并切到 DeepSeek 网页版", true);
        Ui.clickable(dsLoginRow, new Runnable() {
            @Override
            public void run() {
                flushWrites();
                if (needsNativeBrowserFallback()) {
                    showDeepSeekSmsPhoneDialog();
                } else {
                    checkBrowser(REQ_DEEPSEEK_LOGIN);
                }
            }
        });
        refreshDsLoginVisibility();

        SettingsRow fetchRow = sec.row(IconDraw.INFO, "自动获取可用模型", "填好密钥后点这里直接挑选模型，不用手打", true);
        Ui.clickable(fetchRow, new Runnable() {
            @Override
            public void run() {
                flushWrites();
                ensureDefaultEndpoint();
                String ep = llmEndpointEdit != null
                        ? llmEndpointEdit.getText().toString().trim()
                        : Prefs.getString(DirectAiSettingsActivity.this, "llm.endpoint", "").trim();
                String key = llmApiKeyEdit.getText().toString().trim();
                if (ep.isEmpty()) {
                    Toast2.show(DirectAiSettingsActivity.this, "请先在下方高级设置填写接口地址");
                    advancedOpen = true;
                    refreshAdvancedVisibility();
                    return;
                }
                llmTestResult.setText("正在获取模型列表…");
                llmTestResult.setTextColor(Theme.TEXT_DIM);
                try {
                    JSONObject cmd = new JSONObject();
                    cmd.put("cmd", "list_llm_models");
                    cmd.put("endpoint", ep);
                    cmd.put("apiKey", key);
                    sendCmdAsync(cmd.toString());
                } catch (Throwable ignored) {
                }
            }
        });

        llmTestResult = buildActionRow(sec, "测试能否对话", new Runnable() {
            @Override
            public void run() {
                flushWrites();
                ensureDefaultEndpoint();
                llmTestResult.setText("正在发一句“你好”测试回复…");
                llmTestResult.setTextColor(Theme.TEXT_DIM);
                sendCmdAsync("{\"cmd\":\"test_llm\"}");
            }
        });
    }

    // ---------------------------------------------------------------- 第 2 步：语音播报

    private void buildTtsSection() {
        SettingsSection sec = page.section("第 2 步 · 语音播报（让音箱开口说话）");

        // 豆包语音（默认）
        LinearLayout dbCol = Ui.column(this);
        doubaoStatusRow = new SettingsRow(this, IconDraw.INFO, "豆包账号状态（对话与语音共用）", "查询中…", false);
        dbCol.addView(doubaoStatusRow);

        LinearLayout btnRow = Ui.row(this);
        btnRow.setPadding(Ui.dp(14), Ui.dp(6), Ui.dp(14), Ui.dp(10));
        TextView webLoginBtn = makePillButton("豆包网页登录", Theme.ACCENT);
        if (needsNativeBrowserFallback()) {
            webLoginBtn.setText("豆包扫码登录");
        }
        Ui.clickable(webLoginBtn, new Runnable() {
            @Override
            public void run() {
                if (needsNativeBrowserFallback()) {
                    openQrLoginDialog();
                } else {
                    checkBrowser(REQ_DOUBAO_WEB_LOGIN);
                }
            }
        });
        TextView cookieBtn = makePillButton("粘贴 Cookie", Theme.TEXT_DIM);
        Ui.clickable(cookieBtn, new Runnable() {
            @Override
            public void run() {
                openCookieInputDialog();
            }
        });
        TextView logoutBtn = makePillButton("退出登录", Theme.RED);
        Ui.clickable(logoutBtn, new Runnable() {
            @Override
            public void run() {
                bg.execute(new Runnable() {
                    @Override
                    public void run() {
                        CoreBridge.get().ensureInit(getApplicationContext());
                        CoreBridge.request("{\"cmd\":\"doubao_tts_logout\"}");
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                Toast2.show(DirectAiSettingsActivity.this, "已退出豆包账号");
                                refreshDoubaoStatusAsync();
                            }
                        });
                    }
                });
            }
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f);
        lp1.rightMargin = Ui.dp(8);
        btnRow.addView(webLoginBtn, lp1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.rightMargin = Ui.dp(8);
        btnRow.addView(cookieBtn, lp2);
        btnRow.addView(logoutBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f));
        dbCol.addView(btnRow);

        doubaoVoiceRow = new SettingsRow(this, IconDraw.SPEAKER, "选择播报声音",
                Prefs.getString(this, "tts.doubaoVoice", "zh_female_wenroutaozi_uranus_bigtts"), true);
        Ui.clickable(doubaoVoiceRow, new Runnable() {
            @Override
            public void run() {
                showDoubaoVoicePicker();
            }
        });
        dbCol.addView(doubaoVoiceRow);

        float dbSpeed = Prefs.getFloat(this, "tts.doubaoSpeed", 1.0f);
        final SettingsRow dbSpeedRow = new SettingsRow(this, IconDraw.SPEAKER, "说话语速",
                String.format(Locale.US, "%.2fx", dbSpeed), false);
        IOSSlider dbSlider = new IOSSlider(this);
        dbSlider.setValue((dbSpeed - 0.5f) / 1.5f, false);
        dbSlider.setOnValueChange(new IOSSlider.OnValueChange() {
            @Override
            public void onChanged(float progress, boolean fromUser) {
                float v = 0.5f + progress * 1.5f;
                v = Math.round(v * 20f) / 20f;
                dbSpeedRow.subtitle(String.format(Locale.US, "%.2fx", v));
                if (fromUser) {
                    Prefs.setFloat(DirectAiSettingsActivity.this, "tts.doubaoSpeed", v);
                }
            }
        });
        dbSpeedRow.below(dbSlider);
        dbCol.addView(dbSpeedRow);
        ttsDoubaoBox = dbCol;
        sec.addFull(dbCol);

        // 自定义 TTS（仅高级设置切换后显示）
        LinearLayout clCol = Ui.column(this);
        addInput(clCol, "语音合成接口地址", "tts.endpoint", "https://api.openai.com/v1", false);
        addInput(clCol, "接口密钥（API Key）", "tts.apiKey", "sk-...", true);
        addInput(clCol, "合成模型", "tts.model", "tts-1", false);
        addInput(clCol, "声音名称（Voice）", "tts.voice", "alloy", false);
        addNumberInput(clCol, "语速（0.25 ~ 4.0）", "tts.speed", "1.0", false);
        ttsCloudBox = clCol;
        sec.addFull(clCol);

        // 系统自带语音（仅高级设置切换后显示）
        LinearLayout sysCol = Ui.column(this);
        float sysRate = Prefs.getFloat(this, "tts.rate", 0.5f);
        final SettingsRow sysRateRow = new SettingsRow(this, IconDraw.SPEAKER, "系统朗读语速",
                String.format(Locale.US, "%.2f", sysRate), false);
        IOSSlider sysSlider = new IOSSlider(this);
        sysSlider.setValue(sysRate, false);
        sysSlider.setOnValueChange(new IOSSlider.OnValueChange() {
            @Override
            public void onChanged(float progress, boolean fromUser) {
                float v = Math.round(progress * 20f) / 20f;
                sysRateRow.subtitle(String.format(Locale.US, "%.2f", v));
                if (fromUser) {
                    Prefs.setFloat(DirectAiSettingsActivity.this, "tts.rate", v);
                }
            }
        });
        sysRateRow.below(sysSlider);
        sysCol.addView(sysRateRow);
        ttsSystemBox = sysCol;
        sec.addFull(sysCol);

        ttsTestResult = buildActionRow(sec, "试听一下", new Runnable() {
            @Override
            public void run() {
                flushWrites();
                ttsTestResult.setText("正在合成试听语音…");
                ttsTestResult.setTextColor(Theme.TEXT_DIM);
                sendCmdAsync("{\"cmd\":\"test_tts\",\"text\":\"你好，我是糖包音箱，很高兴为你服务。\"}");
            }
        });

        refreshTtsVisibility();
    }

    // ---------------------------------------------------------------- 常用功能

    private void buildCommonFeaturesSection() {
        SettingsSection sec = page.section("常用功能");

        sec.switchRow(IconDraw.INFO, "长期记忆", "记住你的偏好、习惯和常说的信息，保存在本机",
                Prefs.getBool(this, "llm.memoryEnabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DirectAiSettingsActivity.this, "llm.memoryEnabled", checked);
                    }
                });

        memoryManageRow = sec.row(IconDraw.TEXT, "查看 / 管理音箱记住的内容", "读取中…", true);
        Ui.clickable(memoryManageRow, new Runnable() {
            @Override
            public void run() {
                openMemoryManagerDialog();
            }
        });

        sec.switchRow(IconDraw.WIFI, "联网搜索", "回答新闻、价格等实时问题时自动上网查询",
                Prefs.getBool(this, "llm.webSearchEnabled", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DirectAiSettingsActivity.this, "llm.webSearchEnabled", checked);
                    }
                });

        photoSwitch = new IOSSwitch(this);
        photoSwitch.setChecked(Prefs.getBool(this, "camera.allowPhoto", false), false);
        photoSwitch.setOnCheckedChange(new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                if (syncingPhoto) {
                    return;
                }
                if (checked && !Perms.hasCamera(DirectAiSettingsActivity.this)) {
                    photoPermPending = true;
                    syncingPhoto = true;
                    photoSwitch.setChecked(false, false);
                    syncingPhoto = false;
                    Perms.ensure(DirectAiSettingsActivity.this, REQ_CAMERA, Manifest.permission.CAMERA);
                    Toast2.show(DirectAiSettingsActivity.this, "请先授予相机权限");
                    return;
                }
                Prefs.setBool(DirectAiSettingsActivity.this, "camera.allowPhoto", checked);
            }
        });
        sec.row(IconDraw.PHOTO, "允许 AI 拍照看画面", "开启后可问「你看到了什么」，需相机权限", false)
                .right(photoSwitch);

        SettingsRow moreRow = sec.row(IconDraw.INTERRUPT, "打断与追问设置", "调节连续对话等待时长与说话打断方式", true);
        Ui.clickable(moreRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(DirectAiSettingsActivity.this, InterruptSettingsActivity.class));
            }
        });
    }

    // ---------------------------------------------------------------- 高级设置（默认折叠）

    private void buildAdvancedSection() {
        SettingsSection sec = page.section("高级设置（一般无需修改）");
        String curProv = Prefs.getString(this, "llm.provider", "doubao_web");
        advancedOpen = "custom".equalsIgnoreCase(curProv);

        advancedToggleRow = sec.row(IconDraw.INFO, "展开 / 收起高级参数",
                advancedOpen ? "点击收起进阶设置" : "语音识别、声音来源、接口地址、思考深度、人设与搜索源", true);
        Ui.clickable(advancedToggleRow, new Runnable() {
            @Override
            public void run() {
                advancedOpen = !advancedOpen;
                refreshAdvancedVisibility();
            }
        });

        LinearLayout adv = Ui.column(this);

        // 1. 语音识别方式
        String asrProv = Prefs.getString(this, "asr.provider", "doubao");
        boolean isDoubaoAsr = !"openai".equalsIgnoreCase(asrProv);
        SegmentedControl asrSeg = new SegmentedControl(this);
        asrSeg.setItems(new String[]{"豆包识别（免配置）", "自定义接口"}, isDoubaoAsr ? 0 : 1);
        asrSeg.setOnSelect(new SegmentedControl.OnSelect() {
            @Override
            public void onSelect(int idx) {
                Prefs.setString(DirectAiSettingsActivity.this, "asr.provider", idx == 0 ? "doubao" : "openai");
                refreshAsrVisibility();
            }
        });
        SettingsRow asrModeRow = new SettingsRow(this, IconDraw.MIC, "语音识别方式", "默认内置豆包识别，开箱即用", false);
        asrModeRow.below(asrSeg);
        adv.addView(asrModeRow);

        LinearLayout dbAsrCol = Ui.column(this);
        IOSSwitch orgSw = new IOSSwitch(this);
        orgSw.setChecked(Prefs.getBool(this, "asr.doubaoOrganize", true), false);
        orgSw.setOnCheckedChange(new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                Prefs.setBool(DirectAiSettingsActivity.this, "asr.doubaoOrganize", checked);
            }
        });
        SettingsRow orgRow = new SettingsRow(this, IconDraw.INFO, "识别自动纠错加标点", "修正同音错字，建议保持开启", false);
        orgRow.right(orgSw);
        dbAsrCol.addView(orgRow);
        asrDoubaoBox = dbAsrCol;
        adv.addView(dbAsrCol);

        LinearLayout cusAsrCol = Ui.column(this);
        addInput(cusAsrCol, "自定义语音识别地址", "asr.endpoint", "https://api.openai.com/v1", false);
        addInput(cusAsrCol, "识别 API Key", "asr.apiKey", "sk-...", true);
        addInput(cusAsrCol, "识别模型", "asr.model", "whisper-1", false);
        addInput(cusAsrCol, "识别语言", "asr.language", "zh", false);
        asrCustomBox = cusAsrCol;
        adv.addView(cusAsrCol);

        LinearLayout asrTestWrap = Ui.column(this);
        asrTestWrap.setPadding(Ui.dp(14), Ui.dp(6), Ui.dp(14), Ui.dp(10));
        TextView asrTestBtn = makePillButton("测试语音识别", Theme.TEXT_DIM);
        Ui.clickable(asrTestBtn, new Runnable() {
            @Override
            public void run() {
                flushWrites();
                asrTestResult.setText("正在测试语音识别…");
                asrTestResult.setTextColor(Theme.TEXT_DIM);
                sendCmdAsync("{\"cmd\":\"test_asr\"}");
            }
        });
        asrTestWrap.addView(asrTestBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        asrTestResult = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        asrTestWrap.addView(asrTestResult);
        adv.addView(asrTestWrap);

        // 2. 播报声音来源切换
        String ttsEng = Prefs.getString(this, "tts.engine", "doubao");
        int ttsSel = "doubao".equalsIgnoreCase(ttsEng) ? 0 : ("cloud".equalsIgnoreCase(ttsEng) ? 1 : 2);
        SegmentedControl ttsSeg = new SegmentedControl(this);
        ttsSeg.setItems(new String[]{"豆包语音", "自定义接口", "系统自带"}, ttsSel);
        ttsSeg.setOnSelect(new SegmentedControl.OnSelect() {
            @Override
            public void onSelect(int idx) {
                String e = idx == 0 ? "doubao" : (idx == 1 ? "cloud" : "system");
                Prefs.setString(DirectAiSettingsActivity.this, "tts.engine", e);
                refreshTtsVisibility();
            }
        });
        SettingsRow ttsModeRow = new SettingsRow(this, IconDraw.SPEAKER, "播报声音来源", "默认豆包语音，异常自动回退系统自带", false);
        ttsModeRow.below(ttsSeg);
        adv.addView(ttsModeRow);

        // 3. 大模型进阶参数
        llmEndpointEdit = addInput(adv, "大模型接口地址（选服务商自动填写）", "llm.endpoint",
                "https://api.deepseek.com/v1", false);
        String curEffort = Prefs.getString(this, "llm.reasoningEffort", "none");
        effortRow = new SettingsRow(this, IconDraw.INFO, "思考深度", effortLabelOf(curEffort), true);
        Ui.clickable(effortRow, new Runnable() {
            @Override
            public void run() {
                showEffortPicker();
            }
        });
        adv.addView(effortRow);

        addInput(adv, "助手人设提示词（System Prompt）", "llm.systemPrompt", "你是这台智能音箱的语音助手…", false);
        addNumberInput(adv, "最大回复长度（Token）", "llm.maxTokens", "300", true);
        addNumberInput(adv, "回复创意度（0.0 ~ 2.0）", "llm.temperature", "0.6", false);

        // 4. 独立视觉模型
        addInput(adv, "独立视觉识图地址（留空复用主模型）", "llm.visionEndpoint", "", false);
        addInput(adv, "独立视觉识图密钥（留空复用主模型）", "llm.visionApiKey", "", true);
        addInput(adv, "独立视觉识图模型（留空复用主模型）", "llm.visionModel", "gpt-4o", false);

        // 5. 联网搜索进阶设置
        String sMode = Prefs.getString(this, "llm.webSearchMode", "auto");
        searchModeRow = new SettingsRow(this, IconDraw.WIFI, "联网搜索方式", labelOf(SEARCH_MODE_IDS, SEARCH_MODE_LABELS, sMode), true);
        Ui.clickable(searchModeRow, new Runnable() {
            @Override
            public void run() {
                showListPicker("选择联网搜索方式", SEARCH_MODE_IDS, SEARCH_MODE_LABELS, "llm.webSearchMode", searchModeRow, null);
            }
        });
        adv.addView(searchModeRow);

        String sProv = Prefs.getString(this, "llm.searchProvider", "builtin");
        searchProvRow = new SettingsRow(this, IconDraw.WIFI, "搜索引擎来源", labelOf(SEARCH_PROV_IDS, SEARCH_PROV_LABELS, sProv), true);
        Ui.clickable(searchProvRow, new Runnable() {
            @Override
            public void run() {
                showListPicker("选择搜索引擎来源", SEARCH_PROV_IDS, SEARCH_PROV_LABELS, "llm.searchProvider", searchProvRow, new Runnable() {
                    @Override
                    public void run() {
                        refreshSearchCustomVisibility();
                    }
                });
            }
        });
        adv.addView(searchProvRow);

        LinearLayout sCus = Ui.column(this);
        addInput(sCus, "自定义搜索服务地址（博查/Tavily 可留空，SearXNG 必填）", "llm.searchEndpoint", "", false);
        addInput(sCus, "搜索 API Key（博查 / Tavily 必填）", "llm.searchApiKey", "", true);
        searchCustomBox = sCus;
        adv.addView(sCus);

        advancedBox = adv;
        sec.addFull(adv);

        refreshAsrVisibility();
        refreshSearchCustomVisibility();
        refreshAdvancedVisibility();
    }

    private void refreshAdvancedVisibility() {
        if (advancedBox != null) {
            advancedBox.setVisibility(advancedOpen ? View.VISIBLE : View.GONE);
        }
        if (advancedToggleRow != null) {
            advancedToggleRow.subtitle(advancedOpen
                    ? "点击收起进阶设置"
                    : "语音识别、声音来源、接口地址、思考深度、人设与搜索源");
        }
    }

    private void refreshAsrVisibility() {
        boolean isDoubao = !"openai".equalsIgnoreCase(Prefs.getString(this, "asr.provider", "doubao"));
        if (asrDoubaoBox != null) asrDoubaoBox.setVisibility(isDoubao ? View.VISIBLE : View.GONE);
        if (asrCustomBox != null) asrCustomBox.setVisibility(isDoubao ? View.GONE : View.VISIBLE);
    }

    private void refreshTtsVisibility() {
        String eng = Prefs.getString(this, "tts.engine", "doubao");
        if (ttsDoubaoBox != null) ttsDoubaoBox.setVisibility("doubao".equalsIgnoreCase(eng) ? View.VISIBLE : View.GONE);
        if (ttsCloudBox != null) ttsCloudBox.setVisibility("cloud".equalsIgnoreCase(eng) ? View.VISIBLE : View.GONE);
        if (ttsSystemBox != null) ttsSystemBox.setVisibility("system".equalsIgnoreCase(eng) ? View.VISIBLE : View.GONE);
    }

    private void refreshSearchCustomVisibility() {
        String sp = Prefs.getString(this, "llm.searchProvider", "builtin");
        if (searchCustomBox != null) {
            searchCustomBox.setVisibility("builtin".equalsIgnoreCase(sp) ? View.GONE : View.VISIBLE);
        }
    }

    // ---------------------------------------------------------------- 长期记忆管理

    private void refreshMemoryCountAsync() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.get().ensureInit(getApplicationContext());
                String raw = CoreBridge.request("{\"cmd\":\"memory_list\"}");
                int cnt = 0;
                try {
                    JSONObject o = new JSONObject(raw);
                    JSONArray arr = o.optJSONArray("items");
                    cnt = arr == null ? 0 : arr.length();
                } catch (Throwable ignored) {
                }
                final int n = cnt;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (memoryManageRow != null) {
                            memoryManageRow.subtitle(n == 0 ? "暂无记录（对话时说“记住…”即可自动保存）" : ("已记住 " + n + " 条信息，点击查看或删除"));
                        }
                    }
                });
            }
        });
    }

    private void openMemoryManagerDialog() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.get().ensureInit(getApplicationContext());
                String raw = CoreBridge.request("{\"cmd\":\"memory_list\"}");
                final List<String> ids = new ArrayList<>();
                final List<String> contents = new ArrayList<>();
                try {
                    JSONObject o = new JSONObject(raw);
                    JSONArray arr = o.optJSONArray("items");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject it = arr.optJSONObject(i);
                            if (it == null) continue;
                            ids.add(it.optString("id", ""));
                            contents.add(it.optString("content", ""));
                        }
                    }
                } catch (Throwable ignored) {
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (contents.isEmpty()) {
                            AppDialog.message(DirectAiSettingsActivity.this, "音箱记住的内容",
                                    "目前还没有长期记忆。平时聊天时可以直接说“记住我喜欢喝拿铁”，音箱会自动记下来。",
                                    "知道了", null);
                            return;
                        }
                        final List<String> display = new ArrayList<>();
                        for (int i = 0; i < contents.size(); i++) {
                            display.add((i + 1) + ". " + contents.get(i) + "（点按删除）");
                        }
                        AppDialog.pick(DirectAiSettingsActivity.this,
                                "音箱记住的内容（共 " + contents.size() + " 条）",
                                display, -1, new AppDialog.OnPick() {
                                    @Override
                                    public void onPick(int which) {
                                        final String targetId = ids.get(which);
                                        bg.execute(new Runnable() {
                                            @Override
                                            public void run() {
                                                try {
                                                    JSONObject cmd = new JSONObject()
                                                            .put("cmd", "memory_delete")
                                                            .put("id", targetId);
                                                    CoreBridge.request(cmd.toString());
                                                } catch (Throwable ignored) {
                                                }
                                                ui.post(new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        Toast2.show(DirectAiSettingsActivity.this, "已删除该条记忆");
                                                        refreshMemoryCountAsync();
                                                    }
                                                });
                                            }
                                        });
                                    }
                                }, "清空全部", new Runnable() {
                                    @Override
                                    public void run() {
                                        bg.execute(new Runnable() {
                                            @Override
                                            public void run() {
                                                CoreBridge.request("{\"cmd\":\"memory_clear\"}");
                                                ui.post(new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        Toast2.show(DirectAiSettingsActivity.this, "已清空全部记忆");
                                                        refreshMemoryCountAsync();
                                                    }
                                                });
                                            }
                                        });
                                    }
                                });
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 豆包 TTS 状态与登录

    private void refreshDoubaoStatusAsync() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.get().ensureInit(getApplicationContext());
                String raw = CoreBridge.request("{\"cmd\":\"doubao_tts_status\"}");
                boolean logged = false;
                String hint = "";
                try {
                    JSONObject o = new JSONObject(raw);
                    logged = o.optBoolean("loggedIn", false);
                    hint = o.optString("accountHint", "");
                } catch (Throwable ignored) {
                }
                final boolean fLogged = logged;
                final String fHint = hint;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (doubaoStatusRow != null) {
                            doubaoStatusRow.subtitle(fLogged
                                    ? ("已登录 · " + (fHint.isEmpty() ? "可正常播报" : fHint))
                                    : "未登录（点下方「豆包网页登录」或「粘贴 Cookie」）");
                        }
                    }
                });
            }
        });
    }

    private void openQrLoginDialog() {
        stopQrPolling();
        LinearLayout root = Ui.column(this);
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        qrImageView = new ImageView(this);
        qrImageView.setBackgroundColor(Color.WHITE);
        qrImageView.setPadding(Ui.dp(10), Ui.dp(10), Ui.dp(10), Ui.dp(10));
        qrImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(qrImageView, new LinearLayout.LayoutParams(Ui.dp(220), Ui.dp(220)));

        qrStatusText = Ui.text(this, "正在获取豆包登录二维码…", Theme.T_SUB, Theme.TEXT, Theme.regular());
        qrStatusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tp.topMargin = Ui.dp(12);
        root.addView(qrStatusText, tp);

        qrDialog = AppDialog.panel(this, "手机扫码登录豆包", root,
                "关闭", null,
                "刷新二维码", new Runnable() {
                    @Override
                    public void run() {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                openQrLoginDialog();
                            }
                        });
                    }
                });
        if (qrDialog != null) {
            qrDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(DialogInterface dialog) {
                    stopQrPolling();
                }
            });
        }

        sendCmdAsync("{\"cmd\":\"doubao_tts_qr_start\"}");
    }

    private void stopQrPolling() {
        qrPolling = false;
        activeQrToken = "";
        ui.removeCallbacks(qrPollTick);
    }

    private void renderQrImage(String dataUri) {
        if (qrImageView == null || dataUri == null || dataUri.isEmpty()) {
            return;
        }
        try {
            String b64 = dataUri;
            int comma = b64.indexOf(',');
            if (comma >= 0) {
                b64 = b64.substring(comma + 1);
            }
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp != null) {
                qrImageView.setImageBitmap(bmp);
            }
        } catch (Throwable ignored) {
        }
    }

    private void openCookieInputDialog() {
        AppDialog.input(this, "粘贴豆包 Cookie",
                "电脑浏览器登录豆包网页版后，开发者工具 Network 复制 Cookie 请求头，或右键「Copy as cURL」把整段粘贴进来；也可粘贴 Cookie 原文",
                "粘贴 Cookie，或 Copy as cURL 整段文本",
                InputType.TYPE_CLASS_TEXT, 4, false, "保存",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String rawText) {
                        final String raw = com.tangbao.speaker.data.DoubaoCookieParser.extractCookie(rawText);
                        if (raw.isEmpty()) {
                            Toast2.show(DirectAiSettingsActivity.this, "未识别到豆包 Cookie：请粘贴 Cookie 请求头或 Copy as cURL 整段文本");
                            return false;
                        }
                        bg.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    CoreBridge.get().ensureInit(getApplicationContext());
                                    JSONObject req = new JSONObject();
                                    req.put("cmd", "doubao_tts_set_cookie");
                                    req.put("cookie", raw);
                                    String resp = CoreBridge.request(req.toString());
                                    final JSONObject o = new JSONObject(resp);
                                    final boolean ok = o.optBoolean("ok", false);
                                    final String msg = ok
                                            ? "保存成功：" + o.optString("accountHint", "")
                                            : o.optString("msg", "保存失败");
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            Toast2.show(DirectAiSettingsActivity.this, msg);
                                            if (ok) {
                                                refreshDoubaoStatusAsync();
                                            }
                                        }
                                    });
                                } catch (Throwable t) {
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            Toast2.show(DirectAiSettingsActivity.this, "保存失败");
                                        }
                                    });
                                }
                            }
                        });
                        return true;
                    }
                });
    }

    private void showDoubaoVoicePicker() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.get().ensureInit(getApplicationContext());
                String raw = CoreBridge.request("{\"cmd\":\"doubao_tts_voices\"}");
                final List<String> labels = new ArrayList<>();
                final List<String> styleIds = new ArrayList<>();
                try {
                    JSONObject o = new JSONObject(raw);
                    JSONArray arr = o.optJSONArray("voices");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject v = arr.optJSONObject(i);
                            if (v == null) continue;
                            String name = v.optString("name", "");
                            String gender = v.optString("gender", "");
                            String sid = v.optString("styleId", "");
                            labels.add(name + "（" + gender + "）");
                            styleIds.add(sid);
                        }
                    }
                } catch (Throwable ignored) {
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (labels.isEmpty()) {
                            Toast2.show(DirectAiSettingsActivity.this, "无法读取声音列表");
                            return;
                        }
                        int cur = styleIds.indexOf(
                                Prefs.getString(DirectAiSettingsActivity.this, "tts.doubaoVoice",
                                        "zh_female_wenroutaozi_uranus_bigtts"));
                        AppDialog.pick(DirectAiSettingsActivity.this, "选择豆包播报声音",
                                labels, cur, new AppDialog.OnPick() {
                                    @Override
                                    public void onPick(int which) {
                                        String sid = styleIds.get(which);
                                        Prefs.setString(DirectAiSettingsActivity.this, "tts.doubaoVoice", sid);
                                        if (doubaoVoiceRow != null) {
                                            doubaoVoiceRow.subtitle(labels.get(which));
                                        }
                                    }
                                });
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 选择器辅助

    private String labelOf(String[] ids, String[] labels, String cur) {
        for (int i = 0; i < ids.length; i++) {
            if (ids[i].equalsIgnoreCase(cur)) {
                return labels[i];
            }
        }
        return labels[0];
    }

    private int indexOf(String[] ids, String cur) {
        if (ids == null || cur == null) {
            return -1;
        }
        for (int i = 0; i < ids.length; i++) {
            if (ids[i].equalsIgnoreCase(cur)) {
                return i;
            }
        }
        return -1;
    }

    private void showListPicker(String title, final String[] ids, final String[] labels,
                                final String prefPath, final SettingsRow row, final Runnable onAfter) {
        String cur = Prefs.getString(this, prefPath, "");
        AppDialog.pick(this, title, labels, indexOf(ids, cur), new AppDialog.OnPick() {
            @Override
            public void onPick(int which) {
                if (which < 0 || which >= ids.length) return;
                Prefs.setString(DirectAiSettingsActivity.this, prefPath, ids[which]);
                if (row != null) row.subtitle(labels[which]);
                if (onAfter != null) onAfter.run();
            }
        });
    }

    private String effortLabelOf(String id) {
        return labelOf(EFFORT_IDS, EFFORT_LABELS, id);
    }

    private void showEffortPicker() {
        showListPicker("选择 AI 思考深度", EFFORT_IDS, EFFORT_LABELS, "llm.reasoningEffort", effortRow, null);
    }

    private String providerLabelOf(String id) {
        return labelOf(PROVIDER_IDS, PROVIDER_LABELS, id);
    }

    /** 「DeepSeek 网页版一键登录」只在选中 DeepSeek 网页版（逆向）时显示。 */
    private void refreshDsLoginVisibility() {
        if (dsLoginRow == null) {
            return;
        }
        String prov = Prefs.getString(this, "llm.provider", "doubao_web");
        dsLoginRow.setVisibility("deepseek_web".equalsIgnoreCase(prov) ? View.VISIBLE : View.GONE);
    }

    private boolean needsNativeBrowserFallback() {
        int major = WebViewSupport.systemWebViewMajor(this);
        return WebViewSupport.isOld(major) && !GeckoLoginBridge.useGecko(this);
    }

    /** 解析手机号输入为 [区号, 本地号码]；支持 +86 138...、+86138... 和纯手机号。 */
    private static String[] parsePhoneInput(String raw) {
        String s = raw == null ? "" : raw.trim();
        String area = "+86";
        String mobile;
        if (s.startsWith("+")) {
            int sp = s.indexOf(' ');
            if (sp > 0) {
                area = s.substring(0, sp).trim();
                mobile = s.substring(sp + 1).trim();
            } else if (s.startsWith("+86")) {
                mobile = s.substring(3).trim();
            } else {
                mobile = s;
            }
        } else {
            mobile = s;
        }
        mobile = mobile.replaceAll("[\\s-]", "");
        return new String[]{area, mobile};
    }

    private void showDeepSeekSmsPhoneDialog() {
        LinearLayout box = Ui.column(this);
        final EditText phone = new EditText(this);
        phone.setHint("手机号（可带 +86）");
        phone.setSingleLine(true);
        phone.setInputType(InputType.TYPE_CLASS_PHONE);
        phone.setTextColor(Theme.TEXT);
        phone.setHintTextColor(Theme.TEXT_FAINT);
        box.addView(phone, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        AppDialog.panel(this, "DeepSeek 验证码登录", box,
                "网页登录", new Runnable() {
                    @Override
                    public void run() {
                        openLogin(REQ_DEEPSEEK_LOGIN);
                    }
                }, "发送验证码", new Runnable() {
                    @Override
                    public void run() {
                        String raw = phone.getText().toString().trim();
                        String[] parsed = parsePhoneInput(raw);
                        if (parsed[1].length() < 6) {
                            Toast2.show(DirectAiSettingsActivity.this, "请填写有效的手机号");
                            showDeepSeekSmsPhoneDialog();
                            return;
                        }
                        dsSmsAreaCode = parsed[0];
                        dsSmsMobile = parsed[1];
                        try {
                            JSONObject req = new JSONObject();
                            req.put("cmd", "deepseek_web_send_sms_code");
                            req.put("mobile", dsSmsMobile);
                            sendCmdAsync(req.toString());
                            Toast2.show(DirectAiSettingsActivity.this, "正在发送验证码…");
                        } catch (Throwable ignored) {
                        }
                    }
                });
    }

    private void showDeepSeekSmsCodeDialog() {
        LinearLayout box = Ui.column(this);
        TextView hint = Ui.text(this, "验证码已发送至 " + dsSmsAreaCode + " " + dsSmsMobile,
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        box.addView(hint);
        final EditText code = new EditText(this);
        code.setHint("6 位验证码");
        code.setSingleLine(true);
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        code.setTextColor(Theme.TEXT);
        code.setHintTextColor(Theme.TEXT_FAINT);
        box.addView(code, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        AppDialog.panel(this, "输入 DeepSeek 验证码", box,
                "重新发送", new Runnable() {
                    @Override
                    public void run() {
                        try {
                            JSONObject req = new JSONObject();
                            req.put("cmd", "deepseek_web_send_sms_code");
                            req.put("mobile", dsSmsMobile);
                            sendCmdAsync(req.toString());
                            Toast2.show(DirectAiSettingsActivity.this, "正在重新发送验证码…");
                        } catch (Throwable ignored) {
                        }
                    }
                }, "登录", new Runnable() {
                    @Override
                    public void run() {
                        String smsCode = code.getText().toString().trim();
                        if (smsCode.length() != 6) {
                            Toast2.show(DirectAiSettingsActivity.this, "请输入 6 位验证码");
                            showDeepSeekSmsCodeDialog();
                            return;
                        }
                        try {
                            JSONObject req = new JSONObject();
                            req.put("cmd", "deepseek_web_login_sms");
                            req.put("mobile", dsSmsMobile);
                            req.put("areaCode", dsSmsAreaCode);
                            req.put("smsCode", smsCode);
                            sendCmdAsync(req.toString());
                            Toast2.show(DirectAiSettingsActivity.this, "正在登录 DeepSeek…");
                        } catch (Throwable ignored) {
                        }
                    }
                });
    }

    private void saveDeepSeekWebToken(String token) {
        Prefs.setString(this, "llm.provider", "deepseek_web");
        Prefs.setString(this, "llm.endpoint", "");
        Prefs.setString(this, "llm.model", "deepseek-web");
        Prefs.setString(this, "llm.apiKey", token);
        if (llmEndpointEdit != null) llmEndpointEdit.setText("");
        if (llmModelEdit != null) llmModelEdit.setText("deepseek-web");
        if (llmApiKeyEdit != null) llmApiKeyEdit.setText(token);
        if (providerRow != null) providerRow.subtitle("DeepSeek 网页版（逆向 · 一键登录自动获取）");
        refreshDsLoginVisibility();
        if (llmTestResult != null) {
            llmTestResult.setText("已通过 DeepSeek 验证码登录自动保存 Token，可点「测试能否对话」");
            llmTestResult.setTextColor(Theme.GREEN);
        }
        Toast2.show(this, "DeepSeek 登录成功，Token 已保存");
    }

    private void handleDeepSeekAuthError(String msg) {
        if (llmTestResult != null) {
            llmTestResult.setText(msg);
            llmTestResult.setTextColor(Theme.RED);
        }
        Toast2.show(this, msg);
        if (!isFinishing() && (msg.contains("CAPTCHA") || msg.contains("captcha")
                || msg.contains("二次验证") || msg.contains("MFA"))) {
            TextView content = Ui.text(this, msg, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
            AppDialog.panel(this, "需要完成二次验证", content, "取消", null, "网页登录",
                    new Runnable() {
                        @Override
                        public void run() {
                            checkBrowser(REQ_DEEPSEEK_LOGIN);
                        }
                    });
        }
    }

    private void showProviderPicker() {
        String curProv = Prefs.getString(this, "llm.provider", "doubao_web");
        AppDialog.pick(this, "选择 AI 大模型服务商", PROVIDER_LABELS, indexOf(PROVIDER_IDS, curProv),
                new AppDialog.OnPick() {
                    @Override
                    public void onPick(int which) {
                        if (which < 0 || which >= PROVIDER_IDS.length) {
                            return;
                        }
                        String id = PROVIDER_IDS[which];
                        Prefs.setString(DirectAiSettingsActivity.this, "llm.provider", id);
                        providerRow.subtitle(PROVIDER_LABELS[which]);
                        boolean reverse = "deepseek_web".equals(id) || "doubao_web".equals(id);
                        if (reverse) {
                            if (llmEndpointEdit != null) {
                                llmEndpointEdit.setText("");
                            }
                            Prefs.setString(DirectAiSettingsActivity.this, "llm.endpoint", "");
                        } else if (!PROVIDER_ENDPOINTS[which].isEmpty()) {
                            if (llmEndpointEdit != null) {
                                llmEndpointEdit.setText(PROVIDER_ENDPOINTS[which]);
                            }
                            Prefs.setString(DirectAiSettingsActivity.this, "llm.endpoint", PROVIDER_ENDPOINTS[which]);
                        } else {
                            advancedOpen = true;
                            refreshAdvancedVisibility();
                        }
                        if (!PROVIDER_MODELS[which].isEmpty()) {
                            llmModelEdit.setText(PROVIDER_MODELS[which]);
                            Prefs.setString(DirectAiSettingsActivity.this, "llm.model", PROVIDER_MODELS[which]);
                        }
                        refreshDsLoginVisibility();
                        Toast2.show(DirectAiSettingsActivity.this, "已选择：" + PROVIDER_LABELS[which]);
                    }
                });
    }

    // ---------------------------------------------------------------- UI 工具

    private EditText addInput(LinearLayout parent, String label, final String prefPath,
                              String hint, boolean secret) {
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(14), Ui.dp(8), Ui.dp(14), Ui.dp(6));
        TextView tv = Ui.text(this, label, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        wrap.addView(tv);

        final EditText et = new EditText(this);
        et.setText(Prefs.getString(this, prefPath, ""));
        et.setHint(hint);
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setSingleLine(!prefPath.endsWith("systemPrompt"));
        if (secret) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                scheduleWrite(prefPath, s.toString().trim(), false, false);
            }
        });
        wrap.addView(et, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        parent.addView(wrap);
        return et;
    }

    private void addNumberInput(LinearLayout parent, String label, final String prefPath,
                                String hint, final boolean isInt) {
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(14), Ui.dp(8), Ui.dp(14), Ui.dp(6));
        TextView tv = Ui.text(this, label, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        wrap.addView(tv);

        EditText et = new EditText(this);
        et.setText(isInt
                ? String.valueOf(Prefs.getInt(this, prefPath, 300))
                : String.valueOf(Prefs.getFloat(this, prefPath, 0.6f)));
        et.setHint(hint);
        et.setTextColor(Theme.TEXT);
        et.setHintTextColor(Theme.TEXT_FAINT);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setSingleLine(true);
        et.setInputType(isInt
                ? InputType.TYPE_CLASS_NUMBER
                : (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL));
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                scheduleWrite(prefPath, s.toString().trim(), isInt, !isInt);
            }
        });
        wrap.addView(et, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        parent.addView(wrap);
    }

    private TextView buildActionRow(SettingsSection sec, String btnLabel, Runnable onClick) {
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(14), Ui.dp(8), Ui.dp(14), Ui.dp(10));
        TextView btn = makePillButton(btnLabel, Theme.ACCENT);
        Ui.clickable(btn, onClick);
        wrap.addView(btn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView res = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.topMargin = Ui.dp(6);
        wrap.addView(res, rp);
        sec.addFull(wrap);
        return res;
    }

    private TextView makePillButton(String text, int bgColor) {
        TextView btn = Ui.text(this, text, Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(bgColor);
        gd.setCornerRadius(Ui.dp(10));
        btn.setBackground(gd);
        return btn;
    }

    private void scheduleWrite(final String path, final String val, final boolean asInt, final boolean asFloat) {
        Runnable old = pendingWrites.remove(path);
        if (old != null) {
            ui.removeCallbacks(old);
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                pendingWrites.remove(path);
                try {
                    if (asInt) {
                        Prefs.setInt(DirectAiSettingsActivity.this, path, Integer.parseInt(val));
                    } else if (asFloat) {
                        Prefs.setFloat(DirectAiSettingsActivity.this, path, Float.parseFloat(val));
                    } else {
                        Prefs.setString(DirectAiSettingsActivity.this, path, val);
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        pendingWrites.put(path, task);
        ui.postDelayed(task, 350);
    }

    private void flushWrites() {
        List<Runnable> tasks = new ArrayList<>(pendingWrites.values());
        pendingWrites.clear();
        for (Runnable r : tasks) {
            ui.removeCallbacks(r);
            r.run();
        }
    }

    private void sendCmdAsync(final String jsonCmd) {
        SpeakerService.command(DirectAiSettingsActivity.this, jsonCmd);
    }

    // ---------------------------------------------------------------- 事件接收

    private void registerEvents() {
        evReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (!SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                if (!"cmd_result".equals(i.getStringExtra("type"))) {
                    return;
                }
                String raw = i.getStringExtra("json");
                if (raw == null) {
                    return;
                }
                try {
                    JSONObject o = new JSONObject(raw);
                    String cmd = o.optString("cmd", "");
                    boolean ok = o.optBoolean("ok", false);
                    JSONObject data = o.optJSONObject("data");
                    if (data == null) data = o;
                    handleCmdResult(cmd, ok, data);
                } catch (Throwable ignored) {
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

    private void handleCmdResult(String cmd, boolean ok, JSONObject data) {
        String reply = data.optString("reply", "");
        if ("test_asr".equals(cmd) && asrTestResult != null) {
            asrTestResult.setText(reply.isEmpty() ? (ok ? "语音识别测试通过" : "语音识别测试失败") : reply);
            asrTestResult.setTextColor(ok ? Theme.GREEN : Theme.RED);
        } else if ("test_llm".equals(cmd) && llmTestResult != null) {
            llmTestResult.setText(reply.isEmpty() ? (ok ? "连接成功" : "连接失败") : reply);
            llmTestResult.setTextColor(ok ? Theme.GREEN : Theme.RED);
        } else if ("test_tts".equals(cmd) && ttsTestResult != null) {
            ttsTestResult.setText(reply.isEmpty() ? (ok ? "试听播报已开始" : "合成失败") : reply);
            ttsTestResult.setTextColor(ok ? Theme.GREEN : Theme.RED);
        } else if ("list_llm_models".equals(cmd)) {
            if (!ok) {
                if (llmTestResult != null) {
                    llmTestResult.setText(reply.isEmpty() ? "获取模型列表失败" : reply);
                    llmTestResult.setTextColor(Theme.RED);
                }
                return;
            }
            JSONArray arr = data.optJSONArray("models");
            final List<String> list = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String m = arr.optString(i, "").trim();
                    if (!m.isEmpty()) list.add(m);
                }
            }
            if (llmTestResult != null) {
                llmTestResult.setText("已获取 " + list.size() + " 个可用模型");
                llmTestResult.setTextColor(Theme.GREEN);
            }
            if (list.isEmpty()) {
                Toast2.show(this, "服务商返回的模型列表为空");
                return;
            }
            int curModel = indexOf(list.toArray(new String[0]),
                    Prefs.getString(this, "llm.model", ""));
            AppDialog.pick(this, "选择对话模型（共 " + list.size() + " 个）", list, curModel,
                    new AppDialog.OnPick() {
                        @Override
                        public void onPick(int which) {
                            String chosen = list.get(which);
                            if (llmModelEdit != null) {
                                llmModelEdit.setText(chosen);
                            }
                            Prefs.setString(DirectAiSettingsActivity.this, "llm.model", chosen);
                        }
                    });
        } else if ("deepseek_web_send_sms_code".equals(cmd)) {
            if (!ok) {
                handleDeepSeekAuthError(reply.isEmpty() ? "发送验证码失败，请改用网页登录" : reply);
                return;
            }
            if (!isFinishing()) {
                showDeepSeekSmsCodeDialog();
            }
        } else if ("deepseek_web_login_sms".equals(cmd)) {
            if (!ok) {
                handleDeepSeekAuthError(reply.isEmpty() ? "DeepSeek 验证码登录失败，请改用网页登录" : reply);
                return;
            }
            String token = data.optString("token", "").trim();
            if (token.isEmpty()) {
                handleDeepSeekAuthError("DeepSeek 登录未返回 Token");
                return;
            }
            saveDeepSeekWebToken(token);
        } else if ("doubao_tts_qr_start".equals(cmd)) {
            if (!ok) {
                if (qrStatusText != null) {
                    qrStatusText.setText(reply.isEmpty() ? "获取二维码失败" : reply);
                    qrStatusText.setTextColor(Theme.RED);
                }
                return;
            }
            activeQrToken = data.optString("token", "");
            renderQrImage(data.optString("qrImage", ""));
            if (qrStatusText != null) {
                qrStatusText.setText("请打开手机豆包或抖音 App 扫一扫");
                qrStatusText.setTextColor(Theme.TEXT);
            }
            qrPolling = true;
            ui.removeCallbacks(qrPollTick);
            ui.postDelayed(qrPollTick, 2000);
        } else if ("doubao_tts_qr_poll".equals(cmd)) {
            if (!qrPolling) {
                return;
            }
            if (!ok) {
                if (qrStatusText != null) {
                    qrStatusText.setText(reply.isEmpty() ? "检查状态失败，正在重试…" : reply);
                    qrStatusText.setTextColor(Theme.RED);
                }
                ui.postDelayed(qrPollTick, 2500);
                return;
            }
            String st = data.optString("status", "pending");
            String msg = data.optString("message", "");
            if ("confirmed".equals(st)) {
                stopQrPolling();
                if (qrDialog != null && qrDialog.isShowing()) {
                    qrDialog.dismiss();
                }
                Toast2.show(this, msg.isEmpty() ? "豆包登录成功" : msg);
                refreshDoubaoStatusAsync();
            } else if ("scanned".equals(st)) {
                if (qrStatusText != null) {
                    qrStatusText.setText(msg.isEmpty() ? "已扫码，请在手机上点击确认登录" : msg);
                    qrStatusText.setTextColor(Theme.ACCENT);
                }
                ui.postDelayed(qrPollTick, 2000);
            } else if ("refreshed".equals(st)) {
                String nt = data.optString("token", "");
                if (!nt.isEmpty()) activeQrToken = nt;
                renderQrImage(data.optString("qrImage", ""));
                if (qrStatusText != null) {
                    qrStatusText.setText("二维码已自动刷新，请重新扫码");
                    qrStatusText.setTextColor(Theme.TEXT);
                }
                ui.postDelayed(qrPollTick, 2000);
            } else if ("expired".equals(st) || "failed".equals(st)) {
                stopQrPolling();
                if (qrStatusText != null) {
                    qrStatusText.setText(msg.isEmpty() ? "二维码已失效，请点刷新或改用粘贴 Cookie" : msg);
                    qrStatusText.setTextColor(Theme.RED);
                }
            } else {
                ui.postDelayed(qrPollTick, 2000);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA && photoPermPending) {
            photoPermPending = false;
            boolean ok = Perms.hasCamera(this);
            if (photoSwitch != null) {
                syncingPhoto = true;
                photoSwitch.setChecked(ok, false);
                syncingPhoto = false;
            }
            Prefs.setBool(this, "camera.allowPhoto", ok);
            if (!ok) {
                Toast2.show(this, "未授予相机权限，无法开启 AI 拍照");
            }
        }
    }
}
