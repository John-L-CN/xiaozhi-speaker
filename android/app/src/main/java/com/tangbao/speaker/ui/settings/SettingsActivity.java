package com.tangbao.speaker.ui.settings;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.service.LocalKws;
import com.tangbao.speaker.service.SpeakerService;
import com.tangbao.speaker.ui.alarm.AlarmListActivity;
import com.tangbao.speaker.ui.kit.IOSSwitch;
import com.tangbao.speaker.ui.kit.IconDraw;
import com.tangbao.speaker.ui.kit.SettingsPage;
import com.tangbao.speaker.ui.kit.SettingsRow;
import com.tangbao.speaker.ui.kit.SettingsSection;
import com.tangbao.speaker.ui.kit.SoftCard;
import com.tangbao.speaker.ui.kit.Theme;
import com.tangbao.speaker.ui.kit.Toast2;
import com.tangbao.speaker.ui.kit.Ui;
import com.tangbao.speaker.util.Perms;
import com.tangbao.speaker.web.WebAdminServer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 设置总入口：顶部一张运行状态卡（服务开关 / 唤醒词 / 权限 / 云端配置 / 最近错误），
 * 下面按「语音 / 画面 / 系统」三组分发到各子页。竖屏横屏都靠 SettingsPage 的滚动自适应。
 */
public class SettingsActivity extends Activity {

    /** 与 Prefs 同一个 SharedPreferences 文件，用来记录最近一次错误（不影响配置 JSON）。 */
    private static final String SP = "tangbao";
    private static final String KEY_LAST_ERROR = "last_error";
    private static final int REQ_MIC = 101;

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private IOSSwitch serviceSwitch;
    private TextView wordsValue;
    private TextView micValue;
    private TextView cloudValue;
    private TextView errorValue;
    private SettingsRow aiRow;
    private SettingsRow webRow;
    private SettingsRow advancedRow;

    private BroadcastReceiver evReceiver;
    private boolean appliedDark;

    private final LocalKws.Listener kwsListener = new LocalKws.Listener() {
        @Override
        public void onKwsChanged() {
            loadTemplates();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        appliedDark = Theme.isDark();
        Theme.applySystemBars(this);
        page = new SettingsPage(this, "设置");
        setContentView(page);
        buildStatusCard();
        buildEntries();
        buildCredit();
        page.note("所有改动即时生效，不用重启。主页底栏或状态胶囊均可快捷控制。");
        adaptWidth();
        registerEvents();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Theme.apply(this);
        if (Theme.isDark() != appliedDark) {
            recreate();
            return;
        }
        LocalKws.get().addListener(kwsListener);
        refreshStatus();
    }

    @Override
    protected void onPause() {
        LocalKws.get().removeListener(kwsListener);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        LocalKws.get().removeListener(kwsListener);
        unregisterEvents();
        bg.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        adaptWidth();
    }

    /** 宽屏（平板 / 横屏大窗口）时把内容收窄居中，避免一行拉得过长。 */
    private void adaptWidth() {
        page.content().setPadding(Ui.dp(Theme.PAGE_PAD), Ui.dp(6), Ui.dp(Theme.PAGE_PAD), Ui.dp(40));
    }

    // ---------------------------------------------------------------- 运行状态

    private void buildStatusCard() {
        SoftCard card = new SoftCard(this);
        card.fill(Theme.CARD);
        LinearLayout col = Ui.column(this);

        TextView head = Ui.text(this, "运行状态", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams hp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.bottomMargin = Ui.dp(6);
        col.addView(head, hp);

        // 服务开关
        serviceSwitch = new IOSSwitch(this);
        serviceSwitch.setChecked(Prefs.serviceOn(this), false);
        serviceSwitch.setOnCheckedChange(new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                toggleService(checked);
            }
        });
        col.addView(statusRow(IconDraw.MIC, "常驻聆听", serviceSwitch));

        // 唤醒词就绪数
        wordsValue = statusValue("读取中…", Theme.TEXT_DIM);
        col.addView(statusRow(IconDraw.SPEAKER, "唤醒词", wordsValue));

        // 麦克风权限
        micValue = statusValue("", Theme.TEXT_DIM);
        View micRow = statusRow(IconDraw.MIC, "麦克风权限", micValue);
        Ui.clickable(micRow, new Runnable() {
            @Override
            public void run() {
                if (!Perms.hasMic(SettingsActivity.this)) {
                    Perms.ensure(SettingsActivity.this, REQ_MIC, "mic");
                    Toast2.show(SettingsActivity.this, "请在弹出的系统对话框里允许录音");
                } else {
                    Toast2.show(SettingsActivity.this, "麦克风权限已授予");
                }
            }
        });
        col.addView(micRow);

        // AI 对话服务（端侧直连大模型）
        cloudValue = statusValue("", Theme.TEXT_DIM);
        View cloudRow = statusRow(IconDraw.WAVE, "AI 对话服务", cloudValue);
        Ui.clickable(cloudRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(SettingsActivity.this, DirectAiSettingsActivity.class));
            }
        });
        col.addView(cloudRow);

        // 最近一次错误
        errorValue = statusValue("", Theme.TEXT_DIM);
        errorValue.setMaxLines(2);
        col.addView(statusRow(IconDraw.INFO, "最近错误", errorValue));

        card.addView(col, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        page.custom(card);
    }

    private TextView statusValue(String text, int color) {
        TextView t = Ui.text(this, text, Theme.T_SUB, color, Theme.regular());
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setGravity(android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL);
        return t;
    }

    /** 卡片里的一行：图标 + 标题 + 右侧数值/开关。 */
    private View statusRow(int icon, String title, View right) {
        LinearLayout r = Ui.row(this);
        r.setMinimumHeight(Ui.dp(46));
        r.addView(cardIcon(icon), Ui.llp(Ui.dp(20), Ui.dp(20)));
        TextView t = Ui.text(this, title, Theme.T_BODY, Theme.TEXT, Theme.regular());
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tp.leftMargin = Ui.dp(12);
        r.addView(t, tp);
        LinearLayout.LayoutParams rp = right instanceof TextView
                ? new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                : new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        if (!(right instanceof TextView)) {
            View sp = new View(this);
            r.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        }
        rp.leftMargin = Ui.dp(12);
        r.addView(right, rp);
        return r;
    }

    private View cardIcon(final int icon) {
        View v = new View(this) {
            @Override
            protected void onDraw(Canvas canvas) {
                IconDraw.draw(canvas, icon, getWidth() / 2f, getHeight() / 2f,
                        Math.min(getWidth(), getHeight()) * 0.86f, Theme.TEXT_DIM);
            }
        };
        v.setWillNotDraw(false);
        return v;
    }

    private void toggleService(boolean on) {
        Prefs.setServiceOn(this, on);
        if (on) {
            // 显式打开「常驻聆听」＝ 恢复麦克风采集
            SpeakerService.setMicMuted(this, false);
            if (!Perms.hasMic(this)) {
                Perms.ensure(this, REQ_MIC, "mic");
            }
            try {
                SpeakerService.start(this);
                Toast2.show(this, "已开启常驻聆听");
            } catch (Throwable t) {
                Toast2.show(this, "服务启动失败：" + t.getClass().getSimpleName());
            }
        } else {
            try {
                SpeakerService.stop(this);
                Toast2.show(this, "已停止聆听");
            } catch (Throwable t) {
                Toast2.show(this, "服务停止失败：" + t.getClass().getSimpleName());
            }
        }
        refreshStatus();
    }

    private void refreshStatus() {
        boolean on = Prefs.serviceOn(this);
        try {
            on = on || SpeakerService.isRunning();
        } catch (Throwable ignored) {
        }
        serviceSwitch.setChecked(on, true);

        boolean mic = Perms.hasMic(this);
        micValue.setText(mic ? "已授予" : "未授予 · 点此授权");
        micValue.setTextColor(mic ? Theme.GREEN : Theme.ORANGE);

        // AI 服务状态：显示直连 AI 状态。
        String prov = Prefs.getString(this, "llm.provider", "doubao_web");
        String llmModel = Prefs.getString(this, "llm.model", "").trim();
        String provName = "doubao_web".equalsIgnoreCase(prov) ? "豆包网页版"
                : ("deepseek_web".equalsIgnoreCase(prov) ? "DeepSeek 网页版"
                : ("deepseek".equalsIgnoreCase(prov) ? "DeepSeek 官方"
                : ("qwen".equalsIgnoreCase(prov) ? "通义千问"
                : ("siliconflow".equalsIgnoreCase(prov) ? "硅基流动"
                : ("ark".equalsIgnoreCase(prov) ? "火山方舟"
                : ("tokenrhythm".equalsIgnoreCase(prov) ? "基元律动"
                : ("openai".equalsIgnoreCase(prov) ? "OpenAI" : "自定义")))))));
        boolean reverse = "deepseek_web".equalsIgnoreCase(prov) || "doubao_web".equalsIgnoreCase(prov);
        // 与首页引导卡共用同一份判定（直接读凭据文件，不依赖 Rust 核心初始化时机）
        boolean ready = com.tangbao.speaker.data.LlmConfig.isConfigured(this);
        String modelTag = llmModel.isEmpty() ? provName : (provName + " · " + llmModel);
        String aiSummary = "直连 · " + modelTag;
        cloudValue.setText(ready ? aiSummary : (reverse
                ? aiSummary + ("doubao_web".equalsIgnoreCase(prov) ? " · 待完成豆包登录" : " · 待填写 Token")
                : "直连 · 待填写密钥"));
        cloudValue.setTextColor(ready ? Theme.GREEN : Theme.ORANGE);
        if (aiRow != null) {
            aiRow.subtitle("当前：" + aiSummary);
        }

        SharedPreferences sp = getSharedPreferences(SP, MODE_PRIVATE);
        String err = sp.getString(KEY_LAST_ERROR, "");
        errorValue.setText(err.length() == 0 ? "无" : err);
        errorValue.setTextColor(err.length() == 0 ? Theme.TEXT_FAINT : Theme.RED);

        if (advancedRow != null) {
            boolean advOn = Prefs.getBool(this, com.tangbao.speaker.shizuku.ShizukuPolicy.PREFS_KEY, false);
            String advSub = advOn
                    ? "已开启 · " + com.tangbao.speaker.shizuku.ShizukuBridge.current(this).label
                    : "Shizuku 授权与设备能力（默认关闭）";
            advancedRow.subtitle(advSub);
        }

        if (webRow != null) {
            boolean webOn = Prefs.getBool(this, "web.enabled", true);
            WebAdminServer srv = WebAdminServer.get(this);
            if (!webOn) {
                webRow.subtitle("已关闭 · 点此开启局域网管理后台");
            } else if (srv.isRunning()) {
                webRow.subtitle("运行中 · " + srv.primaryUrl());
            } else {
                webRow.subtitle("局域网浏览器配置与远控 · 端口 " + Prefs.getInt(this, "web.port", 8080));
            }
        }

        loadTemplates();
    }

    /** templates 走后台线程，回来再更新文案（request 是同步 JNI，不放在 UI 线程）。 */
    private void loadTemplates() {
        if (LocalKws.get().isLoading()) {
            if (wordsValue != null) {
                wordsValue.setText("正在更新…");
                wordsValue.setTextColor(Theme.TEXT_DIM);
            }
            return;
        }
        if (LocalKws.get().isReady()) {
            if (wordsValue != null) {
                String active = LocalKws.get().activeWords();
                wordsValue.setText(active.length() > 0 ? active : "糖包糖包 · 你好糖包 · 糖包你好");
                wordsValue.setTextColor(Theme.GREEN);
            }
            return;
        }
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final String raw = CoreBridge.request("{\"cmd\":\"templates\"}");
                int count = 0;
                boolean ready = false;
                try {
                    JSONObject o = new JSONObject(raw);
                    JSONArray a = o.optJSONArray("words");
                    count = a == null ? 0 : a.length();
                    ready = o.optBoolean("ready", false);
                } catch (Exception ignored) {
                }
                final int n = count;
                final boolean rd = ready;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (wordsValue == null) {
                            return;
                        }
                        if (LocalKws.get().isReady()) {
                            wordsValue.setText(LocalKws.get().activeWords());
                            wordsValue.setTextColor(Theme.GREEN);
                            return;
                        }
                        String kwsWhy = LocalKws.get().reason();
                        if (n > 0) {
                            wordsValue.setText(n + " 个 · " + (rd ? "就绪" : "未就绪"));
                            wordsValue.setTextColor(rd ? Theme.GREEN : Theme.ORANGE);
                        } else if (kwsWhy != null && kwsWhy.length() > 0) {
                            wordsValue.setText(kwsWhy);
                            wordsValue.setTextColor(Theme.ORANGE);
                        } else {
                            wordsValue.setText("正在加载引擎…");
                            wordsValue.setTextColor(Theme.TEXT_DIM);
                        }
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- 入口

    private void buildEntries() {
        SettingsSection voice = page.section("语音");
        link(voice, IconDraw.MIC, "语音与唤醒", "内置 4 组唤醒词 + 中文自定义、灵敏度档位", VoiceSettingsActivity.class);
        link(voice, IconDraw.INTERRUPT, "打断与对话", "实时对话、等待时长与说话打断", InterruptSettingsActivity.class);
        link(voice, IconDraw.MUSIC, "音乐与技能", "导入洛雪音源 JSON 即可播放、关键词试听与本地技能",
                MusicSettingsActivity.class);
        aiRow = voice.row(IconDraw.WAVE, "AI 对话服务", "大模型、豆包账号与语音识别（直连）", true);
        Ui.clickable(aiRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(SettingsActivity.this, DirectAiSettingsActivity.class));
            }
        });

        SettingsSection look = page.section("画面");
        link(look, IconDraw.TEXT, "外观与显示",
                (Theme.isDark() ? "深色主题" : "浅色主题") + " · 时钟、字幕、亮度与息屏",
                DisplaySettingsActivity.class);
        link(look, IconDraw.PHOTO, "背景壁纸", "HTML 动态网页、视频或相册", AlbumSettingsActivity.class);
        link(look, IconDraw.WEATHER_SUN, "天气", "城市、刷新间隔与最近结果", WeatherSettingsActivity.class);

        SettingsSection sys = page.section("系统");
        link(sys, IconDraw.ALARM, "闹钟", "起床闹钟、贪睡与天气播报", AlarmListActivity.class);
        advancedRow = sys.row(IconDraw.GEAR, "高级选项", "Shizuku 授权与设备能力（默认关闭）", true);
        Ui.clickable(advancedRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(SettingsActivity.this, AdvancedSettingsActivity.class));
            }
        });
        webRow = sys.row(IconDraw.WIFI, "Web 后台管理", "局域网浏览器配置与远控", true);
        Ui.clickable(webRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(SettingsActivity.this, WebSettingsActivity.class));
            }
        });
        link(sys, IconDraw.INFO, "关于与自检", "版本、核心、隐私与开源许可", AboutActivity.class);
    }

    private void link(SettingsSection sec, int icon, String title, String sub, final Class<?> target) {
        SettingsRow r = sec.row(icon, title, sub, true);
        Ui.clickable(r, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(SettingsActivity.this, target));
            }
        });
    }

    /** 设置页底部署名：B 站粉底 bilibili 徽标 + UP主 牛巨眼（名字同样粉红色）。 */
    private void buildCredit() {
        final int biliPink = 0xFFFB7299;
        SoftCard card = new SoftCard(this);
        card.fill(Theme.CARD);
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER);
        row.setPadding(Ui.dp(10), Ui.dp(8), Ui.dp(10), Ui.dp(8));

        TextView bili = Ui.text(this, "bilibili", 15, 0xFFFFFFFF, Theme.medium());
        GradientDrawable badge = new GradientDrawable();
        badge.setShape(GradientDrawable.RECTANGLE);
        badge.setColor(biliPink);
        badge.setCornerRadius(Ui.dp(7));
        bili.setBackground(badge);
        bili.setPadding(Ui.dp(12), Ui.dp(4), Ui.dp(12), Ui.dp(4));
        row.addView(bili, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        String text = "UP主 牛巨眼";
        SpannableString sp = new SpannableString(text);
        int start = text.indexOf("牛巨眼");
        if (start >= 0) {
            sp.setSpan(new ForegroundColorSpan(biliPink), start, start + 3,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sp.setSpan(new StyleSpan(Typeface.BOLD), start, start + 3,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        TextView up = Ui.text(this, "", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        up.setText(sp);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ulp.leftMargin = Ui.dp(10);
        row.addView(up, ulp);

        card.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        page.custom(card);
    }

    // ---------------------------------------------------------------- 事件

    private void registerEvents() {
        evReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (!SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                String type = i.getStringExtra("type");
                if (!"error".equals(type)) {
                    return;
                }
                String text = errorText(i.getStringExtra("json"));
                getSharedPreferences(SP, MODE_PRIVATE).edit().putString(KEY_LAST_ERROR, text).apply();
                if (errorValue != null) {
                    errorValue.setText(text);
                    errorValue.setTextColor(Theme.RED);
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

    private String errorText(String json) {
        if (json == null) {
            return "未知错误";
        }
        try {
            JSONObject o = new JSONObject(json);
            String code = o.optString("code", "");
            String msg = o.optString("msg", "");
            if (msg.length() == 0) {
                msg = "未知错误";
            }
            return code.length() == 0 ? msg : code + "：" + msg;
        } catch (Exception e) {
            return "未知错误";
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_MIC) {
            refreshStatus();
        }
    }
}
