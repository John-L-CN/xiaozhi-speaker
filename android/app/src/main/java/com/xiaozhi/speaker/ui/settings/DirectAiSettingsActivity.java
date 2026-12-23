package com.xiaozhi.speaker.ui.settings;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.kit.IOSSlider;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SegmentedControl;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 直连 AI 模式设置页：
 * - 运行模式切换（小智 AI / 直连模式）
 * - ASR（豆包 ASR 默认 / 自定义 OpenAI 兼容 API）
 * - LLM（置顶基元律动 TokenRhythm 预设、拉取模型、测试对话、多模态拍照视觉模型）
 * - TTS（逆向豆包 TTS 扫码登录与 Cookie 输入 / 自定义 OpenAI 兼容 API / 系统 TTS）
 * - 连续对话与打断快捷入口
 */
public class DirectAiSettingsActivity extends Activity {

    private static final int REQ_CAMERA = 0x5850;

    private static final String[] PROVIDER_IDS = {
            "tokenrhythm", "deepseek", "qwen", "siliconflow", "ark", "openai", "custom"
    };
    private static final String[] PROVIDER_LABELS = {
            "基元律动 (TokenRhythm)",
            "DeepSeek",
            "通义千问 (DashScope)",
            "硅基流动 (SiliconFlow)",
            "火山方舟 (Ark)",
            "OpenAI",
            "自定义"
    };
    private static final String[] PROVIDER_ENDPOINTS = {
            "https://tokenrhythm.studio/v1",
            "https://api.deepseek.com/v1",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://api.siliconflow.cn/v1",
            "https://ark.cn-beijing.volces.com/api/v3",
            "https://api.openai.com/v1",
            ""
    };
    private static final String[] PROVIDER_MODELS = {
            "gpt-4o-mini",
            "deepseek-chat",
            "qwen-plus",
            "Qwen/Qwen2.5-7B-Instruct",
            "",
            "gpt-4o-mini",
            ""
    };

    private static final String[] EFFORT_IDS = {
            "default", "none", "low", "medium", "high"
    };
    private static final String[] EFFORT_LABELS = {
            "默认（不传，按模型默认）",
            "关闭思考（none，语音响应最快）",
            "低（low）",
            "中（medium）",
            "高（high）"
    };

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Map<String, Runnable> pendingWrites = new HashMap<>();

    private BroadcastReceiver evReceiver;

    // ASR 动态显示容器
    private View asrDoubaoBox;
    private View asrCustomBox;
    private TextView asrTestResult;

    // LLM 输入与状态
    private SettingsRow providerRow;
    private SettingsRow effortRow;
    private EditText llmEndpointEdit;
    private EditText llmApiKeyEdit;
    private EditText llmModelEdit;
    private TextView llmTestResult;
    private IOSSwitch photoSwitch;
    private boolean syncingPhoto;
    private boolean photoPermPending;

    // TTS 动态显示容器与豆包状态
    private View ttsDoubaoBox;
    private View ttsCloudBox;
    private View ttsSystemBox;
    private SettingsRow doubaoStatusRow;
    private SettingsRow doubaoVoiceRow;
    private TextView ttsTestResult;

    // 扫码弹窗状态
    private AlertDialog qrDialog;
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
            sendCmdAsync("doubao_tts_qr_poll", "{\"cmd\":\"doubao_tts_qr_poll\",\"token\":"
                    + JSONObject.quote(activeQrToken) + "}");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        page = new SettingsPage(this, "直连 AI 模式");
        setContentView(page);

        buildModeSection();
        buildAsrSection();
        buildLlmSection();
        buildTtsSection();
        buildDialogSection();

        page.note("直连模式不依赖小智官方云端：默认使用内置豆包 ASR 与逆向豆包 TTS，配合你自己的 OpenAI 兼容大模型，全部 17 项本机控制（音乐/歌单/闹钟/音量/亮度/应用/绘本/拍照）通过 Function Calling 触发。");
        registerEvents();
        refreshDoubaoStatusAsync();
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

    // ---------------------------------------------------------------- 1. 运行模式

    private void buildModeSection() {
        SettingsSection sec = page.section("运行模式");
        boolean direct = !Prefs.getBool(this, "xiaozhi.enabled", true);
        sec.segmentRow(IconDraw.WAVE, "对话模式", new String[]{"小智 AI", "直连模式"},
                direct ? 1 : 0, new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        boolean toDirect = (idx == 1);
                        Prefs.switchAiMode(DirectAiSettingsActivity.this, toDirect);
                        Toast2.show(DirectAiSettingsActivity.this,
                                toDirect ? "已切换为直连模式（已断开小智云端）" : "已切换回小智 AI 模式");
                        if (toDirect) {
                            refreshAsrVisibility();
                            refreshTtsVisibility();
                            refreshDoubaoStatusAsync();
                        }
                    }
                }).subtitle("切入直连模式会自动断开小智 WS");

        SettingsRow xzLink = sec.row(IconDraw.INFO, "小智 AI 设置", "查看激活码、连接状态与小智设备参数", true);
        Ui.clickable(xzLink, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(DirectAiSettingsActivity.this, XiaozhiSettingsActivity.class));
            }
        });
    }

    // ---------------------------------------------------------------- 2. ASR

    private void buildAsrSection() {
        SettingsSection sec = page.section("语音识别（ASR）");
        String prov = Prefs.getString(this, "asr.provider", "doubao");
        boolean isDoubao = !"openai".equalsIgnoreCase(prov);

        sec.segmentRow(IconDraw.MIC, "识别引擎", new String[]{"豆包 ASR", "自定义 API"},
                isDoubao ? 0 : 1, new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        Prefs.setString(DirectAiSettingsActivity.this, "asr.provider", idx == 0 ? "doubao" : "openai");
                        refreshAsrVisibility();
                    }
                }).subtitle("默认使用内置逆向豆包输入法 ASR（免配置）");

        // 豆包 ASR 项
        LinearLayout dbCol = Ui.column(this);
        IOSSwitch orgSw = new IOSSwitch(this);
        orgSw.setChecked(Prefs.getBool(this, "asr.doubaoOrganize", true), false);
        orgSw.setOnCheckedChange(new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                Prefs.setBool(DirectAiSettingsActivity.this, "asr.doubaoOrganize", checked);
            }
        });
        SettingsRow orgRow = new SettingsRow(this, IconDraw.INFO, "智能文字整理", "识别后自动纠错与补全标点", false);
        orgRow.right(orgSw);
        dbCol.addView(orgRow);
        asrDoubaoBox = dbCol;
        sec.addFull(dbCol);

        // 自定义 OpenAI ASR 项
        LinearLayout cusCol = Ui.column(this);
        addInput(cusCol, "ASR API 地址", "asr.endpoint", "https://api.openai.com/v1", false);
        addInput(cusCol, "ASR API Key", "asr.apiKey", "sk-...", true);
        addInput(cusCol, "识别模型", "asr.model", "whisper-1", false);
        addInput(cusCol, "语言代码", "asr.language", "zh", false);
        asrCustomBox = cusCol;
        sec.addFull(cusCol);

        // 测试识别
        asrTestResult = buildActionRow(sec, "测试语音识别", new Runnable() {
            @Override
            public void run() {
                flushWrites();
                asrTestResult.setText("正在测试 ASR 连通性…");
                asrTestResult.setTextColor(Theme.TEXT_DIM);
                sendCmdAsync("test_asr", "{\"cmd\":\"test_asr\"}");
            }
        });

        refreshAsrVisibility();
    }

    private void refreshAsrVisibility() {
        boolean isDoubao = !"openai".equalsIgnoreCase(Prefs.getString(this, "asr.provider", "doubao"));
        if (asrDoubaoBox != null) {
            asrDoubaoBox.setVisibility(isDoubao ? View.VISIBLE : View.GONE);
        }
        if (asrCustomBox != null) {
            asrCustomBox.setVisibility(isDoubao ? View.GONE : View.VISIBLE);
        }
    }

    // ---------------------------------------------------------------- 3. LLM

    private void buildLlmSection() {
        SettingsSection sec = page.section("大模型（LLM）");
        String curProv = Prefs.getString(this, "llm.provider", "tokenrhythm");
        providerRow = sec.row(IconDraw.WAVE, "服务商预设", providerLabelOf(curProv), true);
        Ui.clickable(providerRow, new Runnable() {
            @Override
            public void run() {
                showProviderPicker();
            }
        });

        LinearLayout box = Ui.column(this);
        llmEndpointEdit = addInput(box, "API 地址（Endpoint）", "llm.endpoint",
                "https://tokenrhythm.studio/v1", false);
        llmApiKeyEdit = addInput(box, "API Key", "llm.apiKey", "sk-...", true);
        llmModelEdit = addInput(box, "模型名称（Model）", "llm.model", "gpt-4o-mini", false);
        addInput(box, "系统提示词", "llm.systemPrompt", "你是小智，一台智能音箱…", false);
        addNumberInput(box, "最大输出 Token", "llm.maxTokens", "300", true);
        addNumberInput(box, "采样温度（0.0 ~ 2.0）", "llm.temperature", "0.6", false);
        sec.addFull(box);

        String curEffort = Prefs.getString(this, "llm.reasoningEffort", "default");
        effortRow = sec.row(IconDraw.INFO, "思考等级（reasoning_effort）", effortLabelOf(curEffort), true);
        Ui.clickable(effortRow, new Runnable() {
            @Override
            public void run() {
                showEffortPicker();
            }
        });

        SettingsRow fetchRow = sec.row(IconDraw.INFO, "拉取可用模型列表", "请求 GET /models 并弹出列表选择", true);
        Ui.clickable(fetchRow, new Runnable() {
            @Override
            public void run() {
                flushWrites();
                String ep = llmEndpointEdit.getText().toString().trim();
                String key = llmApiKeyEdit.getText().toString().trim();
                if (ep.isEmpty()) {
                    Toast2.show(DirectAiSettingsActivity.this, "请先填写 LLM API 地址");
                    return;
                }
                llmTestResult.setText("正在拉取模型列表…");
                llmTestResult.setTextColor(Theme.TEXT_DIM);
                try {
                    JSONObject cmd = new JSONObject();
                    cmd.put("cmd", "list_llm_models");
                    cmd.put("endpoint", ep);
                    cmd.put("apiKey", key);
                    sendCmdAsync("list_llm_models", cmd.toString());
                } catch (Throwable ignored) {
                }
            }
        });

        llmTestResult = buildActionRow(sec, "测试大模型对话", new Runnable() {
            @Override
            public void run() {
                flushWrites();
                llmTestResult.setText("正在请求模型回复…");
                llmTestResult.setTextColor(Theme.TEXT_DIM);
                sendCmdAsync("test_llm", "{\"cmd\":\"test_llm\"}");
            }
        });

        // 视觉 / 拍照子项
        SettingsSection vis = page.section("视觉与 AI 拍照（直连多模态）");
        photoSwitch = new IOSSwitch(this);
        photoSwitch.setChecked(Prefs.getBool(this, "xiaozhi.allowPhoto", false), false);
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
                Prefs.setBool(DirectAiSettingsActivity.this, "xiaozhi.allowPhoto", checked);
            }
        });
        vis.row(IconDraw.PHOTO, "允许 AI 拍照", "开启后大模型可调用摄像头识图（复用主模型或下方视觉模型）", false)
                .right(photoSwitch);

        LinearLayout vBox = Ui.column(this);
        addInput(vBox, "视觉模型地址（留空复用主 LLM）", "llm.visionEndpoint", "", false);
        addInput(vBox, "视觉 API Key（留空复用主 LLM）", "llm.visionApiKey", "", true);
        addInput(vBox, "视觉模型名（留空复用主 LLM）", "llm.visionModel", "gpt-4o", false);
        vis.addFull(vBox);
    }

    private String effortLabelOf(String id) {
        for (int i = 0; i < EFFORT_IDS.length; i++) {
            if (EFFORT_IDS[i].equalsIgnoreCase(id)) {
                return EFFORT_LABELS[i];
            }
        }
        return EFFORT_LABELS[0];
    }

    private void showEffortPicker() {
        new AlertDialog.Builder(this)
                .setTitle("选择模型思考等级")
                .setItems(EFFORT_LABELS, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which < 0 || which >= EFFORT_IDS.length) {
                            return;
                        }
                        Prefs.setString(DirectAiSettingsActivity.this, "llm.reasoningEffort", EFFORT_IDS[which]);
                        if (effortRow != null) {
                            effortRow.subtitle(EFFORT_LABELS[which]);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String providerLabelOf(String id) {
        for (int i = 0; i < PROVIDER_IDS.length; i++) {
            if (PROVIDER_IDS[i].equalsIgnoreCase(id)) {
                return PROVIDER_LABELS[i];
            }
        }
        return "自定义";
    }

    private void showProviderPicker() {
        new AlertDialog.Builder(this)
                .setTitle("选择 LLM 服务商预设")
                .setItems(PROVIDER_LABELS, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which < 0 || which >= PROVIDER_IDS.length) {
                            return;
                        }
                        String id = PROVIDER_IDS[which];
                        Prefs.setString(DirectAiSettingsActivity.this, "llm.provider", id);
                        providerRow.subtitle(PROVIDER_LABELS[which]);
                        if (!PROVIDER_ENDPOINTS[which].isEmpty()) {
                            llmEndpointEdit.setText(PROVIDER_ENDPOINTS[which]);
                            Prefs.setString(DirectAiSettingsActivity.this, "llm.endpoint", PROVIDER_ENDPOINTS[which]);
                        }
                        if (!PROVIDER_MODELS[which].isEmpty()) {
                            llmModelEdit.setText(PROVIDER_MODELS[which]);
                            Prefs.setString(DirectAiSettingsActivity.this, "llm.model", PROVIDER_MODELS[which]);
                        }
                        Toast2.show(DirectAiSettingsActivity.this, "已应用预设：" + PROVIDER_LABELS[which]);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------- 4. TTS

    private void buildTtsSection() {
        SettingsSection sec = page.section("语音合成（TTS）");
        String eng = Prefs.getString(this, "tts.engine", "doubao");
        int sel = "doubao".equalsIgnoreCase(eng) ? 0 : ("cloud".equalsIgnoreCase(eng) ? 1 : 2);

        sec.segmentRow(IconDraw.SPEAKER, "合成引擎", new String[]{"豆包 TTS", "自定义 API", "系统 TTS"},
                sel, new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        String e = idx == 0 ? "doubao" : (idx == 1 ? "cloud" : "system");
                        Prefs.setString(DirectAiSettingsActivity.this, "tts.engine", e);
                        refreshTtsVisibility();
                    }
                }).subtitle("默认逆向豆包 TTS，异常时自动回退系统 TTS");

        // 豆包 TTS 区域
        LinearLayout dbCol = Ui.column(this);
        doubaoStatusRow = new SettingsRow(this, IconDraw.INFO, "豆包登录状态", "查询中…", false);
        dbCol.addView(doubaoStatusRow);

        LinearLayout btnRow = Ui.row(this);
        btnRow.setPadding(Ui.dp(14), Ui.dp(6), Ui.dp(14), Ui.dp(10));
        TextView qrBtn = makePillButton("扫码登录", Theme.ACCENT);
        Ui.clickable(qrBtn, new Runnable() {
            @Override
            public void run() {
                openQrLoginDialog();
            }
        });
        TextView cookieBtn = makePillButton("输入 Cookie", Theme.TEXT_DIM);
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
                        CoreBridge.request("{\"cmd\":\"doubao_tts_logout\"}");
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                Toast2.show(DirectAiSettingsActivity.this, "已清除豆包 TTS 登录凭据");
                                refreshDoubaoStatusAsync();
                            }
                        });
                    }
                });
            }
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = Ui.dp(8);
        btnRow.addView(qrBtn, lp1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.rightMargin = Ui.dp(8);
        btnRow.addView(cookieBtn, lp2);
        btnRow.addView(logoutBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        dbCol.addView(btnRow);

        doubaoVoiceRow = new SettingsRow(this, IconDraw.SPEAKER, "豆包音色",
                Prefs.getString(this, "tts.doubaoVoice", "zh_female_wenroutaozi_uranus_bigtts"), true);
        Ui.clickable(doubaoVoiceRow, new Runnable() {
            @Override
            public void run() {
                showDoubaoVoicePicker();
            }
        });
        dbCol.addView(doubaoVoiceRow);

        float dbSpeed = Prefs.getFloat(this, "tts.doubaoSpeed", 1.0f);
        final SettingsRow dbSpeedRow = new SettingsRow(this, IconDraw.SPEAKER, "豆包语速",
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

        // 自定义 OpenAI TTS 区域
        LinearLayout clCol = Ui.column(this);
        addInput(clCol, "TTS API 地址", "tts.endpoint", "https://api.openai.com/v1", false);
        addInput(clCol, "TTS API Key", "tts.apiKey", "sk-...", true);
        addInput(clCol, "模型（Model）", "tts.model", "tts-1", false);
        addInput(clCol, "音色（Voice）", "tts.voice", "alloy", false);
        addNumberInput(clCol, "语速（0.25 ~ 4.0）", "tts.speed", "1.0", false);
        ttsCloudBox = clCol;
        sec.addFull(clCol);

        // 系统 TTS 区域
        LinearLayout sysCol = Ui.column(this);
        float sysRate = Prefs.getFloat(this, "tts.rate", 0.5f);
        final SettingsRow sysRateRow = new SettingsRow(this, IconDraw.SPEAKER, "系统 TTS 语速",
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

        ttsTestResult = buildActionRow(sec, "试听播报", new Runnable() {
            @Override
            public void run() {
                flushWrites();
                ttsTestResult.setText("正在合成试听语…");
                ttsTestResult.setTextColor(Theme.TEXT_DIM);
                sendCmdAsync("test_tts", "{\"cmd\":\"test_tts\",\"text\":\"你好，我是直连模式的小智音箱，很高兴为你服务。\"}");
            }
        });

        refreshTtsVisibility();
    }

    private void refreshTtsVisibility() {
        String eng = Prefs.getString(this, "tts.engine", "doubao");
        if (ttsDoubaoBox != null) {
            ttsDoubaoBox.setVisibility("doubao".equalsIgnoreCase(eng) ? View.VISIBLE : View.GONE);
        }
        if (ttsCloudBox != null) {
            ttsCloudBox.setVisibility("cloud".equalsIgnoreCase(eng) ? View.VISIBLE : View.GONE);
        }
        if (ttsSystemBox != null) {
            ttsSystemBox.setVisibility("system".equalsIgnoreCase(eng) ? View.VISIBLE : View.GONE);
        }
    }

    private void refreshDoubaoStatusAsync() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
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
                                    ? ("已登录 · " + (fHint.isEmpty() ? "凭据有效" : fHint))
                                    : "未登录（请先扫码登录或输入 Cookie）");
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
        root.setPadding(Ui.dp(20), Ui.dp(16), Ui.dp(20), Ui.dp(10));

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

        qrDialog = new AlertDialog.Builder(this)
                .setTitle("豆包扫码登录")
                .setView(root)
                .setNeutralButton("刷新二维码", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        // 点击后重新弹窗刷新
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                openQrLoginDialog();
                            }
                        });
                    }
                })
                .setNegativeButton("关闭", null)
                .create();
        qrDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                stopQrPolling();
            }
        });
        qrDialog.show();

        sendCmdAsync("doubao_tts_qr_start", "{\"cmd\":\"doubao_tts_qr_start\"}");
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
        final EditText input = new EditText(this);
        input.setHint("粘贴豆包网页版 Cookie（含 sessionid / sid_tt 等）");
        input.setMinLines(4);
        input.setMaxLines(8);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        int pad = Ui.dp(14);
        input.setPadding(pad, pad, pad, pad);

        new AlertDialog.Builder(this)
                .setTitle("手动输入豆包 Cookie")
                .setView(input)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final String raw = input.getText().toString().trim();
                        if (raw.isEmpty()) {
                            Toast2.show(DirectAiSettingsActivity.this, "Cookie 不能为空");
                            return;
                        }
                        bg.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    JSONObject req = new JSONObject();
                                    req.put("cmd", "doubao_tts_set_cookie");
                                    req.put("cookie", raw);
                                    String resp = CoreBridge.request(req.toString());
                                    final JSONObject o = new JSONObject(resp);
                                    final boolean ok = o.optBoolean("ok", false);
                                    final String msg = ok
                                            ? "Cookie 已保存：" + o.optString("accountHint", "")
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
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showDoubaoVoicePicker() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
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
                            Toast2.show(DirectAiSettingsActivity.this, "无法读取音色列表");
                            return;
                        }
                        new AlertDialog.Builder(DirectAiSettingsActivity.this)
                                .setTitle("选择豆包音色")
                                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialog, int which) {
                                        String sid = styleIds.get(which);
                                        Prefs.setString(DirectAiSettingsActivity.this, "tts.doubaoVoice", sid);
                                        if (doubaoVoiceRow != null) {
                                            doubaoVoiceRow.subtitle(labels.get(which) + " · " + sid);
                                        }
                                    }
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 5. 连续对话与打断

    private void buildDialogSection() {
        SettingsSection sec = page.section("连续对话与打断");
        sec.switchRow(IconDraw.INTERRUPT, "连续对话", "播报完自动等待追问，无需重复唤醒",
                Prefs.getBool(this, "dialog.continuous", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(DirectAiSettingsActivity.this, "dialog.continuous", checked);
                    }
                });

        SettingsRow moreRow = sec.row(IconDraw.INTERRUPT, "更多打断与追问设置", "追问等待时长、打断模式与回声保护", true);
        Ui.clickable(moreRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(DirectAiSettingsActivity.this, InterruptSettingsActivity.class));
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

    private void sendCmdAsync(final String tag, final String jsonCmd) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                CoreBridge.request(jsonCmd);
            }
        });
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
                    if (data == null) data = new JSONObject();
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
            asrTestResult.setText(reply.isEmpty() ? (ok ? "测试成功" : "测试失败") : reply);
            asrTestResult.setTextColor(ok ? Theme.GREEN : Theme.RED);
        } else if ("test_llm".equals(cmd) && llmTestResult != null) {
            llmTestResult.setText(reply.isEmpty() ? (ok ? "连接成功" : "连接失败") : reply);
            llmTestResult.setTextColor(ok ? Theme.GREEN : Theme.RED);
        } else if ("test_tts".equals(cmd) && ttsTestResult != null) {
            ttsTestResult.setText(reply.isEmpty() ? (ok ? "播报已启动" : "合成失败") : reply);
            ttsTestResult.setTextColor(ok ? Theme.GREEN : Theme.RED);
        } else if ("list_llm_models".equals(cmd)) {
            if (!ok) {
                if (llmTestResult != null) {
                    llmTestResult.setText(reply.isEmpty() ? "拉取模型失败" : reply);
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
                llmTestResult.setText("共拉取 " + list.size() + " 个模型");
                llmTestResult.setTextColor(Theme.GREEN);
            }
            if (list.isEmpty()) {
                Toast2.show(this, "接口返回模型列表为空");
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("选择模型（共 " + list.size() + " 个）")
                    .setItems(list.toArray(new String[0]), new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            String chosen = list.get(which);
                            if (llmModelEdit != null) {
                                llmModelEdit.setText(chosen);
                            }
                            Prefs.setString(DirectAiSettingsActivity.this, "llm.model", chosen);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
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
                qrStatusText.setText("请使用手机豆包或抖音 App 扫码登录");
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
                    qrStatusText.setText(reply.isEmpty() ? "轮询失败，请重试" : reply);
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
                    qrStatusText.setText(msg.isEmpty() ? "已扫码，请在手机确认登录" : msg);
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
                    qrStatusText.setText(msg.isEmpty() ? "二维码已失效，请刷新或改用输入 Cookie" : msg);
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
            Prefs.setBool(this, "xiaozhi.allowPhoto", ok);
            if (!ok) {
                Toast2.show(this, "未授予相机权限，无法开启 AI 拍照");
            }
        }
    }
}
