package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsRow;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Ui;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 关于与自检：应用/Rust 核心版本、模板数、设备信息，以及隐私与开源许可说明。
 */
public class AboutActivity extends Activity {

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private SettingsRow coreRow;
    private SettingsRow templatesRow;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "关于与自检");
        setContentView(page);

        buildVersion();
        buildDevice();
        buildPrivacy();
        buildLicense();

        page.note("本地仅跑轻量 3 组唤醒词检测与 VAD，日常唤醒不上传音频；对话识别与回复由小智 AI 云端负责。");

        loadCore();
    }

    /** 把一段固定文本交给核心的技能解析（无麦克风环境下的验证入口）。 */
    private void sendTextCommand(final String text) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject req = new JSONObject();
                    req.put("cmd", "simulate_text");
                    req.put("text", text);
                    final String r = CoreBridge.request(req.toString());
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            com.xiaozhi.speaker.ui.kit.Toast2.show(AboutActivity.this,
                                    r.contains("\"local\":true") ? "已执行本地技能" : "已转交云端");
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** 旧版自由输入（保留给键盘环境）。 */
    private void showTextCommand() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("例如：倒计时十分钟");
        input.setTextColor(Theme.TEXT);
        input.setHintTextColor(Theme.TEXT_FAINT);
        input.setSingleLine(true);
        int pad = Ui.dp(18);
        input.setPadding(pad, pad, pad, pad);
        new android.app.AlertDialog.Builder(this)
                .setTitle("文字指令")
                .setView(input)
                .setPositiveButton("发送", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        final String text = input.getText().toString().trim();
                        if (text.isEmpty()) {
                            return;
                        }
                        bg.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    JSONObject req = new JSONObject();
                                    req.put("cmd", "simulate_text");
                                    req.put("text", text);
                                    final String r = CoreBridge.request(req.toString());
                                    ui.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            com.xiaozhi.speaker.ui.kit.Toast2.show(AboutActivity.this,
                                                    r.contains("\"local\":true") ? "已执行本地技能" : "已转交云端");
                                        }
                                    });
                                } catch (Exception ignored) {
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    protected void onDestroy() {
        bg.shutdownNow();
        super.onDestroy();
    }

    private void buildVersion() {
        SettingsSection sec = page.section("版本");
        sec.row(IconDraw.INFO, "应用版本", null, false).value(appVersion());
        coreRow = sec.row(IconDraw.BOLT, "Rust 核心", "本地推理与语音链路", false);
        coreRow.value("读取中…");
        templatesRow = sec.row(IconDraw.SPEAKER, "唤醒模板", "已录制的唤醒词数量", false);
        templatesRow.value("读取中…");
    }

    private String appVersion() {
        String name = "1.0.0";
        long code = 1;
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi.versionName != null) {
                name = pi.versionName;
            }
            code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Throwable ignored) {
        }
        return name + " (" + code + ")";
    }

    private void buildDevice() {
        SettingsSection sec = page.section("设备");
        sec.row(IconDraw.SPEAKER, "型号", null, false).value(Build.MODEL == null ? "未知" : Build.MODEL);
        sec.row(IconDraw.INFO, "系统版本", null, false)
                .value("Android " + Build.VERSION.RELEASE + " · API " + Build.VERSION.SDK_INT);
        sec.row(IconDraw.GEAR, "CPU 架构", null, false).value(abi());
        sec.row(IconDraw.LIST, "设备名", null, false)
                .value(Build.DEVICE == null ? "未知" : Build.DEVICE);
    }

    private String abi() {
        try {
            if (Build.VERSION.SDK_INT >= 21 && Build.SUPPORTED_ABIS != null
                    && Build.SUPPORTED_ABIS.length > 0) {
                return Build.SUPPORTED_ABIS[0];
            }
            return Build.CPU_ABI == null ? "未知" : Build.CPU_ABI;
        } catch (Throwable t) {
            return "未知";
        }
    }

    private void buildPrivacy() {
        SettingsSection sec = page.section("隐私");
        sec.row(IconDraw.MIC, "唤醒判断全在本机",
                "麦克风数据只送到本地 Rust 核心比对模板，不上传", false);
        sec.row(IconDraw.CLOUD, "云端只收唤醒后的那一轮",
                "只有被唤醒之后，这一轮对话的录音才发给你自己配的 ASR / LLM / TTS", false);
        sec.row(IconDraw.WEATHER_SUN, "天气查询不带设备标识",
                "只把城市或坐标发给 Open-Meteo 公开接口", false);
        page.note("端点与密钥只存在本机配置里；应用不含任何第三方统计、广告或推送 SDK。");
    }

    private void buildLicense() {
        // ---- 调试：文字指令（无麦克风环境 / 现场排障用）----
        SettingsSection dbg = page.section("调试 · 文字指令");
        String[] presets = {
                "倒计时十分钟",
                "播放周杰伦的晴天",
                "音量大一点",
                "今天天气怎么样",
        };
        for (final String preset : presets) {
            SettingsRow r = dbg.valueRow(IconDraw.WAVE, preset, "点一下发给核心的技能解析", new Runnable() {
                @Override
                public void run() {
                    sendTextCommand(preset);
                }
            });
            r.value("发送");
        }
        page.note("这些指令不走语音识别，直接喂给核心的技能解析：命中本地技能会立刻执行"
                + "（倒计时/音乐/音量/天气），没命中的会当成一句话交给云端对话。");

        SettingsSection sec = page.section("开源许可");
        sec.row(IconDraw.BOLT, "Rust 核心", "ureq（HTTP，rustls）、tungstenite（WebSocket + MCP）、serde / jni", false);
        sec.row(IconDraw.GEAR, "全平台兼容", "同时提供 32 位（armeabi-v7a / x86）与 64 位原生库，兼容老旧安卓设备", false);
        sec.row(IconDraw.LIST, "Java 层", "仅 Android framework 与 org.json，没有 AndroidX / Kotlin", false);
    }

    /** diag 走后台线程，回来只更新两行文字。 */
    private void loadCore() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final String raw = CoreBridge.request("{\"cmd\":\"diag\"}");
                String version = "";
                int templates = -1;
                try {
                    JSONObject o = new JSONObject(raw);
                    version = o.optString("version", "");
                    templates = o.optInt("templates", -1);
                    if (!o.optBoolean("ok", true) && version.length() == 0) {
                        version = o.optString("msg", "");
                    }
                } catch (Exception ignored) {
                }
                final String v = version;
                final int t = templates;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (coreRow != null) {
                            if (v.length() == 0) {
                                coreRow.value("未就绪");
                                coreRow.subtitle("核心还没初始化，先在设置首页开启常驻聆听");
                            } else {
                                coreRow.value(v);
                            }
                        }
                        if (templatesRow != null) {
                            templatesRow.value(t < 0 ? "未知" : (t + " 个"));
                        }
                    }
                });
            }
        });
    }
}
