package com.tangbao.remote;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.tangbao.remote.ui.kit.AppDialog;
import com.tangbao.remote.ui.kit.IconDraw;
import com.tangbao.remote.ui.kit.IOSSlider;
import com.tangbao.remote.ui.kit.IOSSwitch;
import com.tangbao.remote.ui.kit.SegmentedControl;
import com.tangbao.remote.ui.kit.SettingsPage;
import com.tangbao.remote.ui.kit.SettingsRow;
import com.tangbao.remote.ui.kit.SettingsSection;
import com.tangbao.remote.ui.kit.Theme;
import com.tangbao.remote.ui.kit.Toast2;
import com.tangbao.remote.ui.kit.Toolbar;
import com.tangbao.remote.ui.kit.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 糖包「遥控器」主界面：四个原生苹果风标签页——遥控 / 对话（文字+语音）/ 音乐（搜索点播）/ 设置。
 * Cookie 抓取只是凭据工具之一，收纳在独立页面里。
 */
public class MainActivity extends Activity {

    private static final int REQ_RECORD_AUDIO = 0x2201;
    private static final String[] TAB_TITLES = {"遥控", "对话", "音乐", "设置"};
    private static final int[] TAB_ICONS = {IconDraw.WAVE, IconDraw.MIC, IconDraw.MUSIC, IconDraw.GEAR};
    private static final String[] SOURCE_LABELS = {"全部聚合", "QQ音乐", "网易云音乐", "酷我", "酷狗", "咪咕"};
    private static final String[] SOURCE_CODES = {"", "tx", "wy", "kw", "kg", "mg"};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService actionBg = Executors.newSingleThreadExecutor();
    private final ExecutorService pollBg = Executors.newSingleThreadExecutor();
    private final AtomicBoolean pollBusy = new AtomicBoolean(false);
    private SharedPreferences prefs;

    private Toolbar topBar;
    private FrameLayout pageHost;
    private final View[] pages = new View[4];
    private final TabIcon[] tabIcons = new TabIcon[4];
    private final TextView[] tabLabels = new TextView[4];
    private int currentTab;

    // 音箱发现与绑定
    private final Map<String, LanSpeaker> foundSpeakers = new LinkedHashMap<String, LanSpeaker>();
    private SpeakerScanner scanner;
    private boolean autoBindOnFirstScan;

    // Tab 0 控件引用
    private TextView heroTitle, heroState, heroSub;
    private IOSSwitch serviceSw, micSw;
    private IOSSlider volSlider;
    private TextView volValue, playPauseBtn, musicNowLine;
    private boolean bindingUi;
    private long lastVolTouchMs;

    // Tab 1 对话
    private TextView chatStatus, voiceBtn, sendBtn;
    private EditText chatInput;
    private LinearLayout chatBox;
    private ScrollView chatScroll;
    private AudioRecorder recorder;
    private boolean startRecordAfterPerm;
    private String lastCaptionSig = "";
    private long lastChatActionMsgMs;
    private JSONObject lastStatus;

    // Tab 2 音乐
    private TextView npTitle, npSub, npPlayBtn, musicSearchBtn, sourceLabel, musicStatus;
    private EditText musicKw;
    private int musicMode; // 0 歌曲 1 歌单 2 直接点唱
    private int sourceIndex; // SOURCE_CODES 下标
    private LinearLayout musicResultsBox;
    private View musicResultsWrap;

    // Tab 3 设置
    private SettingsRow targetRow, scanSettingsRow;

    // 音量滑块延迟写入
    private float pendingVol = -1f;
    private final Runnable volTask = new Runnable() {
        @Override
        public void run() {
            if (pendingVol < 0) return;
            final int pct = Math.round(pendingVol * 100f);
            actionBg.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        api().setVolumePercent(pct);
                    } catch (Throwable ignored) {}
                }
            });
        }
    };

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            refreshStatusAsync();
            ui.postDelayed(this, 1800);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        Theme.applySystemBars(this);
        prefs = RemoteSession.prefs(this);

        // 根容器用 FrameLayout 固定上下栏位置，彻底避免 LinearLayout 权重测量挤压底栏
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Theme.BG);
        // 不用 fitsSystemWindows，改由 WindowInsets 精确抬升底栏与内容区避开手势导航条

        topBar = new Toolbar(this, TAB_TITLES[0]);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(52), Gravity.TOP);
        root.addView(topBar, topLp);

        pageHost = new FrameLayout(this);
        pages[0] = buildHomeTab();
        pages[1] = buildChatTab();
        pages[2] = buildMusicTab();
        pages[3] = buildSettingsTab();
        for (int i = 0; i < 4; i++) {
            pages[i].setVisibility(View.GONE);
            pageHost.addView(pages[i], new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        FrameLayout.LayoutParams phLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        phLp.topMargin = Ui.dp(52);
        phLp.bottomMargin = Ui.dp(56) + Ui.dp(16);
        root.addView(pageHost, phLp);

        LinearLayout tabBar = new LinearLayout(this) {
            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                Paint p = Ui.paint(Theme.HAIRLINE, 0.7f, false);
                canvas.drawRect(0, 0, getWidth(), Math.max(1f, Theme.dp(0.6f)), p);
            }
        };
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setWillNotDraw(false);
        tabBar.setBackgroundColor(Theme.CARD);
        tabBar.setGravity(Gravity.CENTER_VERTICAL);
        tabBar.setPadding(Ui.dp(4), Ui.dp(3), Ui.dp(4), Ui.dp(5));
        for (int i = 0; i < 4; i++) {
            LinearLayout item = Ui.column(this);
            item.setGravity(Gravity.CENTER);
            final int idx = i;
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectTab(idx, true);
                }
            });
            tabIcons[i] = new TabIcon(this, TAB_ICONS[i]);
            LinearLayout.LayoutParams ilp = Ui.llp(Ui.dp(20), Ui.dp(20));
            ilp.bottomMargin = Ui.dp(2);
            item.addView(tabIcons[i], ilp);
            tabLabels[i] = Ui.text(this, TAB_TITLES[i], 11f, Theme.TEXT_FAINT, Theme.regular());
            item.addView(tabLabels[i], new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            tabBar.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }
        FrameLayout.LayoutParams tbLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(56), Gravity.BOTTOM);
        tbLp.bottomMargin = Ui.dp(16);
        root.addView(tabBar, tbLp);

        setContentView(root);

        if (savedInstanceState != null) {
            chatInput.setText(savedInstanceState.getString("chatDraft", ""));
            musicKw.setText(savedInstanceState.getString("musicDraft", ""));
        }
        int initTab = prefs.getInt("last_tab", 0);
        selectTab(initTab, false);

        // 未绑定音箱时自动扫一次并自动绑定第一台；已绑定也顺带刷新候选列表供换台用
        autoBindOnFirstScan = !RemoteSession.hasTarget(this);
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isFinishing()) startLanScan(false);
            }
        }, 500);
        ui.postDelayed(pollTask, 1200);
    }

    // ---------------------------------------------------------------- 标签页切换与顶栏

    private void selectTab(int idx, boolean save) {
        if (idx != currentTab && recorder != null && recorder.isRunning()) {
            cancelRecordingInternal("切换页面已取消录音");
        }
        if (idx != currentTab) hideKeyboard();
        currentTab = Math.max(0, Math.min(3, idx));
        if (save) prefs.edit().putInt("last_tab", currentTab).apply();
        for (int i = 0; i < 4; i++) {
            boolean on = i == currentTab;
            pages[i].setVisibility(on ? View.VISIBLE : View.GONE);
            tabIcons[i].setTint(on ? Theme.ACCENT : Theme.TEXT_FAINT);
            tabLabels[i].setTextColor(on ? Theme.ACCENT : Theme.TEXT_FAINT);
        }
        topBar.title(TAB_TITLES[currentTab]);
        if (currentTab == 0) {
            topBar.action("换台", new Runnable() {
                @Override
                public void run() {
                    openTargetPicker();
                }
            });
        } else if (currentTab == 1) {
            topBar.action("打断播报", new Runnable() {
                @Override
                public void run() {
                    doVoiceAction("stop_speak");
                }
            });
        } else if (currentTab == 2) {
            topBar.action("", null);
        } else {
            topBar.action(Theme.isDark() ? "切浅色" : "切深色", new Runnable() {
                @Override
                public void run() {
                    toggleTheme();
                }
            });
        }
        // 切标签立刻刷一次状态，让界面秒变实时
        refreshStatusAsync();
    }

    private void toggleTheme() {
        prefs.edit().putInt("last_tab", currentTab).apply();
        Theme.toggle(this);
        recreate();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (chatInput != null) out.putString("chatDraft", chatInput.getText().toString());
        if (musicKw != null) out.putString("musicDraft", musicKw.getText().toString());
    }

    private LanSpeakerApi api() {
        return RemoteSession.targetApi(this);
    }

    private void requireTarget() {
        if (!RemoteSession.hasTarget(this)) {
            Toast2.show(this, "请先绑定一台音箱（可在「设置」扫描或手动添加）");
            if (currentTab != 3) selectTab(3, true);
        }
    }

    // ---------------------------------------------------------------- Tab 0：遥控总览

    private View buildHomeTab() {
        SettingsPage p = new SettingsPage(this, "");
        p.toolbar().setVisibility(View.GONE);

        // 顶部 Hero 状态卡（圆角白卡 + 大字号语音状态）
        LinearLayout heroWrap = Ui.column(this);
        heroWrap.setBackground(Ui.roundStroke(Theme.CARD, Theme.R_CARD, Theme.STROKE, 0.8f));
        Ui.pad(heroWrap, 18, 16, 18, 16);
        heroTitle = Ui.text(this, "未绑定音箱", 20f, Theme.TEXT, Theme.medium());
        heroWrap.addView(heroTitle);
        heroState = Ui.text(this, "待机", 28f, Theme.ACCENT, Theme.light());
        LinearLayout.LayoutParams hsLp = Ui.llp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hsLp.topMargin = Ui.dp(6);
        heroWrap.addView(heroState, hsLp);
        heroSub = Ui.text(this, "点右上角「换台」扫描或选择音箱", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        heroSub.setLineSpacing(Ui.dp(2), 1f);
        LinearLayout.LayoutParams subLp = Ui.llp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(6);
        heroWrap.addView(heroSub, subLp);
        musicNowLine = Ui.text(this, "", Theme.T_SUB, Theme.ACCENT, Theme.regular());
        musicNowLine.setVisibility(View.GONE);
        musicNowLine.setPadding(0, Ui.dp(8), 0, 0);
        heroWrap.addView(musicNowLine);

        LinearLayout marginHolder = Ui.column(this);
        marginHolder.setPadding(Ui.dp(16), 0, Ui.dp(16), 0);
        marginHolder.addView(heroWrap);
        p.custom(marginHolder);

        SettingsSection ctrlSec = p.section("快捷控制");
        serviceSw = addSwitchWithRef(ctrlSec, IconDraw.SPEAKER, "常驻语音服务", "关闭后音箱不再监听唤醒词", false, new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(final boolean checked) {
                if (bindingUi) return;
                actionBg.execute(new Runnable() {
                    @Override
                    public void run() {
                        try { api().setService(checked); } catch (Throwable ignored) {}
                    }
                });
            }
        });
        micSw = addSwitchWithRef(ctrlSec, IconDraw.MIC_OFF, "麦克风静音", "暂停音箱采集，不打断音乐播放", false, new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(final boolean checked) {
                if (bindingUi) return;
                actionBg.execute(new Runnable() {
                    @Override
                    public void run() {
                        try { api().setMicMuted(checked); } catch (Throwable ignored) {}
                    }
                });
            }
        });

        SettingsRow volRow = ctrlSec.row(IconDraw.VOLUME, "音量", null, false);
        volValue = Ui.text(this, "50%", Theme.T_BODY, Theme.TEXT_DIM, Theme.regular());
        volRow.right(volValue);
        volSlider = new IOSSlider(this);
        volSlider.setValue(0.5f);
        volRow.below(volSlider);
        volSlider.setOnValueChange(new IOSSlider.OnValueChange() {
            @Override
            public void onChanged(float value, boolean fromUser) {
                if (bindingUi || !fromUser) return;
                lastVolTouchMs = System.currentTimeMillis();
                pendingVol = value;
                volValue.setText(Math.round(value * 100f) + "%");
                ui.removeCallbacks(volTask);
                ui.postDelayed(volTask, 300);
            }
        });

        LinearLayout btnRow = Ui.row(this);
        Ui.pad(btnRow, 12, 6, 12, 8);
        TextView prevB = makeMiniBtn("上一首");
        Ui.clickable(prevB, new Runnable() {
            @Override
            public void run() { doMusicAction("prev"); }
        });
        playPauseBtn = makeMiniBtn("播放 / 暂停");
        Ui.clickable(playPauseBtn, new Runnable() {
            @Override
            public void run() { togglePlayPause(); }
        });
        TextView nextB = makeMiniBtn("下一首");
        Ui.clickable(nextB, new Runnable() {
            @Override
            public void run() { doMusicAction("next"); }
        });
        TextView stopB = makeMiniBtn("停止");
        Ui.clickable(stopB, new Runnable() {
            @Override
            public void run() { doMusicAction("stop"); }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, Ui.dp(40), 1f);
        blp.leftMargin = Ui.dp(3);
        blp.rightMargin = Ui.dp(3);
        btnRow.addView(prevB, blp);
        btnRow.addView(playPauseBtn, blp);
        btnRow.addView(nextB, blp);
        btnRow.addView(stopB, blp);
        ctrlSec.addFull(btnRow);

        SettingsSection quickSec = p.section("随身遥控功能");
        SettingsRow chatRow = quickSec.row(IconDraw.MIC, "对话：发文字 / 发语音", "打字或对着手机说话，音箱回答", true);
        chatRow.iconColor(Theme.ACCENT);
        Ui.clickable(chatRow, new Runnable() {
            @Override
            public void run() { selectTab(1, true); }
        });
        SettingsRow musicRow = quickSec.row(IconDraw.MUSIC, "音乐点播与歌单", "搜歌名、搜歌单，一键在音箱播放", true);
        musicRow.iconColor(Theme.PURPLE);
        Ui.clickable(musicRow, new Runnable() {
            @Override
            public void run() { selectTab(2, true); }
        });
        SettingsRow credRow = quickSec.row(IconDraw.KEY, "Cookie / Token 凭据工具", "抓取豆包 Cookie 或 DeepSeek Token 并推给音箱", true);
        credRow.iconColor(Theme.GREEN);
        Ui.clickable(credRow, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(MainActivity.this, CredentialsActivity.class));
            }
        });
        p.note("遥控器直接通过局域网连接音箱，不占用音箱屏幕。文字和语音对话会由音箱端识别、回答并从音箱喇叭播报。");
        return p;
    }

    private IOSSwitch addSwitchWithRef(SettingsSection sec, int icon, String title, String sub,
                                       boolean initial, final IOSSwitch.OnCheckedChange cb) {
        SettingsRow r = sec.row(icon, title, sub, false);
        final IOSSwitch sw = new IOSSwitch(this);
        sw.setChecked(initial, false);
        sw.setOnCheckedChange(cb);
        r.right(sw);
        r.setClickable(true);
        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sw.setChecked(!sw.isChecked());
            }
        });
        return sw;
    }

    private TextView makeMiniBtn(String text) {
        TextView t = Ui.text(this, text, 13f, Theme.TEXT, Theme.medium());
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.round(Theme.CONTROL_BG, 11f));
        return t;
    }

    // ---------------------------------------------------------------- Tab 1：文字 / 语音对话

    private View buildChatTab() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Theme.BG);

        LinearLayout statusBar = Ui.row(this);
        statusBar.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(statusBar, 16, 8, 16, 6);
        chatStatus = Ui.text(this, "准备连接音箱…", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        statusBar.addView(chatStatus, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView wakeBtn = Ui.text(this, "唤醒聆听", Theme.T_SUB, Theme.ACCENT, Theme.medium());
        wakeBtn.setPadding(Ui.dp(10), Ui.dp(6), Ui.dp(4), Ui.dp(6));
        Ui.clickable(wakeBtn, new Runnable() {
            @Override
            public void run() { doVoiceAction("start_listen"); }
        });
        statusBar.addView(wakeBtn);
        root.addView(statusBar);

        chatScroll = new ScrollView(this);
        chatScroll.setVerticalScrollBarEnabled(false);
        chatBox = Ui.column(this);
        Ui.pad(chatBox, 12, 4, 12, 10);
        chatScroll.addView(chatBox);
        root.addView(chatScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout voiceRow = Ui.row(this);
        Ui.pad(voiceRow, 12, 4, 12, 4);
        voiceBtn = Ui.text(this, "按住 说话", Theme.T_BODY, Theme.TEXT, Theme.medium());
        voiceBtn.setGravity(Gravity.CENTER);
        voiceBtn.setTextSize(15f);
        Ui.pressable(voiceBtn, 10, Theme.CARD, Theme.CARD_PRESS);
        voiceBtn.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent ev) {
                return handleVoiceTouch(v, ev);
            }
        });
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(46));
        voiceRow.addView(voiceBtn, vlp);
        root.addView(voiceRow);

        LinearLayout inputRow = Ui.row(this);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(inputRow, 12, 4, 12, 12);
        chatInput = new EditText(this);
        chatInput.setHint("输入文字发给音箱，例如：今天天气怎么样");
        chatInput.setTextSize(14);
        chatInput.setTextColor(Theme.TEXT);
        chatInput.setHintTextColor(Theme.TEXT_FAINT);
        chatInput.setSingleLine(true);
        chatInput.setBackground(Ui.round(Theme.CARD, 22f));
        chatInput.setPadding(Ui.dp(14), 0, Ui.dp(14), 0);
        inputRow.addView(chatInput, new LinearLayout.LayoutParams(0, Ui.dp(44), 1f));

        sendBtn = Ui.text(this, "发送", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
        sendBtn.setGravity(Gravity.CENTER);
        Ui.pressable(sendBtn, 22, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
        Ui.clickable(sendBtn, new Runnable() {
            @Override
            public void run() {
                sendText();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(Ui.dp(72), Ui.dp(44));
        slp.leftMargin = Ui.dp(8);
        inputRow.addView(sendBtn, slp);
        root.addView(inputRow);

        renderChatBubbles(null);
        return root;
    }

    private void hideKeyboard() {
        try {
            android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager)
                    getSystemService(Context.INPUT_METHOD_SERVICE);
            View focus = getCurrentFocus();
            if (imm != null && focus != null) {
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            }
            if (chatInput != null) chatInput.clearFocus();
        } catch (Throwable ignored) {
        }
    }

    private void sendText() {
        requireTarget();
        final String text = chatInput.getText().toString().trim();
        if (text.isEmpty()) {
            Toast2.show(this, "先输入一句话再发送");
            return;
        }
        chatInput.setText("");
        hideKeyboard();
        chatStatus.setText("文字已发给音箱，等待回答…");
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    api().simulateText(text);
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            chatStatus.setText("发送失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
        ui.postDelayed(pollTask, 600);
        refreshStatusAsync();
    }

    // 微信式按住说话：ACTION_DOWN 开录，MOVE 上滑超过 56dp 进入取消态，UP 松开发送/取消
    private float pressStartRawY;
    private boolean slideCancel;
    private long pressDownAtMs;

    private final Runnable voiceHoldTimer = new Runnable() {
        @Override
        public void run() {
            if (recorder != null && recorder.isRunning()) {
                float sec = recorder.elapsedMs() / 1000f;
                chatStatus.setText(slideCancel
                        ? String.format(Locale.US, "松开取消录音（%.1fs）", sec)
                        : String.format(Locale.US, "正在录音 %.1fs · 手指上滑可取消", sec));
                ui.postDelayed(this, 100);
            }
        }
    };

    private boolean handleVoiceTouch(View v, android.view.MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == android.view.MotionEvent.ACTION_DOWN) {
            chatInput.clearFocus();
            hideKeyboard();
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
                Toast2.show(this, "请先允许麦克风权限，然后重新按住说话");
                return true;
            }
            requireTarget();
            if (!RemoteSession.hasTarget(this)) return true;
            if (recorder != null && recorder.isRunning()) return true;

            pressStartRawY = ev.getRawY();
            pressDownAtMs = System.currentTimeMillis();
            slideCancel = false;
            recorder = new AudioRecorder(new AudioRecorder.LevelListener() {
                @Override
                public void onLevel(long elapsedMs, double peakAmplitude) {
                }
            });
            if (!recorder.start()) {
                recorder = null;
                Toast2.show(this, "手机麦克风启动失败，可能被其它应用占用");
                return true;
            }
            v.getParent().requestDisallowInterceptTouchEvent(true);
            updateVoiceHoldUi();
            ui.removeCallbacks(voiceHoldTimer);
            ui.post(voiceHoldTimer);
            return true;
        }

        if (action == android.view.MotionEvent.ACTION_MOVE) {
            if (recorder != null && recorder.isRunning()) {
                float upDistance = pressStartRawY - ev.getRawY();
                boolean nextCancel = upDistance > Ui.dp(56);
                if (nextCancel != slideCancel) {
                    slideCancel = nextCancel;
                    updateVoiceHoldUi();
                }
            }
            return true;
        }

        if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
            v.getParent().requestDisallowInterceptTouchEvent(false);
            if (recorder != null && recorder.isRunning()) {
                long heldMs = System.currentTimeMillis() - pressDownAtMs;
                if (action == android.view.MotionEvent.ACTION_CANCEL || slideCancel) {
                    cancelRecordingInternal("已取消发送");
                } else if (heldMs < 600) {
                    cancelRecordingInternal("说话时间太短（按住超过 0.6 秒再松手）");
                } else {
                    stopAndSendVoice();
                }
            }
            return true;
        }
        return false;
    }

    private void updateVoiceHoldUi() {
        ui.removeCallbacks(voiceHoldTimer);
        voiceBtn.setBackground(null);
        if (slideCancel) {
            voiceBtn.setText("松开 取消发送");
            voiceBtn.setTextColor(0xFFFFFFFF);
            Ui.pressable(voiceBtn, 10, Theme.RED, Theme.mix(Theme.RED, 0xFF000000, 0.15f));
        } else {
            voiceBtn.setText("松开 发送");
            voiceBtn.setTextColor(0xFFFFFFFF);
            Ui.pressable(voiceBtn, 10, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
        }
        ui.post(voiceHoldTimer);
    }

    private void stopAndSendVoice() {
        ui.removeCallbacks(voiceHoldTimer);
        voiceBtn.setText("正在发送语音…");
        final AudioRecorder r = recorder;
        recorder = null;
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                byte[] pcm = r == null ? new byte[0] : r.stopAndGetPcm();
                if (pcm.length < 4800) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            resetVoiceButton();
                            setActionStatus("录音太短未发送（PCM 字节不足）");
                        }
                    });
                    return;
                }
                try {
                    api().sendVoicePcm(pcm);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            resetVoiceButton();
                            setActionStatus("语音已发给音箱（" + (pcm.length / 32) + "ms），正在识别与回答…");
                        }
                    });
                    ui.postDelayed(new Runnable() {
                        @Override
                        public void run() { refreshStatusAsync(); }
                    }, 1000);
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            resetVoiceButton();
                            setActionStatus("语音发送失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    private void setActionStatus(String s) {
        lastChatActionMsgMs = System.currentTimeMillis();
        chatStatus.setText(s);
    }

    private void cancelRecordingInternal(String reason) {
        ui.removeCallbacks(voiceHoldTimer);
        if (recorder != null) recorder.cancel();
        recorder = null;
        resetVoiceButton();
        setActionStatus(reason);
    }

    private void resetVoiceButton() {
        voiceBtn.setText("按住 说话");
        voiceBtn.setTextColor(Theme.TEXT);
        voiceBtn.setBackground(null);
        Ui.pressable(voiceBtn, 10, Theme.CARD, Theme.CARD_PRESS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Toast2.show(this, granted ? "麦克风已授权，现在按住按钮说话即可" : "需要麦克风权限才能发送语音");
            startRecordAfterPerm = false;
        }
    }

    private void renderChatBubbles(JSONObject st) {
        StringBuilder sigSb = new StringBuilder();
        JSONArray caps = st != null ? st.optJSONArray("captions") : null;
        int n = caps == null ? 0 : caps.length();
        sigSb.append(n).append('|');
        if (n > 0) sigSb.append(caps.optJSONObject(n - 1)).append('|');
        String pu = st != null ? st.optString("partialUser", "") : "";
        String pr = st != null ? st.optString("partialReply", "") : "";
        sigSb.append(pu).append('|').append(pr);
        String sig = sigSb.toString();
        if (sig.equals(lastCaptionSig)) return;
        lastCaptionSig = sig;

        chatBox.removeAllViews();
        if (n == 0 && pu.isEmpty() && pr.isEmpty()) {
            TextView empty = Ui.text(this, "暂无对话记录\n在下方输入文字点发送，或点麦克风直接对音箱说话", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, Ui.dp(40), 0, 0);
            chatBox.addView(empty);
            return;
        }
        int start = Math.max(0, n - 25);
        for (int i = start; i < n; i++) {
            JSONObject c = caps.optJSONObject(i);
            if (c == null) continue;
            addBubble(c.optString("text", ""), "user".equals(c.optString("role", "")), false);
        }
        if (!pu.isEmpty()) addBubble(pu, true, true);
        if (!pr.isEmpty()) addBubble(pr, false, true);
        chatScroll.post(new Runnable() {
            @Override
            public void run() {
                chatScroll.scrollTo(0, chatBox.getHeight());
            }
        });
    }

    private void addBubble(String text, boolean user, boolean streaming) {
        if (text == null || text.trim().isEmpty()) return;
        LinearLayout row = Ui.row(this);
        row.setGravity(user ? Gravity.END : Gravity.START);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = Ui.dp(8);
        TextView b = Ui.text(this, streaming ? (text + " …") : text, 14.5f,
                user ? 0xFFFFFFFF : Theme.TEXT, Theme.regular());
        b.setLineSpacing(Ui.dp(2), 1f);
        b.setPadding(Ui.dp(13), Ui.dp(9), Ui.dp(13), Ui.dp(9));
        b.setMaxWidth(Ui.dp(280));
        b.setBackground(Ui.round(user ? Theme.ACCENT : Theme.CARD, 17f));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row.addView(b, blp);
        chatBox.addView(row, rlp);
    }

    private void doVoiceAction(String action) {
        requireTarget();
        if (!RemoteSession.hasTarget(this)) return;
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    api().voiceAction(action);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast2.show(MainActivity.this,
                                    "start_listen".equals(action) ? "已让音箱进入聆听状态" : "已让音箱停止播报");
                            refreshStatusAsync();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast2.show(MainActivity.this, "操作失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    // ---------------------------------------------------------------- Tab 2：音乐搜索点播

    private View buildMusicTab() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Theme.BG);

        LinearLayout npWrap = Ui.column(this);
        npWrap.setBackgroundColor(Theme.CARD);
        Ui.pad(npWrap, 14, 10, 14, 8);
        npTitle = Ui.text(this, "当前未播放音乐", Theme.T_BODY, Theme.TEXT, Theme.medium());
        npWrap.addView(npTitle);
        npSub = Ui.text(this, "点下方搜索结果即可让音箱播放", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        npSub.setPadding(0, Ui.dp(2), 0, Ui.dp(6));
        npWrap.addView(npSub);
        LinearLayout npBtns = Ui.row(this);
        TextView prevB = makeMiniBtn("上一首");
        Ui.clickable(prevB, new Runnable() { @Override public void run() { doMusicAction("prev"); } });
        npPlayBtn = makeMiniBtn("播放 / 暂停");
        Ui.clickable(npPlayBtn, new Runnable() { @Override public void run() { togglePlayPause(); } });
        TextView nextB = makeMiniBtn("下一首");
        Ui.clickable(nextB, new Runnable() { @Override public void run() { doMusicAction("next"); } });
        LinearLayout.LayoutParams nblp = new LinearLayout.LayoutParams(0, Ui.dp(36), 1f);
        nblp.leftMargin = Ui.dp(4); nblp.rightMargin = Ui.dp(4);
        npBtns.addView(prevB, nblp);
        npBtns.addView(npPlayBtn, nblp);
        npBtns.addView(nextB, nblp);
        npWrap.addView(npBtns);

        LinearLayout npOuter = Ui.column(this);
        Ui.pad(npOuter, 12, 8, 12, 0);
        npOuter.addView(npWrap);
        root.addView(npOuter);

        LinearLayout searchRow = Ui.row(this);
        Ui.pad(searchRow, 12, 10, 12, 4);
        musicKw = new EditText(this);
        musicKw.setHint("搜歌名、歌手或歌单…");
        musicKw.setTextSize(14);
        musicKw.setTextColor(Theme.TEXT);
        musicKw.setHintTextColor(Theme.TEXT_FAINT);
        musicKw.setSingleLine(true);
        musicKw.setBackground(Ui.round(Theme.CARD, 20f));
        musicKw.setPadding(Ui.dp(14), 0, Ui.dp(14), 0);
        searchRow.addView(musicKw, new LinearLayout.LayoutParams(0, Ui.dp(42), 1f));
        musicSearchBtn = Ui.text(this, "搜索", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
        musicSearchBtn.setGravity(Gravity.CENTER);
        Ui.pressable(musicSearchBtn, 20, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
        Ui.clickable(musicSearchBtn, new Runnable() {
            @Override
            public void run() { doMusicSearch(); }
        });
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(Ui.dp(76), Ui.dp(42));
        sblp.leftMargin = Ui.dp(8);
        searchRow.addView(musicSearchBtn, sblp);
        root.addView(searchRow);

        LinearLayout segRow = Ui.column(this);
        Ui.pad(segRow, 12, 4, 12, 4);
        final SegmentedControl modeSeg = new SegmentedControl(this);
        modeSeg.setItems(new String[]{"歌曲", "歌单", "直接点唱"}, 0);
        modeSeg.setOnSelect(new SegmentedControl.OnSelect() {
            @Override
            public void onSelect(int index) {
                musicMode = index;
                musicSearchBtn.setText(index == 2 ? "点唱" : "搜索");
            }
        });
        segRow.addView(modeSeg);
        root.addView(segRow);

        sourceLabel = Ui.text(this, "音源：全部聚合（点这里换音源）", Theme.T_TINY, Theme.TEXT_DIM, Theme.regular());
        sourceLabel.setGravity(Gravity.END);
        sourceLabel.setPadding(Ui.dp(14), Ui.dp(2), Ui.dp(16), Ui.dp(4));
        Ui.clickable(sourceLabel, new Runnable() {
            @Override
            public void run() {
                AppDialog.pick(MainActivity.this, "选择音乐源平台", SOURCE_LABELS, sourceIndex, new AppDialog.OnPick() {
                    @Override
                    public void onPick(int which) {
                        sourceIndex = which;
                        sourceLabel.setText("音源：" + SOURCE_LABELS[which] + "（点这里换音源）");
                    }
                });
            }
        });
        root.addView(sourceLabel);

        musicStatus = Ui.text(this, "输入关键词搜索，点一首歌直接在音箱播放", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        musicStatus.setPadding(Ui.dp(16), Ui.dp(2), Ui.dp(16), Ui.dp(6));
        root.addView(musicStatus);

        ScrollView resultsScroll = new ScrollView(this);
        resultsScroll.setVerticalScrollBarEnabled(false);
        musicResultsBox = Ui.column(this);
        musicResultsWrap = musicResultsBox;
        Ui.pad(musicResultsBox, 12, 2, 12, 20);
        resultsScroll.addView(musicResultsBox);
        root.addView(resultsScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void doMusicSearch() {
        hideKeyboard();
        requireTarget();
        if (!RemoteSession.hasTarget(this)) return;
        final String kw = musicKw.getText().toString().trim();
        if (kw.isEmpty()) {
            Toast2.show(this, "请输入搜索关键词");
            return;
        }
        final String source = SOURCE_CODES[sourceIndex];
        if (musicMode == 2) {
            musicStatus.setText("正在让音箱直接点唱「" + kw + "」…");
            actionBg.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        api().musicPlayQuery(kw, source);
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                musicStatus.setText("已开始点唱「" + kw + "」");
                                Toast2.show(MainActivity.this, "已开始播放：" + kw);
                                refreshStatusAsync();
                            }
                        });
                    } catch (final Throwable t) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() { musicStatus.setText("点唱失败：" + t.getMessage()); }
                        });
                    }
                }
            });
            return;
        }
        musicStatus.setText("正在搜索" + (musicMode == 1 ? "歌单" : "歌曲") + "…");
        musicResultsBox.removeAllViews();
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                if (musicMode == 0) {
                    try {
                        final JSONObject r = api().musicSearch(kw, source);
                        final JSONArray tracks = r.optJSONArray("tracks");
                        ui.post(new Runnable() {
                            @Override
                            public void run() { renderTrackResults(tracks); }
                        });
                    } catch (final Throwable t) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() { musicStatus.setText("搜歌失败：" + t.getMessage()); }
                        });
                    }
                } else {
                    try {
                        final JSONObject r = api().playlistSearch(kw, source);
                        final JSONArray pls = r.optJSONArray("playlists");
                        ui.post(new Runnable() {
                            @Override
                            public void run() { renderPlaylistResults(pls); }
                        });
                    } catch (final Throwable t) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() { musicStatus.setText("搜歌单失败：" + t.getMessage()); }
                        });
                    }
                }
            }
        });
    }

    private SettingsSection newResultSection() {
        musicResultsBox.removeAllViews();
        SettingsSection sec = new SettingsSection(this);
        musicResultsBox.addView(sec, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sec;
    }

    private void renderTrackResults(JSONArray tracks) {
        int n = tracks == null ? 0 : tracks.length();
        musicStatus.setText(n == 0 ? "没有搜到匹配歌曲，可换关键词或换音源" : ("找到 " + n + " 首，点任意一首在音箱播放"));
        SettingsSection sec = newResultSection();
        if (n == 0) {
            sec.row(IconDraw.INFO, "未搜到歌曲", "可切换音源或尝试「直接点唱」", false);
            return;
        }
        final List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < n && i < 40; i++) {
            final JSONObject t = tracks.optJSONObject(i);
            if (t == null) continue;
            list.add(t);
            String plat = platLabel(t.optString("source", ""));
            String dur = t.optString("interval", "");
            String sub = "[" + plat + "] " + t.optString("artist", "未知歌手") + (dur.isEmpty() ? "" : " · " + dur);
            SettingsRow r = sec.row(IconDraw.MUSIC, t.optString("name", "未知歌曲"), sub, true);
            r.iconColor(Theme.PURPLE);
            Ui.clickable(r, new Runnable() {
                @Override
                public void run() { playTrackOnSpeaker(t); }
            });
        }
    }

    private void playTrackOnSpeaker(final JSONObject track) {
        final String name = track.optString("name", "");
        musicStatus.setText("正在让音箱播放「" + name + "」…");
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    api().musicPlayTrack(track, "order");
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            musicStatus.setText("音箱已开始播放「" + name + "」");
                            Toast2.show(MainActivity.this, "音箱正在播放：" + name);
                            refreshStatusAsync();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() { musicStatus.setText("播放失败：" + t.getMessage()); }
                    });
                }
            }
        });
    }

    private void renderPlaylistResults(JSONArray pls) {
        int n = pls == null ? 0 : pls.length();
        musicStatus.setText(n == 0 ? "没有找到匹配的歌单" : ("找到 " + n + " 个歌单，点歌单选择播放方式"));
        SettingsSection sec = newResultSection();
        if (n == 0) {
            sec.row(IconDraw.INFO, "未搜到歌单", "可尝试关键词如「睡前」「经典老歌」", false);
            return;
        }
        for (int i = 0; i < n; i++) {
            final JSONObject p = pls.optJSONObject(i);
            if (p == null) continue;
            String sub = "[" + platLabel(p.optString("source", "")) + "] " + p.optInt("trackCount", 0) + " 首"
                    + (p.optString("author", "").isEmpty() ? "" : " · " + p.optString("author", ""));
            SettingsRow r = sec.row(IconDraw.LIST, p.optString("name", "歌单"), sub, true);
            r.iconColor(Theme.ACCENT);
            Ui.clickable(r, new Runnable() {
                @Override
                public void run() {
                    AppDialog.pick(MainActivity.this, "播放歌单「" + p.optString("name", "") + "」",
                            new String[]{"顺序播放", "随机播放"}, 0, new AppDialog.OnPick() {
                                @Override
                                public void onPick(int which) {
                                    playPlaylist(p, which == 0 ? "order" : "shuffle");
                                }
                            });
                }
            });
        }
    }

    private void playPlaylist(final JSONObject pl, final String mode) {
        Toast2.show(this, "正在给音箱加载歌单…");
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    api().playlistPlay(pl, mode);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            musicStatus.setText("歌单已开始播放：" + pl.optString("name", ""));
                            refreshStatusAsync();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() { musicStatus.setText("歌单播放失败：" + t.getMessage()); }
                    });
                }
            }
        });
    }

    private void doMusicAction(String action) {
        requireTarget();
        if (!RemoteSession.hasTarget(this)) return;
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                try { api().music(action); } catch (Throwable ignored) {}
            }
        });
        ui.postDelayed(new Runnable() {
            @Override
            public void run() { refreshStatusAsync(); }
        }, 700);
    }

    private void togglePlayPause() {
        boolean playing = lastStatus != null && lastStatus.optJSONObject("music") != null
                && lastStatus.optJSONObject("music").optBoolean("playing", false);
        doMusicAction(playing ? "pause" : "resume");
    }

    private static String platLabel(String source) {
        String s = source == null ? "" : source.toLowerCase(Locale.US);
        if ("tx".equals(s)) return "QQ";
        if ("wy".equals(s)) return "网易云";
        if ("kw".equals(s)) return "酷我";
        if ("kg".equals(s)) return "酷狗";
        if ("mg".equals(s)) return "咪咕";
        return source == null || source.isEmpty() ? "聚合" : source;
    }

    // ---------------------------------------------------------------- Tab 3：设置与绑定音箱

    private View buildSettingsTab() {
        SettingsPage p = new SettingsPage(this, "");
        p.toolbar().setVisibility(View.GONE);

        SettingsSection bindSec = p.section("绑定音箱（遥控、对话、音乐均作用于这台）");
        targetRow = bindSec.row(IconDraw.SPEAKER, "当前遥控音箱", null, true);
        targetRow.iconColor(Theme.ACCENT);
        Ui.clickable(targetRow, new Runnable() {
            @Override
            public void run() { openTargetPicker(); }
        });
        scanSettingsRow = bindSec.row(IconDraw.WIFI, "扫描局域网音箱", "搜索同一 Wi-Fi 下的糖包音箱", true);
        scanSettingsRow.iconColor(Theme.GREEN);
        Ui.clickable(scanSettingsRow, new Runnable() {
            @Override
            public void run() { startLanScan(true); }
        });
        SettingsRow manualRow = bindSec.row(IconDraw.PLUS, "手动添加音箱 IP", "如 192.168.1.5 或 192.168.1.5:8080", true);
        Ui.clickable(manualRow, new Runnable() {
            @Override
            public void run() {
                AppDialog.input(MainActivity.this, "手动添加音箱", "输入音箱的局域网 IP 和端口",
                        "192.168.1.5:8080", RemoteSession.targetHost(MainActivity.this), InputType.TYPE_CLASS_TEXT, 0, false, "绑定",
                        new AppDialog.OnSubmit() {
                            @Override
                            public boolean onSubmit(String text) {
                                String[] hp = NetScanPlan.parseManualEndpoint(text, 8080);
                                if (hp == null) { Toast2.show(MainActivity.this, "IP 格式不正确"); return false; }
                                probeAndBind(hp[0], Integer.parseInt(hp[1]));
                                return true;
                            }
                        });
            }
        });

        SettingsSection rsSec = p.section("音箱原生设置（局域网实时同步）");
        SettingsRow aiRow = rsSec.row(IconDraw.WAVE, "AI 对话服务", "服务商、Token、豆包 Cookie、思考与联网", true);
        aiRow.iconColor(Theme.ACCENT);
        Ui.clickable(aiRow, new Runnable() {
            @Override
            public void run() { openRemoteActivity(RemoteAiSettingsActivity.class); }
        });
        SettingsRow voiceRow = rsSec.row(IconDraw.MIC, "语音播报与唤醒", "唤醒词灵敏度、打断、声音与语速", true);
        voiceRow.iconColor(Theme.PURPLE);
        Ui.clickable(voiceRow, new Runnable() {
            @Override
            public void run() { openRemoteActivity(RemoteVoiceSettingsActivity.class); }
        });
        SettingsRow dispRow = rsSec.row(IconDraw.SUN, "显示、天气与后台密码", "屏幕、字幕、天气与后台访问密码", true);
        dispRow.iconColor(Theme.ORANGE);
        Ui.clickable(dispRow, new Runnable() {
            @Override
            public void run() { openRemoteActivity(RemoteDisplaySettingsActivity.class); }
        });

        SettingsSection toolSec = p.section("凭据与网页工具");
        SettingsRow credRow = toolSec.row(IconDraw.KEY, "Cookie 与 Token 工具", "抓取豆包 Cookie / DeepSeek Token 并推送", true);
        credRow.iconColor(Theme.GREEN);
        Ui.clickable(credRow, new Runnable() {
            @Override
            public void run() { startActivity(new Intent(MainActivity.this, CredentialsActivity.class)); }
        });
        SettingsRow webRow = toolSec.row(IconDraw.LIST, "全屏网页后台（WebUI）", "网页占满全屏并跟随深浅色主题", true);
        webRow.iconColor(Theme.TEXT_DIM);
        Ui.clickable(webRow, new Runnable() {
            @Override
            public void run() { openRemoteActivity(RemoteWebActivity.class); }
        });

        SettingsSection appSec = p.section("遥控器外观");
        appSec.switchRow(IconDraw.MOON, "深色模式", "切换后仍停留在当前标签页", Theme.isDark(), new IOSSwitch.OnCheckedChange() {
            @Override
            public void onChanged(boolean checked) {
                if (checked != Theme.isDark()) toggleTheme();
            }
        });
        p.note("「遥控器」直接连接音箱局域网接口；Cookie 工具只在你需要更新登录凭据时使用。");
        updateTargetRow();
        return p;
    }

    private void openRemoteActivity(Class<?> cls) {
        if (!RemoteSession.hasTarget(this)) {
            Toast2.show(this, "请先绑定音箱");
            return;
        }
        startActivity(new Intent(this, cls)
                .putExtra(RemoteBaseActivity.EXTRA_HOST, RemoteSession.targetHost(this))
                .putExtra(RemoteBaseActivity.EXTRA_PORT, RemoteSession.targetPort(this))
                .putExtra(RemoteBaseActivity.EXTRA_PIN, RemoteSession.targetPin(this)));
    }

    private void updateTargetRow() {
        if (targetRow == null) return;
        String label = RemoteSession.targetLabel(this);
        targetRow.subtitle(label.isEmpty() ? "未绑定 · 点击扫描或手动添加" : label);
        targetRow.iconColor(label.isEmpty() ? Theme.TEXT_DIM : Theme.GREEN);
    }

    private void openTargetPicker() {
        List<String> items = new ArrayList<>();
        final List<LanSpeaker> list = new ArrayList<>(foundSpeakers.values());
        // 若当前绑定不在列表首位也提示
        if (RemoteSession.hasTarget(this)) {
            items.add("当前绑定：" + RemoteSession.targetLabel(this));
        }
        for (LanSpeaker sp : list) items.add("选择 " + sp.title());
        items.add("手动输入 IP:端口…");

        AppDialog.pick(this, "选择要遥控的音箱", items, 0, new AppDialog.OnPick() {
            @Override
            public void onPick(int which) {
                int offset = RemoteSession.hasTarget(MainActivity.this) ? 1 : 0;
                if (which < offset) return; // 点了当前绑定，无需变更
                if (which - offset < list.size()) {
                    LanSpeaker sp = list.get(which - offset);
                    RemoteSession.setTarget(MainActivity.this, sp.host, sp.port, sp.model, null);
                    onTargetChanged();
                } else {
                    openManualTargetDialog();
                }
            }
        }, "重新扫描局域网", new Runnable() {
            @Override
            public void run() {
                startLanScan(true);
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing()) openTargetPicker();
                    }
                }, 4500);
            }
        });
    }

    private void openManualTargetDialog() {
        AppDialog.input(this, "音箱地址", "例如 192.168.1.5 或 192.168.1.5:8080",
                "192.168.1.5:8080", RemoteSession.targetHost(this), InputType.TYPE_CLASS_TEXT, 0, false, "连接",
                new AppDialog.OnSubmit() {
                    @Override
                    public boolean onSubmit(String text) {
                        String[] hp = NetScanPlan.parseManualEndpoint(text, 8080);
                        if (hp == null) return false;
                        probeAndBind(hp[0], Integer.parseInt(hp[1]));
                        return true;
                    }
                });
    }

    private void probeAndBind(final String host, final int port) {
        Toast2.show(this, "正在连接音箱 " + host + ":" + port + "…");
        actionBg.execute(new Runnable() {
            @Override
            public void run() {
                LanClient.ProbeResult r = LanClient.probe(host, port, 3000);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (r.found) {
                            RemoteSession.setTarget(MainActivity.this, host, port, r.model, null);
                            LanSpeaker sp = new LanSpeaker(host, port, r.model, r.authRequired);
                            foundSpeakers.put(sp.key(), sp);
                            onTargetChanged();
                            Toast2.show(MainActivity.this, "已绑定 " + (r.model.isEmpty() ? host : r.model));
                        } else {
                            Toast2.show(MainActivity.this, "未识别到 " + host + ":" + port + " 的音箱后台");
                        }
                    }
                });
            }
        });
    }

    private void onTargetChanged() {
        updateTargetRow();
        lastCaptionSig = ""; // 切换音箱后重新渲染对话记录
        refreshStatusAsync();
    }

    private void startLanScan(final boolean fromUser) {
        if (scanner != null) scanner.cancel();
        if (fromUser && scanSettingsRow != null) scanSettingsRow.subtitle("正在扫描局域网音箱…");
        scanner = new SpeakerScanner(this);
        scanner.start(8080, new SpeakerScanner.Callback() {
            @Override
            public void onProgress(String text) {
                if (scanSettingsRow != null && fromUser) scanSettingsRow.subtitle(text);
            }

            @Override
            public void onFound(LanSpeaker speaker) {
                foundSpeakers.put(speaker.key(), speaker);
                if (!RemoteSession.hasTarget(MainActivity.this)) {
                    RemoteSession.setTarget(MainActivity.this, speaker.host, speaker.port, speaker.model, null);
                    onTargetChanged();
                    Toast2.show(MainActivity.this, "已自动连接音箱 " + speaker.title());
                }
            }

            @Override
            public void onFinished(int totalFound) {
                if (scanSettingsRow != null) {
                    scanSettingsRow.subtitle(foundSpeakers.isEmpty()
                            ? "没扫到音箱 · 可手动输入 IP" : ("局域网共发现 " + foundSpeakers.size() + " 台音箱 · 点这里重扫"));
                }
            }
        });
    }

    // ---------------------------------------------------------------- 状态轮询（独立线程，不阻塞用户操作）

    private void refreshStatusAsync() {
        if (!RemoteSession.hasTarget(this)) {
            if (!bindingUi) updateDisconnectedUi();
            return;
        }
        if (!pollBusy.compareAndSet(false, true)) return;
        final String targetKey = RemoteSession.targetHost(this) + ":" + RemoteSession.targetPort(this);
        pollBg.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject st = api().getStatus();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            pollBusy.set(false);
                            String curKey = RemoteSession.targetHost(MainActivity.this) + ":" + RemoteSession.targetPort(MainActivity.this);
                            if (!targetKey.equals(curKey)) return;
                            lastStatus = st;
                            applyStatus(st);
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            pollBusy.set(false);
                            if (!RemoteSession.hasTarget(MainActivity.this)) return;
                            String key = RemoteSession.targetHost(MainActivity.this) + ":" + RemoteSession.targetPort(MainActivity.this);
                            if (!targetKey.equals(key)) return;
                            if (heroSub != null) heroSub.setText("连接中断 · " + (t.getMessage() == null ? "请检查网络" : t.getMessage()));
                            if (chatStatus != null && recorder == null) chatStatus.setText("连接音箱失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    private void updateDisconnectedUi() {
        if (heroTitle != null) {
            heroTitle.setText("未绑定音箱");
            heroState.setText("点「设置」绑定");
            heroSub.setText("扫描局域网或手动输入 IP 后即可遥控");
        }
    }

    private void applyStatus(JSONObject st) {
        bindingUi = true;
        try {
            JSONObject svc = st.optJSONObject("service");
            boolean running = svc != null && svc.optBoolean("running", false);
            boolean micMuted = svc != null && svc.optBoolean("micMuted", false);
            String vs = svc != null ? svc.optString("voiceState", "sleep") : "sleep";

            JSONObject dev = st.optJSONObject("device");
            String model = dev != null ? dev.optString("model", "糖包音箱") : "糖包音箱";
            if (model.isEmpty()) model = "糖包音箱";
            heroTitle.setText(model);
            heroState.setText(stateLabel(vs, running));
            String ip = RemoteSession.targetHost(this) + ":" + RemoteSession.targetPort(this);
            heroSub.setText(ip + " · " + (running ? "服务运行中" : "服务未运行") + " · 点右上角「换台」切换音箱");
            if (serviceSw != null && serviceSw.isChecked() != running) serviceSw.setChecked(running, false);
            if (micSw != null && micSw.isChecked() != micMuted) micSw.setChecked(micMuted, false);

            JSONObject vol = st.optJSONObject("volume");
            if (vol != null && volSlider != null && System.currentTimeMillis() - lastVolTouchMs > 1500) {
                int pct = vol.optInt("percent", 50);
                volSlider.setValue(pct / 100f);
                if (volValue != null) volValue.setText(pct + "%");
            }

            JSONObject music = st.optJSONObject("music");
            boolean playing = music != null && music.optBoolean("playing", false);
            String mName = music != null ? music.optString("name", "") : "";
            String mArtist = music != null ? music.optString("artist", "") : "";
            if (musicNowLine != null) {
                if (!mName.isEmpty()) {
                    musicNowLine.setVisibility(View.VISIBLE);
                    musicNowLine.setText("🎵 " + (playing ? "正在播放：" : "暂停中：") + mName
                            + (mArtist.isEmpty() ? "" : " - " + mArtist));
                } else {
                    musicNowLine.setVisibility(View.GONE);
                }
            }
            if (playPauseBtn != null) playPauseBtn.setText(playing ? "暂停" : "播放");
            if (npTitle != null) {
                npTitle.setText(mName.isEmpty() ? "当前未播放音乐" : mName);
                npSub.setText(mName.isEmpty() ? "在下方搜索歌曲即可在音箱点播"
                        : ((playing ? "播放中" : "已暂停") + (mArtist.isEmpty() ? "" : " · " + mArtist)
                        + (music != null ? " · 模式：" + music.optString("playModeText", "") : "")));
                if (npPlayBtn != null) npPlayBtn.setText(playing ? "暂停" : "播放");
            }
            if (chatStatus != null && recorder == null
                    && System.currentTimeMillis() - lastChatActionMsgMs > 8000) {
                chatStatus.setText("音箱：" + stateLabel(vs, running) + "（回复由音箱喇叭播报）");
            }
            if (currentTab == 1 || lastCaptionSig.isEmpty()) renderChatBubbles(st);
        } finally {
            bindingUi = false;
        }
    }

    private static String stateLabel(String s, boolean running) {
        if ("listening".equals(s)) return "正在聆听…";
        if ("waked".equals(s)) return "已唤醒";
        if ("thinking".equals(s)) return "思考中…";
        if ("speaking".equals(s)) return "正在播报";
        if ("followup".equals(s)) return "追问聆听中";
        return running ? "待机 · 等待唤醒" : "服务未启动";
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateTargetRow();
        refreshStatusAsync();
        ui.removeCallbacks(pollTask);
        ui.postDelayed(pollTask, 1800);
    }

    @Override
    protected void onPause() {
        if (recorder != null && recorder.isRunning()) {
            cancelRecordingInternal("已取消录音");
        }
        ui.removeCallbacks(pollTask);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (scanner != null) scanner.cancel();
        if (recorder != null) recorder.cancel();
        ui.removeCallbacksAndMessages(null);
        actionBg.shutdownNow();
        pollBg.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (currentTab != 0) {
            selectTab(0, true);
        } else {
            super.onBackPressed();
        }
    }

    /** 标签栏底部矢量图标视图，与音箱 IconDraw 完全一致。 */
    private static final class TabIcon extends View {
        private final int iconId;
        private int tint;
        private final Paint p = new Paint();

        TabIcon(Context c, int iconId) {
            super(c);
            this.iconId = iconId;
            setWillNotDraw(false);
        }

        void setTint(int color) {
            tint = color;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (tint == 0) tint = Theme.ACCENT;
            IconDraw.draw(canvas, iconId, getWidth() / 2f, getHeight() / 2f,
                    Math.min(getWidth(), getHeight()) * 0.9f, tint, 1.6f);
        }
    }
}
