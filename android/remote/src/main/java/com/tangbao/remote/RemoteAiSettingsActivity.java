package com.tangbao.remote;

import android.os.Bundle;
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

import org.json.JSONObject;

/** 远程音箱「AI 对话服务」原生设置页。 */
public class RemoteAiSettingsActivity extends RemoteBaseActivity {

    private static final String[] PROVIDER_IDS = {
            "doubao_web", "deepseek_web", "deepseek", "qwen", "siliconflow", "ark", "tokenrhythm", "openai", "custom"
    };
    private static final String[] PROVIDER_LABELS = {
            "豆包网页版（逆向 · 与语音共用 Cookie）", "DeepSeek 网页版（逆向 · Token）", "DeepSeek 官方 API",
            "通义千问（阿里云）", "硅基流动（SiliconFlow）", "火山方舟（字节跳动）", "基元律动（TokenRhythm）",
            "OpenAI", "其他 / 自定义地址"
    };
    private static final String[] PROVIDER_ENDPOINTS = {
            "", "", "https://api.deepseek.com/v1", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "https://api.siliconflow.cn/v1", "https://ark.cn-beijing.volces.com/api/v3",
            "https://tokenrhythm.studio/v1", "https://api.openai.com/v1", ""
    };
    private static final String[] PROVIDER_MODELS = {
            "doubao-fast", "deepseek-web", "deepseek-chat", "qwen-plus", "Qwen/Qwen2.5-7B-Instruct",
            "", "gpt-4o-mini", "gpt-4o-mini", ""
    };
    private static final String[] EFFORT_IDS = {"default", "none", "low", "medium", "high"};
    private static final String[] EFFORT_LABELS = {
            "模型默认", "关闭思考（默认 · 最快）", "轻度思考（low）", "中度思考（medium）", "深度思考（high）"
    };

    private SettingsRow providerRow;
    private SettingsRow apiKeyRow;
    private SettingsRow modelRow;
    private SettingsSection paramSec;
    private SettingsRow doubaoStatusRow;
    private SettingsRow visionStatusRow;
    private String visionLabel = "";
    private SettingsRow testLlmRow;
    private boolean doubaoLoggedIn;
    private String doubaoHint = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SettingsPage p = newPage("AI 对话服务");

        SettingsSection llmSec = p.section("大模型服务");
        providerRow = llmSec.row(IconDraw.WAVE, "服务商", null, true);
        providerRow.iconColor(Theme.ACCENT);
        Ui.clickable(providerRow, new Runnable() {
            @Override
            public void run() {
                showProviderPicker();
            }
        });
        apiKeyRow = llmSec.row(IconDraw.KEY, "API Key / 登录 Token", null, true);
        apiKeyRow.iconColor(Theme.ACCENT);
        Ui.clickable(apiKeyRow, new Runnable() {
            @Override
            public void run() {
                openApiKeyDialog();
            }
        });
        modelRow = llmSec.row(IconDraw.LIST, "对话模型", null, true);
        modelRow.iconColor(Theme.PURPLE);
        Ui.clickable(modelRow, new Runnable() {
            @Override
            public void run() {
                String cur = sectionOf(cfg, "llm").optString("model", "");
                AppDialog.input(RemoteAiSettingsActivity.this, "对话模型", "豆包如 doubao-fast，DeepSeek 网页为 deepseek-web",
                        "模型名", cur, InputType.TYPE_CLASS_TEXT, 0, false, "保存",
                        new AppDialog.OnSubmit() {
                            @Override
                            public boolean onSubmit(String text) {
                                String v = text.trim();
                                if (v.isEmpty()) return false;
                                try {
                                    patchConfig("llm", new JSONObject().put("model", v), "模型已保存");
                                } catch (Throwable ignored) {}
                                return true;
                            }
                        });
            }
        });

        SettingsRow dsPush = llmSec.row(IconDraw.BOLT, "推送助手抓到的 DeepSeek Token", "一键写入这台音箱并可切到 DeepSeek 网页版", true);
        dsPush.iconColor(Theme.GREEN);
        Ui.clickable(dsPush, new Runnable() {
            @Override
            public void run() {
                String t = CredentialParser.parseDeepSeekToken(RemoteSession.getCapturedToken(RemoteAiSettingsActivity.this));
                if (t.isEmpty()) {
                    Toast2.show(RemoteAiSettingsActivity.this, "还没有抓到的 Token，可去「Cookie 与 Token」抓取，或点上方手动输入");
                    return;
                }
                pushTokenAsync(t);
            }
        });

        paramSec = p.section("对话参数");

        SettingsSection dbSec = p.section("豆包登录凭据（对话与语音共用）");
        doubaoStatusRow = dbSec.row(IconDraw.SPEAKER, "豆包登录状态", "查询中…", false);
        SettingsRow pushCookieRow = dbSec.row(IconDraw.BOLT, "推送助手抓到的豆包 Cookie", "一键写入这台音箱", true);
        pushCookieRow.iconColor(Theme.GREEN);
        Ui.clickable(pushCookieRow, new Runnable() {
            @Override
            public void run() {
                String c = CredentialParser.extractDoubaoCookie(RemoteSession.getCapturedCookie(RemoteAiSettingsActivity.this));
                if (c.isEmpty()) {
                    Toast2.show(RemoteAiSettingsActivity.this, "助手里还没有抓到豆包 Cookie，请点下方手动粘贴");
                    return;
                }
                pushCookieAsync(c);
            }
        });
        SettingsRow manualCookieRow = dbSec.row(IconDraw.TEXT, "手动粘贴豆包 Cookie 到此音箱", null, true);
        Ui.clickable(manualCookieRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.input(RemoteAiSettingsActivity.this, "粘贴豆包 Cookie", "写入后音箱对话与语音立即使用",
                        "粘贴 Cookie", "", InputType.TYPE_CLASS_TEXT, 3, true, "写入音箱",
                        new AppDialog.OnSubmit() {
                            @Override
                            public boolean onSubmit(String text) {
                                String c = CredentialParser.extractDoubaoCookie(text);
                                if (c.isEmpty()) { Toast2.show(RemoteAiSettingsActivity.this, "未识别到 Cookie"); return false; }
                                pushCookieAsync(c);
                                return true;
                            }
                        });
            }
        });
        SettingsRow logoutRow = dbSec.row(IconDraw.TRASH, "退出音箱上的豆包账号", null, false);
        logoutRow.iconColor(Theme.RED);
        Ui.clickable(logoutRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.confirmDanger(RemoteAiSettingsActivity.this, "退出豆包登录", "确定清除这台音箱上的豆包 Cookie？", "退出",
                        new Runnable() {
                            @Override
                            public void run() {
                                bg.execute(new Runnable() {
                                    @Override
                                    public void run() {
                                        try { api.doubaoLogout(); } catch (Throwable ignored) {}
                                        RemoteSession.setCapturedCookie(RemoteAiSettingsActivity.this, "");
                                        refreshDoubaoStatus();
                                    }
                                });
                            }
                        });
            }
        });

        SettingsSection visionSec = p.section("图片接收服务");
        visionStatusRow = visionSec.row(IconDraw.PHOTO, "实际图片接收服务", "查询中…", false);
        p.note("显示照片实际发送到的服务；在音箱或网页关闭「允许 AI 拍照」后不会再上传。");

        testLlmRow = p.section("连通性测试").row(IconDraw.BOLT, "测试能否对话", "向音箱当前大模型发一句「你好」", true);
        testLlmRow.iconColor(Theme.ACCENT);
        Ui.clickable(testLlmRow, new Runnable() {
            @Override
            public void run() {
                runLlmTest();
            }
        });
        p.note("修改直接通过局域网写入音箱并实时生效。");
        refreshStatusTexts();
        loadConfig(null);
        refreshDoubaoStatus();
    }

    @Override
    protected void bindRows() {
        refreshStatusTexts();
        refreshParamSection();
        refreshVisionStatus();
    }

    private void refreshVisionStatus() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject v = api.getVisionStatus();
                    visionLabel = v.optString("label", "");
                } catch (Throwable t) {
                    visionLabel = "无法读取图片接收服务状态";
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (visionStatusRow != null) {
                            visionStatusRow.subtitle(visionLabel.isEmpty() ? "未知" : visionLabel);
                        }
                    }
                });
            }
        });
    }

    private void refreshStatusTexts() {
        JSONObject llm = sectionOf(cfg, "llm");
        providerRow.subtitle(providerLabel(llm.optString("provider", "doubao_web")));
        String key = llm.optString("apiKey", "");
        apiKeyRow.subtitle(key.isEmpty() ? "未设置 · 点击输入" : "已设置 · 共 " + key.length() + " 字符（已隐藏） · 点击修改");
        modelRow.subtitle(llm.optString("model", "") + " · 点击修改");
        if (doubaoLoggedIn) {
            doubaoStatusRow.subtitle("已登录 · " + (doubaoHint.isEmpty() ? "凭据有效" : doubaoHint));
            doubaoStatusRow.iconColor(Theme.GREEN);
        } else {
            doubaoStatusRow.subtitle("未登录 · 可推送助手 Cookie 或手动粘贴");
        }
    }

    private void refreshParamSection() {
        JSONObject llm = sectionOf(cfg, "llm");
        paramSec.clearRows();
        String eff = llm.optString("reasoningEffort", "none");
        int ei = Math.max(0, indexOf(EFFORT_IDS, eff));
        SettingsRow effortRow = paramSec.row(IconDraw.INFO, "思考深度", EFFORT_LABELS[ei], true);
        Ui.clickable(effortRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.pick(RemoteAiSettingsActivity.this, "选择思考深度", EFFORT_LABELS,
                        Math.max(0, indexOf(EFFORT_IDS, sectionOf(cfg, "llm").optString("reasoningEffort", "none"))),
                        new AppDialog.OnPick() {
                            @Override
                            public void onPick(int which) {
                                try {
                                    patchConfig("llm", new JSONObject().put("reasoningEffort", EFFORT_IDS[which]), "思考深度已更新");
                                } catch (Throwable ignored) {}
                            }
                        });
            }
        });
        paramSec.switchRow(IconDraw.HEART, "长期记忆", "音箱记住重要偏好", llm.optBoolean("memoryEnabled", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        if (!binding) try {
                            patchConfig("llm", new JSONObject().put("memoryEnabled", checked), null);
                        } catch (Throwable ignored) {}
                    }
                });
        paramSec.switchRow(IconDraw.CLOUD, "联网搜索", "模型回答时联网查询实时信息", llm.optBoolean("webSearchEnabled", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        if (!binding) try {
                            patchConfig("llm", new JSONObject().put("webSearchEnabled", checked), null);
                        } catch (Throwable ignored) {}
                    }
                });
    }

    private void showProviderPicker() {
        AppDialog.pick(this, "选择 AI 服务商", PROVIDER_LABELS,
                Math.max(0, indexOf(PROVIDER_IDS, sectionOf(cfg, "llm").optString("provider", "doubao_web"))),
                new AppDialog.OnPick() {
                    @Override
                    public void onPick(int which) {
                        try {
                            JSONObject p = new JSONObject().put("provider", PROVIDER_IDS[which]);
                            if ("doubao_web".equals(PROVIDER_IDS[which]) || "deepseek_web".equals(PROVIDER_IDS[which])) {
                                p.put("endpoint", "");
                            } else if (!PROVIDER_ENDPOINTS[which].isEmpty()) {
                                p.put("endpoint", PROVIDER_ENDPOINTS[which]);
                            }
                            if (!PROVIDER_MODELS[which].isEmpty()) p.put("model", PROVIDER_MODELS[which]);
                            patchConfig("llm", p, "已切换服务商");
                        } catch (Throwable ignored) {}
                    }
                });
    }

    private void openApiKeyDialog() {
        AppDialog.input(this, "API Key / 登录 Token", "DeepSeek 网页版粘贴 userToken（兼容 JSON），官方 API 填 sk-...",
                "输入密钥或 Token", "", InputType.TYPE_CLASS_TEXT, 2, true, "保存",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        String v = text.trim();
                        if (v.startsWith("{")) {
                            try { v = new JSONObject(v).optString("value", v).trim(); } catch (Throwable ignored) {}
                        }
                        if (v.isEmpty()) return false;
                        try {
                            patchConfig("llm", new JSONObject().put("apiKey", v), "Token 已保存");
                        } catch (Throwable t) {
                            return false;
                        }
                        return true;
                    }
                });
    }

    private void pushTokenAsync(final String token) {
        Toast2.show(this, "正在推送 DeepSeek Token…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    api.pushDeepSeekToken(token, true);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            RemoteSession.setCapturedToken(RemoteAiSettingsActivity.this, token);
                            Toast2.show(RemoteAiSettingsActivity.this, "DeepSeek Token 已写入音箱");
                            loadConfig(null);
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            handleError(t, new Runnable() {
                                @Override
                                public void run() {
                                    pushTokenAsync(token);
                                }
                            });
                        }
                    });
                }
            }
        });
    }

    private void pushCookieAsync(final String cookie) {
        doubaoStatusRow.subtitle("正在写入豆包 Cookie…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject r = api.setDoubaoCookie(cookie);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            RemoteSession.setCapturedCookie(RemoteAiSettingsActivity.this, cookie);
                            doubaoLoggedIn = r.optBoolean("loggedIn", true);
                            doubaoHint = r.optString("accountHint", "");
                            runBound(null);
                            Toast2.show(RemoteAiSettingsActivity.this, "豆包 Cookie 已写入音箱");
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            refreshDoubaoStatus();
                            handleError(t, new Runnable() {
                                @Override
                                public void run() {
                                    pushCookieAsync(cookie);
                                }
                            });
                        }
                    });
                }
            }
        });
    }

    private void refreshDoubaoStatus() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject o = api.doubaoStatus();
                    doubaoLoggedIn = o.optBoolean("loggedIn", false);
                    doubaoHint = o.optString("accountHint", "");
                } catch (Throwable ignored) {}
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        runBound(null);
                    }
                });
            }
        });
    }

    private void runLlmTest() {
        testLlmRow.subtitle("正在测试对话…");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String reply;
                boolean ok;
                try {
                    JSONObject r = api.testLlm();
                    ok = r.optBoolean("ok", true);
                    reply = r.optString("reply", r.optString("msg", ok ? "连接成功" : "测试失败"));
                } catch (Throwable t) {
                    ok = false;
                    reply = t.getMessage();
                }
                final String fReply = reply;
                final boolean fOk = ok;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        testLlmRow.subtitle((fOk ? "通过：" : "失败：") + fReply);
                        testLlmRow.iconColor(fOk ? Theme.GREEN : Theme.RED);
                    }
                });
            }
        });
    }

    private static int indexOf(String[] ids, String cur) {
        if (ids != null && cur != null) {
            for (int i = 0; i < ids.length; i++) if (ids[i].equalsIgnoreCase(cur)) return i;
        }
        return -1;
    }

    private static String providerLabel(String id) {
        int idx = indexOf(PROVIDER_IDS, id);
        return idx >= 0 ? PROVIDER_LABELS[idx] : id;
    }
}
