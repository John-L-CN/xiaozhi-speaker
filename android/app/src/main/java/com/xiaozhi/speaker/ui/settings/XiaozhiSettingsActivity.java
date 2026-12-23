package com.xiaozhi.speaker.ui.settings;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.LocalKws;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.service.XiaozhiAudio;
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
import com.xiaozhi.speaker.util.Logs;
import com.xiaozhi.speaker.util.Perms;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 小智 AI 官方云端接入页：连接开关与状态、激活码、设备参数（OTA/MAC/客户端 ID/WS/Token）、
 * 识别方式（云端/端侧）、发一句测试与上下行包统计。所有改动即时落盘。
 */
public class XiaozhiSettingsActivity extends Activity {

    private static final String TAG = "XZXzSet";
    /** 状态行里允许显示的最大字符数（错误文案可能很长）。 */
    private static final int MSG_MAX = 120;

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    /** 输入框防抖落盘：path → 待执行写入。 */
    private final Map<String, Runnable> pendingWrites = new HashMap<>();

    private BroadcastReceiver evReceiver;

    private View stateDot;
    private TextView stateText;
    private TextView actCode;
    private TextView actHint;
    private TextView copyBtn;
    private TextView statsText;
    private TextView testResult;
    private EditText testInput;
    /** 连续对话等待时长行 / 打断开关行 / 语音识别行（配置变化时要改副标题或可见性）。 */
    private SettingsRow followupRow;
    private SettingsRow bargeWakeRow;
    private SettingsRow asrProviderRow;
    private SettingsRow doubaoOrganizeRow;
    /** 「允许 AI 拍照」开关与权限申请状态。 */
    private IOSSwitch photoSwitch;
    private boolean syncingPhoto;
    private boolean photoPermPending;
    private static final int REQ_CAMERA = 0x5843;
    private boolean bargeRealtime;
    private boolean bargeWake;

    /** 最近一次状态（"connecting"…"error"）与文案。 */
    private String state = "";
    private String stateMsg = "";
    /** 最近一次激活码（空 = 没有）。 */
    private String activation = "";
    /** 本页是否已经收到过实时事件（决定 onResume 快照是否覆盖状态行）。 */
    private boolean sawEvent;
    /** 测试句已交给后台服务，等 cmd_result 回来填结果。 */
    private boolean awaitingTest;

    private final Runnable statsTick = new Runnable() {
        @Override
        public void run() {
            refreshStats();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        page = new SettingsPage(this, "小智 AI");
        setContentView(page);

        ensureIdentity();
        buildModeSwitch();
        buildConnect();
        buildActivation();
        buildCommonFeatures();
        buildTest();
        buildAdvancedDevice();

        page.note("隐私：只有在你唤醒「小智小智 / 小智同学 / 你好小智 / 小智你好」或手动开始聆听后，语音才会上行到小智云端；平时麦克风只在本机做唤醒词匹配。");
        page.note("激活：第一次连接会拿到 6 位激活码，登录 xiaozhi.me 输入即可绑定这台设备；"
                + "绑定成功后会自动下发连接凭证，不再需要激活码。");

        registerEvents();
        ui.post(statsTick);
        refreshStatusAsync();
    }

    private void buildModeSwitch() {
        SettingsSection sec = page.section("AI 对话模式");
        sec.segmentRow(IconDraw.WAVE, "当前模式", new String[]{"小智 AI", "直连模式"},
                0, new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int idx) {
                        if (idx == 1) {
                            Prefs.switchAiMode(XiaozhiSettingsActivity.this, true);
                            Toast2.show(XiaozhiSettingsActivity.this, "已切换为直连模式");
                            startActivity(new Intent(XiaozhiSettingsActivity.this, DirectAiSettingsActivity.class));
                            finish();
                        }
                    }
                }).subtitle("小智 AI 省心好用；直连模式可自配 DeepSeek 等大模型");
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 统计只在页面可见时刷新：离开页面就停，回来再起
        ui.removeCallbacks(statsTick);
        refreshStats();
        ui.postDelayed(statsTick, 1000);
        refreshStatusAsync();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(statsTick);
        flushWrites();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        flushWrites();
        ui.removeCallbacksAndMessages(null);
        unregisterEvents();
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 连接

    private void buildConnect() {
        SettingsSection sec = page.section("连接状态");
        LinearLayout st = Ui.row(this);
        st.setMinimumHeight(Ui.dp(44));
        st.setPadding(Ui.dp(16), Ui.dp(14), Ui.dp(16), Ui.dp(14));
        stateDot = new View(this);
        LinearLayout.LayoutParams dp = Ui.llp(Ui.dp(10), Ui.dp(10));
        dp.rightMargin = Ui.dp(12);
        Ui.bg(stateDot, Ui.round(Theme.TEXT_FAINT, 5));
        st.addView(stateDot, dp);
        stateText = Ui.text(this, "未连接", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        stateText.setLineSpacing(Ui.dp(2), 1f);
        st.addView(stateText, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(st);

        LinearLayout btns = Ui.row(this);
        btns.setPadding(Ui.dp(16), Ui.dp(2), Ui.dp(16), Ui.dp(14));
        TextView on = actionButton("连接");
        TextView off = actionButton("断开");
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        olp.rightMargin = Ui.dp(10);
        btns.addView(on, olp);
        btns.addView(off, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(btns);

        Ui.clickable(on, new Runnable() {
            @Override
            public void run() {
                if (!Prefs.getBool(XiaozhiSettingsActivity.this, "xiaozhi.enabled", true)) {
                    Toast2.show(XiaozhiSettingsActivity.this, "先打开「启用小智 AI」");
                    return;
                }
                SpeakerService.command(XiaozhiSettingsActivity.this, "{\"cmd\":\"xz_connect\"}");
                state = "connecting";
                stateMsg = "";
                setStateView();
                Toast2.show(XiaozhiSettingsActivity.this, "正在连接小智服务…");
            }
        });
        Ui.clickable(off, new Runnable() {
            @Override
            public void run() {
                SpeakerService.command(XiaozhiSettingsActivity.this, "{\"cmd\":\"xz_disconnect\"}");
                state = "disconnected";
                stateMsg = "";
                setStateView();
                Toast2.show(XiaozhiSettingsActivity.this, "已断开小智");
            }
        });
    }

    // ---------------------------------------------------------------- 激活码

    private void buildActivation() {
        SettingsSection sec = page.section("激活码");
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(16), Ui.dp(18), Ui.dp(16), Ui.dp(16));

        actCode = Ui.text(this, "", 44f, Theme.TEXT_FAINT, Theme.medium());
        actCode.setGravity(Gravity.CENTER);
        actCode.setSingleLine(true);
        if (Build.VERSION.SDK_INT >= 21) {
            // 字距加大，6 位码更好念、更好抄
            actCode.setLetterSpacing(0.22f);
        }
        col.addView(actCode, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        actHint = Ui.text(this, "不需要激活码时这里会是空的", Theme.T_SUB, Theme.TEXT_FAINT,
                Theme.regular());
        actHint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(8);
        actHint.setLineSpacing(Ui.dp(2), 1f);
        col.addView(actHint, hlp);

        copyBtn = actionButton("复制激活码");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(Ui.dp(176),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER_HORIZONTAL;
        clp.topMargin = Ui.dp(14);
        clp.bottomMargin = Ui.dp(4);
        col.addView(copyBtn, clp);

        sec.addFull(col);

        Ui.clickable(copyBtn, new Runnable() {
            @Override
            public void run() {
                copyActivation();
            }
        });
        // 先摆好空态：占位码 + 灰字说明 + 按钮变淡
        setActivation("");
    }

    private void setActivation(String code) {
        activation = code == null ? "" : code.trim();
        boolean has = activation.length() > 0;
        actCode.setText(has ? activation : "— — —");
        actCode.setTextColor(has ? Theme.TEXT : Theme.TEXT_FAINT);
        actHint.setText(has ? "在 xiaozhi.me 输入这个码绑定设备" : "不需要激活码时这里会是空的");
        actHint.setTextColor(has ? Theme.TEXT_DIM : Theme.TEXT_FAINT);
        copyBtn.setAlpha(has ? 1f : 0.5f);
    }

    private void copyActivation() {
        if (activation.length() == 0) {
            Toast2.show(this, "现在还没有激活码");
            return;
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                Toast2.show(this, "这台设备没有剪贴板服务");
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("小智激活码", activation));
            Toast2.show(this, "已复制 " + activation);
        } catch (Throwable t) {
            Logs.w(TAG, "clipboard failed", t);
            Toast2.show(this, "复制失败：" + t.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- 语音识别（ASR）

    /** 语音识别引擎：默认豆包输入法 ASR（内置免配置 + 智能二次纠错），也可切回小智云端/自定义。 */
    private void buildAsr() {
        SettingsSection sec = page.section("语音识别（ASR）");
        String curProv = Prefs.getString(this, "asr.provider", "doubao");
        boolean isDoubao = !"openai".equalsIgnoreCase(curProv);
        asrProviderRow = sec.segmentRow(IconDraw.MIC, "识别引擎",
                new String[]{"豆包输入法（默认）", "小智云端 / 自定义"}, isDoubao ? 0 : 1,
                new SegmentedControl.OnSelect() {
                    @Override
                    public void onSelect(int index) {
                        boolean useDoubao = (index == 0);
                        String next = useDoubao ? "doubao" : "openai";
                        Prefs.setString(XiaozhiSettingsActivity.this, "asr.provider", next);
                        updateAsrUi(useDoubao);
                        Toast2.show(XiaozhiSettingsActivity.this,
                                useDoubao ? "已切换为豆包输入法 ASR" : "已切换为小智云端 / 自定义 ASR");
                    }
                });

        doubaoOrganizeRow = sec.switchRow(IconDraw.TEXT, "豆包二次整理（智能纠错）",
                "识别定稿后再用豆包大模型纠错、补标点、去口头语（失败自动沿用原文本）",
                Prefs.getBool(this, "asr.doubaoOrganize", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(XiaozhiSettingsActivity.this, "asr.doubaoOrganize", checked);
                        Toast2.show(XiaozhiSettingsActivity.this,
                                checked ? "已开启豆包二次纠错" : "已关闭豆包二次纠错");
                    }
                });
        updateAsrUi(isDoubao);
    }

    private void updateAsrUi(boolean isDoubao) {
        if (asrProviderRow != null) {
            asrProviderRow.subtitle(isDoubao
                    ? "内置豆包 ASR，免配置；转成文字后再发给小智"
                    : "小智启用时走云端 Opus / 端侧模型；停用小智时走自定义端点");
        }
        if (doubaoOrganizeRow != null) {
            doubaoOrganizeRow.setVisibility(isDoubao ? View.VISIBLE : View.GONE);
        }
    }

    // ---------------------------------------------------------------- 对话 / 打断

    /** 连续对话：回答结束后继续等你追问，不用每次喊唤醒词。 */
    private void buildDialog() {
        SettingsSection sec = page.section("对话");
        final SettingsSection dialogSec = sec;
        dialogSec.switchRow(IconDraw.INTERRUPT, "实时对话",
                "开启：回答结束进入聆听等你说；关闭：回答结束退出聆听，需再次唤醒",
                Prefs.getBool(this, "dialog.continuous", true), new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(XiaozhiSettingsActivity.this, "dialog.continuous", checked);
                        Toast2.show(XiaozhiSettingsActivity.this,
                                checked ? "实时对话已开启" : "实时对话已关闭");
                    }
                });

        int ms = Prefs.getInt(this, "dialog.followupMs", 6000);
        ms = Math.max(2000, Math.min(12000, ms));
        followupRow = sec.sliderRow(IconDraw.CLOCK, "追问等待时长", (ms - 2000) / 10000f,
                new IOSSlider.OnValueChange() {
                    @Override
                    public void onChanged(final float value, boolean fromUser) {
                        final int v = 2000 + Math.round(value * 10000f / 250f) * 250;
                        followupRow.subtitle(secs(v) + "内可以接着问");
                        schedulePatch("dialog.followupMs", v);
                    }
                });
        followupRow.subtitle(secs(ms) + "内可以接着问");
    }

    /**
     * 打断：一个「实时打断」总开关，后面跟「唤醒词打断」。
     *
     * <p>映射：实时打断开 → {@code bargeIn=any}；实时打断关、唤醒词打断开 →
     * {@code bargeIn=keyword}；两个都关 → {@code off}（播报期间不响应人声）。
     */
    private void buildBarge() {
        SettingsSection sec = page.section("打断");
        String mode = Prefs.getString(this, "dialog.bargeIn", "keyword");
        bargeRealtime = "any".equals(mode);
        bargeWake = "keyword".equals(mode) || bargeRealtime;

        sec.switchRow(IconDraw.BOLT, "实时打断", "播报中直接开口就打断（全双工，内置回声门防自激）",
                bargeRealtime, new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        bargeRealtime = checked;
                        applyBarge();
                    }
                });
        bargeWakeRow = sec.switchRow(IconDraw.WAVE, "唤醒词打断",
                bargeWakeSubtitle(), bargeWake, new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        bargeWake = checked;
                        applyBarge();
                    }
                });

        page.note("实时打断 = 播报时任何说话都会打断；唤醒词打断 = 只有喊「小智小智」才打断，"
                + "外放音量大的设备建议用后者。");
    }

    private String bargeWakeSubtitle() {
        if (bargeRealtime) {
            return "已包含在实时打断里（播报中任何说话都会打断）";
        }
        String words = LocalKws.get().activeWords();
        if (words.length() == 0) {
            words = "小智小智";
        }
        return "播报中喊「" + words + "」才打断（防外放自激）";
    }

    private void applyBarge() {
        String v = bargeRealtime ? "any" : (bargeWake ? "keyword" : "off");
        Prefs.setString(this, "dialog.bargeIn", v);
        if (bargeWakeRow != null) {
            bargeWakeRow.subtitle(bargeWakeSubtitle());
        }
        Toast2.show(this, "off".equals(v) ? "打断已关闭"
                : ("keyword".equals(v) ? "打断：唤醒词打断" : "打断：实时打断"));
    }

    /** 拖动/拨动开关时的低优先级写入：合并成一次 patch，别每帧都落盘。 */
    private void schedulePatch(final String path, final int value) {
        final String key = "patch:" + path;
        Runnable prev = pendingWrites.remove(key);
        if (prev != null) {
            ui.removeCallbacks(prev);
        }
        Runnable r = new Runnable() {
            @Override
            public void run() {
                pendingWrites.remove(key);
                try {
                    JSONObject patch = new JSONObject();
                    patch.put("dialog", new JSONObject().put(path.substring(path.indexOf('.') + 1), value));
                    Prefs.patch(XiaozhiSettingsActivity.this, patch);
                } catch (Throwable ignored) {
                }
            }
        };
        pendingWrites.put(key, r);
        ui.postDelayed(r, 250);
    }

    private static String secs(int ms) {
        if (ms % 1000 == 0) {
            return (ms / 1000) + " 秒";
        }
        return String.format(Locale.US, "%.1f 秒", ms / 1000f);
    }

    // ---------------------------------------------------------------- 视觉（拍照）

    /**
     * 允许 AI 拍照：打开时申请系统相机权限，授权成功才写入配置。
     * 关闭时立即收回能力（工具从 tools/list 消失，旧会话也无法再调用）。
     */
    private void buildCommonFeatures() {
        SettingsSection sec = page.section("常用功能");
        boolean on = Prefs.getBool(this, "xiaozhi.allowPhoto", false)
                && Perms.hasCamera(this);
        SettingsRow row = sec.switchRow(IconDraw.PHOTO, "允许 AI 拍照看画面",
                "开启后可对音箱说「看看我手里拿的是什么」（仅拍单张、不保存本机，需相机权限）",
                on, new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        if (syncingPhoto) {
                            return;
                        }
                        onPhotoSwitch(checked);
                    }
                });
        photoSwitch = findSwitch(row);
        if (photoSwitch != null) {
            if (Prefs.getBool(this, "xiaozhi.allowPhoto", false) && !Perms.hasCamera(this)) {
                Prefs.setBool(XiaozhiSettingsActivity.this, "xiaozhi.allowPhoto", false);
            }
        }
        SettingsRow intRow = sec.row(IconDraw.INTERRUPT, "打断与追问设置",
                "调节连续对话等待时长与说话打断方式", true);
        Ui.clickable(intRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(XiaozhiSettingsActivity.this, InterruptSettingsActivity.class));
            }
        });
    }

    private void onPhotoSwitch(boolean checked) {
        if (photoPermPending) {
            setPhotoSwitch(false);
            return;
        }
        if (!checked) {
            Prefs.setBool(this, "xiaozhi.allowPhoto", false);
            Toast2.show(this, "已关闭 AI 拍照");
            return;
        }
        if (Perms.hasCamera(this)) {
            Prefs.setBool(this, "xiaozhi.allowPhoto", true);
            Toast2.show(this, "已开启 AI 拍照");
            return;
        }
        photoPermPending = true;
        setPhotoSwitch(false);
        Perms.ensure(this, REQ_CAMERA, "camera");
    }

    private void setPhotoSwitch(boolean on) {
        if (photoSwitch == null) {
            return;
        }
        syncingPhoto = true;
        try {
            photoSwitch.setChecked(on, false);
        } finally {
            syncingPhoto = false;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) {
            return;
        }
        photoPermPending = false;
        boolean granted = Perms.hasCamera(this);
        Prefs.setBool(this, "xiaozhi.allowPhoto", granted);
        setPhotoSwitch(granted);
        Toast2.show(this, granted ? "已开启 AI 拍照" : "没有相机权限，AI 拍照保持关闭");
    }

    private static IOSSwitch findSwitch(View v) {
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

    // ---------------------------------------------------------------- 设备

    private void buildAdvancedDevice() {
        SettingsSection sec = page.section("高级设置（一般无需修改）");
        final LinearLayout advCol = Ui.column(this);
        advCol.setVisibility(View.GONE);
        final SettingsRow toggleRow = sec.row(IconDraw.INFO, "设备参数与自建地址",
                "点击展开 OTA 地址、MAC、UUID、手动 WS 与统计信息", true);
        Ui.clickable(toggleRow, new Runnable() {
            @Override
            public void run() {
                boolean show = advCol.getVisibility() != View.VISIBLE;
                advCol.setVisibility(show ? View.VISIBLE : View.GONE);
                toggleRow.subtitle(show ? "点击收起高级设备参数" : "点击展开 OTA 地址、MAC、UUID、手动 WS 与统计信息");
            }
        });

        EditText ota = input(Prefs.getString(this, "xiaozhi.otaUrl",
                "https://api.tenclass.net/xiaozhi/ota/"), false);
        EditText mac = input(Prefs.getString(this, "xiaozhi.deviceMac", ""), false);
        EditText cid = input(Prefs.getString(this, "xiaozhi.clientId", ""), false);
        bind(ota, "xiaozhi.otaUrl");
        bind(mac, "xiaozhi.deviceMac");
        bind(cid, "xiaozhi.clientId");
        advCol.addView(field("OTA 地址", ota, "留空则用官方地址"));
        advCol.addView(field("设备 MAC", mac, "设备标识，必须是 02:xx:xx:xx:xx:xx 形式"));
        advCol.addView(field("客户端 ID", cid, "UUID，首次打开已自动生成"));

        EditText ws = input(Prefs.getString(this, "xiaozhi.wsUrl", ""), false);
        EditText token = input(Prefs.getString(this, "xiaozhi.token", ""), true);
        bind(ws, "xiaozhi.wsUrl");
        bind(token, "xiaozhi.token");
        advCol.addView(field("手动 WebSocket 地址", ws, "留空走 OTA 自动获取"));
        advCol.addView(field("Token", token, "留空走 OTA / 激活流程"));
        sec.addFull(advCol);
    }

    /** 首次进页面补齐设备身份：MAC（02:xx…，小写冒号）与客户端 UUID。 */
    private void ensureIdentity() {
        String mac = Prefs.getString(this, "xiaozhi.deviceMac", "");
        if (mac == null || mac.length() == 0) {
            StringBuilder sb = new StringBuilder("02");
            java.util.Random r = new java.util.Random();
            for (int i = 0; i < 5; i++) {
                sb.append(':').append(String.format(Locale.US, "%02x", r.nextInt(256)));
            }
            Prefs.setString(this, "xiaozhi.deviceMac", sb.toString());
        }
        String cid = Prefs.getString(this, "xiaozhi.clientId", "");
        if (cid == null || cid.length() == 0) {
            Prefs.setString(this, "xiaozhi.clientId", UUID.randomUUID().toString());
        }
    }

    // ---------------------------------------------------------------- 测试

    private void buildTest() {
        SettingsSection sec = page.section("测试");
        testInput = input("", false);
        testInput.setHint("比如：今天天气怎么样");
        sec.addFull(field("发一句话试试（跳过麦克风）", testInput, "发出去会真的走小智回复，注意消耗额度"));

        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(16), Ui.dp(4), Ui.dp(16), Ui.dp(12));
        TextView send = actionButton("发送");
        row.addView(send, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec.addFull(row);

        testResult = Ui.text(this, "还没发送。", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        testResult.setLineSpacing(Ui.dp(3), 1f);
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(16), Ui.dp(4), Ui.dp(16), Ui.dp(14));
        wrap.addView(testResult);
        sec.addFull(wrap);

        TextView statHead = Ui.text(this, "音频包统计", Theme.T_SUB, Theme.TEXT_FAINT,
                Theme.regular());
        statsText = Ui.text(this, "服务未运行", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout st = Ui.column(this);
        st.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(14));
        st.addView(statHead);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(4);
        st.addView(statsText, slp);
        sec.addFull(st);

        Ui.clickable(send, new Runnable() {
            @Override
            public void run() {
                sendTest();
            }
        });

        page.note("包统计每秒刷新：上行 = 编码后推给小智的 Opus 包，下行 = 解码后写进 AudioTrack 的包；"
                + "60 ms 一包，60 包约 3.6 秒音频。");
    }

    private void sendTest() {
        final String t = testInput == null ? "" : testInput.getText().toString().trim();
        if (t.length() == 0) {
            Toast2.show(this, "先输入一句话");
            return;
        }
        final String text = t;
        final String cmd;
        try {
            cmd = "{\"cmd\":\"xz_send_text\",\"text\":" + JSONObject.quote(text) + "}";
        } catch (Throwable e) {
            Toast2.show(this, "这句话发不出去（编码失败）");
            return;
        }
        if (testResult != null) {
            testResult.setTextColor(Theme.TEXT_DIM);
            testResult.setText("正在发送…");
        }
        if (!CoreBridge.get().isInited()) {
            // 核心还没起来：投给前台服务，服务初始化完会补发，结果走 cmd_result 广播
            awaitingTest = true;
            SpeakerService.command(this, cmd);
            if (testResult != null) {
                testResult.setText("已交给后台服务（「" + text + "」），等它初始化完再发…");
            }
            return;
        }
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String raw;
                try {
                    raw = CoreBridge.request(cmd);
                } catch (Throwable e) {
                    raw = "{\"ok\":false,\"msg\":\"核心未就绪\"}";
                }
                boolean ok = false;
                String msg = "";
                try {
                    JSONObject o = new JSONObject(raw);
                    ok = o.optBoolean("ok", false);
                    msg = o.optString("msg", "");
                } catch (Exception ignored) {
                    // 返回不是 JSON：保持失败文案
                }
                final boolean fok = ok;
                final String fmsg = msg;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (testResult == null) {
                            return;
                        }
                        if (fok) {
                            testResult.setTextColor(Theme.TEXT_DIM);
                            testResult.setText("已发送「" + text + "」，回复会以字幕/语音返回。");
                        } else {
                            testResult.setTextColor(Theme.RED);
                            testResult.setText("发送失败：" + (fmsg.length() == 0 ? "核心拒绝" : fmsg));
                        }
                    }
                });
            }
        });
    }

    private void refreshStats() {
        if (statsText == null) {
            return;
        }
        XiaozhiAudio a = XiaozhiAudio.activeInstance();
        if (a == null) {
            statsText.setText("服务未运行 · 点「连接」会拉起后台服务");
            statsText.setTextColor(Theme.TEXT_FAINT);
            return;
        }
        int up = a.upPackets();
        int down = a.downPackets();
        int fail = a.codecFailures();
        String s = "上行 " + up + " 包 · 下行 " + down + " 包";
        if (fail > 0) {
            s = s + " · 编解码失败 " + fail + " 次";
        }
        statsText.setText(s);
        statsText.setTextColor(fail > 0 ? Theme.ORANGE : Theme.TEXT_DIM);
    }

    // ---------------------------------------------------------------- 状态

    private void refreshStatusAsync() {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                String raw;
                try {
                    raw = CoreBridge.xzStatus();
                } catch (Throwable t) {
                    raw = "{\"ok\":false}";
                }
                final String snapshot = raw;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        applySnapshot(snapshot);
                    }
                });
            }
        });
    }

    private void applySnapshot(String raw) {
        if (sawEvent) {
            return;
        }
        try {
            JSONObject o = new JSONObject(raw);
            if (!o.optBoolean("ok", false)) {
                return;
            }
            String act = o.optString("activation", "");
            if (act.length() > 0) {
                setActivation(act);
            }
            state = o.optBoolean("connected", false) ? "connected" : "";
            stateMsg = "";
            setStateView();
        } catch (Exception ignored) {
            // 快照不可解析：保留「未连接」
        }
    }

    private void applyStatus(String raw) {
        try {
            JSONObject o = new JSONObject(raw);
            state = o.optString("state", state);
            stateMsg = o.optString("msg", "");
            String act = o.optString("activation", "");
            if (act.length() > 0) {
                setActivation(act);
            }
        } catch (Exception ignored) {
            return;
        }
        sawEvent = true;
        setStateView();
    }

    private void setStateView() {
        if (stateText == null) {
            return;
        }
        String label = stateLabel(state);
        String msg = stateMsg == null ? "" : stateMsg;
        if (msg.length() > MSG_MAX) {
            msg = msg.substring(0, MSG_MAX) + "…";
        }
        stateText.setText(msg.length() == 0 ? label : label + " · " + msg);
        int dot;
        int text;
        if ("connected".equals(state)) {
            dot = Theme.GREEN;
            text = Theme.GREEN;
        } else if ("error".equals(state)) {
            dot = Theme.RED;
            text = Theme.RED;
        } else if ("connecting".equals(state) || "handshake".equals(state)
                || "activating".equals(state)) {
            dot = Theme.ORANGE;
            text = Theme.TEXT_DIM;
        } else {
            dot = Theme.TEXT_FAINT;
            text = Theme.TEXT_DIM;
        }
        stateText.setTextColor(text);
        Ui.bg(stateDot, Ui.round(dot, 5));
        if (activation.length() == 0) {
            // activating 期间服务端可能还没回码：给个「正在申请」的交代，别让大字区像坏了
            boolean waiting = "activating".equals(state);
            actHint.setText(waiting ? "正在向服务端申请激活码…" : "不需要激活码时这里会是空的");
            actHint.setTextColor(waiting ? Theme.ORANGE : Theme.TEXT_FAINT);
        }
    }

    private static String stateLabel(String s) {
        if ("connecting".equals(s)) {
            return "连接中";
        }
        if ("handshake".equals(s)) {
            return "握手中";
        }
        if ("activating".equals(s)) {
            return "等待激活";
        }
        if ("connected".equals(s)) {
            return "已连接";
        }
        if ("disconnected".equals(s)) {
            return "已断开";
        }
        if ("error".equals(s)) {
            return "出错";
        }
        return "未连接";
    }

    // ---------------------------------------------------------------- 广播

    private void registerEvents() {
        evReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                String type = i.getStringExtra("type");
                final String raw = i.getStringExtra("json");
                if ("xiaozhi_status".equals(type)) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            applyStatus(raw == null ? "{}" : raw);
                        }
                    });
                } else if ("cmd_result".equals(type)) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            onCmdResult(raw);
                        }
                    });
                } else if ("xiaozhi_hello".equals(type)) {
                    final int rate = rateOf(raw);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            sawEvent = true;
                            state = "connected";
                            stateMsg = rate > 0 ? "下行 " + rate + " Hz" : "";
                            setStateView();
                        }
                    });
                }
            }
        };
        IntentFilter f = new IntentFilter(SpeakerService.ACTION_EVENT);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(evReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(evReceiver, f);
            }
        } catch (Throwable t) {
            // 注册被系统拒绝时页面仍可用（状态靠 onResume 快照）
            Logs.w(TAG, "registerReceiver failed", t);
            evReceiver = null;
        }
    }

    private void unregisterEvents() {
        if (evReceiver != null) {
            try {
                unregisterReceiver(evReceiver);
            } catch (Throwable ignored) {
                // 已反注册
            }
            evReceiver = null;
        }
    }

    /** 后台服务回来的命令结果：只认「测试句」那一条。 */
    private void onCmdResult(String raw) {
        if (!awaitingTest || raw == null) {
            return;
        }
        boolean ok = false;
        String msg = "";
        try {
            JSONObject o = new JSONObject(raw);
            ok = o.optBoolean("ok", false);
            msg = o.optString("msg", "");
        } catch (Exception ignored) {
            // 解析不出来就按失败显示原始串
        }
        awaitingTest = false;
        if (testResult == null) {
            return;
        }
        if (ok) {
            testResult.setTextColor(Theme.TEXT_DIM);
            testResult.setText("已发送，回复会以字幕/语音返回。");
        } else {
            testResult.setTextColor(Theme.RED);
            testResult.setText("发送失败：" + (msg.length() == 0 ? "后台服务未连接" : msg));
        }
    }

    private static int rateOf(String raw) {
        if (raw == null) {
            return 0;
        }
        try {
            return new JSONObject(raw).optInt("sample_rate", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- 控件

    private TextView actionButton(String text) {
        TextView b = Ui.text(this, text, Theme.T_BODY, Theme.TEXT, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(10), Ui.dp(13), Ui.dp(10), Ui.dp(13));
        b.setMinHeight(Ui.dp(44));
        Ui.pressable(b, 12, Theme.CONTROL_BG, Theme.CARD_PRESS);
        return b;
    }

    private EditText input(String value, boolean secret) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(value == null ? "" : value);
        e.setTextColor(Theme.TEXT);
        e.setHintTextColor(Theme.TEXT_FAINT);
        e.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        e.setBackground(Ui.round(Theme.CONTROL_BG, 12));
        e.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        if (secret) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        return e;
    }

    /** 一行字段：小标签 + 输入框 + 说明。 */
    private View field(String label, EditText e, String hint) {
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(10));
        col.addView(Ui.text(this, label, Theme.T_SUB, Theme.TEXT_DIM, Theme.regular()));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = Ui.dp(6);
        col.addView(e, elp);
        if (hint != null && hint.length() > 0) {
            TextView h = Ui.text(this, hint, Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
            h.setLineSpacing(Ui.dp(2), 1f);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = Ui.dp(4);
            col.addView(h, hlp);
        }
        return col;
    }

    // ---------------------------------------------------------------- 即时落盘（防抖）

    private void bind(final EditText e, final String path) {
        e.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                scheduleWrite(path, s == null ? "" : s.toString().trim());
            }
        });
    }

    private void scheduleWrite(final String path, final String value) {
        Runnable prev = pendingWrites.remove(path);
        if (prev != null) {
            ui.removeCallbacks(prev);
        }
        Runnable r = new Runnable() {
            @Override
            public void run() {
                pendingWrites.remove(path);
                Prefs.setString(XiaozhiSettingsActivity.this, path, value);
            }
        };
        pendingWrites.put(path, r);
        ui.postDelayed(r, 350);
    }

    private void flushWrites() {
        List<Runnable> rs = new ArrayList<>(pendingWrites.values());
        pendingWrites.clear();
        for (int i = 0; i < rs.size(); i++) {
            Runnable r = rs.get(i);
            ui.removeCallbacks(r);
            try {
                r.run();
            } catch (Throwable t) {
                Logs.w(TAG, "flush write failed", t);
            }
        }
    }
}
