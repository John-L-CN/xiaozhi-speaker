package com.xiaozhi.speaker.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Choreographer;
import android.view.Display;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.DeviceControl;
import com.xiaozhi.speaker.service.MusicPlayer;
import com.xiaozhi.speaker.service.SkillRouter;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.alarm.AlarmListActivity;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.util.BootTrace;
import com.xiaozhi.speaker.ui.settings.MusicSettingsActivity;
import com.xiaozhi.speaker.ui.settings.SettingsActivity;
import com.xiaozhi.speaker.ui.settings.WebSettingsActivity;
import com.xiaozhi.speaker.ui.settings.XiaozhiSettingsActivity;
import com.xiaozhi.speaker.update.UpdateManager;
import com.xiaozhi.speaker.util.Logs;
import com.xiaozhi.speaker.util.PerfDiag;
import com.xiaozhi.speaker.util.Perms;
import com.xiaozhi.speaker.web.WebAdminServer;
import com.xiaozhi.speaker.web.WebAdminService;

import org.json.JSONObject;

/**
 * 主屏：苹果 StandBy / 控制中心风响应式排版
 * （顶栏状态 + 天气 / 横屏分栏或竖屏堆叠的时钟、播放卡与大号滚动字幕 / 底部控制坞 + Siri 语音动效）。
 */
public class HomeActivity extends Activity {

    private static final int REQ_PERMS = 101;
    private static final int L_IDLE = 0;
    private static final int L_LAND_BOTH = 1;
    private static final int L_LAND_PLAYER = 2;
    private static final int L_LAND_CAPTION = 3;
    private static final int L_PORTRAIT_ACTIVE = 4;
    private static final long CAPTION_IDLE_HIDE_MS = 10_000L;
    /** 主屏控件（坞栏/天气/状态球/Web 提示）无操作后自动隐藏的默认时长。 */
    private static final long CHROME_IDLE_HIDE_MS = 5_000L;
    private static final long PLAYER_PAUSE_HIDE_MS = 15_000L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            clock.tick();
            ui.postDelayed(this, 500L);
        }
    };
    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            MusicPlayer mp = MusicPlayer.get(HomeActivity.this);
            if (!mp.isPlaying()) {
                return;
            }
            if (applePlayer != null) {
                applePlayer.updateProgress(mp.currentPositionMs(), mp.durationMs(), mp.bufferedPercent());
            }
            if (lyricsStrip != null && lyricsStrip.getVisibility() == View.VISIBLE) {
                lyricsStrip.bind(mp, mp.currentPositionMs());
            }
            ui.postDelayed(this, 250L);
        }
    };
    private static final String TAG = "XZHome";

    // ---- 诊断：播放音乐期间主线程帧间隔（/api/diag 与日志可见，低开销） ----
    private boolean uiJankOn;
    private final Choreographer.FrameCallback jankFrame = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            PerfDiag.uiFrame(frameTimeNanos);
            if (uiJankOn) {
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };

    private final Runnable micDbTick = new Runnable() {
        @Override
        public void run() {
            if (!siriEffectsOn || !isListeningState(orbState)) {
                return;
            }
            if (siriOverlay != null) {
                siriOverlay.setMicDb(SpeakerService.lastMicDb());
            }
            ui.postDelayed(this, 50L);
        }
    };
    private final Runnable screenOff = new Runnable() {
        @Override
        public void run() {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    };
    private final Runnable hideChromeIdle = new Runnable() {
        @Override
        public void run() {
            if (chromeShown) {
                setChromeVisible(false);
            }
        }
    };

    private final Runnable hideCaptionIdle = new Runnable() {
        @Override
        public void run() {
            if (StatusOrb.SLEEP.equals(orbState) && captions != null) {
                captions.dismissIdle();
                updateStageLayout(false);
            }
        }
    };
    private final Runnable hidePlayerPaused = new Runnable() {
        @Override
        public void run() {
            if (MusicPlayer.get(HomeActivity.this).isPaused() && applePlayer != null) {
                playerPausedHidden = true;
                applePlayer.setVisibility(View.GONE);
                syncLyrics();
                updateStageLayout(false);
            }
        }
    };

    private FrameLayout root;
    private AlbumView album;
    private LinearLayout pageBox;
    private View topBarView;
    private View dockWrapView;
    private LyricsStrip lyricsStrip;
    private String lyricPosition = "";
    private LinearLayout stageContainer;
    private LinearLayout leftPane;
    private LinearLayout rightPane;
    private ClockView clock;
    private WeatherView weather;
    private StatusOrb orb;
    private CaptionStrip captions;
    private HomeChrome chrome;
    private ApplePlayerCard applePlayer;
    private SiriEffectOverlay siriOverlay;
    private GestureHudView gestureHud;

    private FrameLayout overlay;
    private View guideCard;
    private AlertDialog updateDialog;
    private String dismissedUpdateVersion = "";
    private final UpdateManager.Listener updateListener = new UpdateManager.Listener() {
        @Override
        public void onUpdateChanged(UpdateManager.State state) {
            maybePromptUpdateInstall(state);
        }
    };
    private View permCard;
    private TextView webHint;
    private TextView guideWebHint;
    private TextView permWebHint;

    private GestureDetector gestures;
    private ScreenSwipeGesture swipeGesture;
    private float dragStartBrightness = 0.85f;
    private float dragLastBrightness = 0.85f;
    private int dragStartVolume;
    private int dragMaxVolume = 15;
    private int dragLastVolume = -1;
    private ToneGenerator tone;
    private boolean hasWeather;
    private boolean chromeShown = true;
    private boolean receiverOn;
    private String orbState = StatusOrb.SLEEP;
    private boolean appliedDark;
    private boolean resumedUi;
    private boolean siriEffectsOn = true;
    private boolean playerPausedHidden;
    private int lastLayoutMode = -1;

    private final Prefs.Listener prefsListener = new Prefs.Listener() {
        @Override
        public void onConfigChanged(JSONObject cfg) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    Theme.apply(HomeActivity.this);
                    if (Theme.isDark() != appliedDark) {
                        // 主页在后台（例如正在设置页里切主题）时先不刷新视图，
                        // 等 onResume 可见后再原地刷新，避免后台重置坞栏自动隐藏计时。
                        if (resumedUi) {
                            applyThemeInPlace();
                        }
                        return;
                    }
                    applyConfig();
                }
            });
        }
    };

    private final WebAdminServer.StatusListener webStatusListener = new WebAdminServer.StatusListener() {
        @Override
        public void onWebStatusChanged() {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    syncWebHint();
                }
            });
        }
    };

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null) {
                return;
            }
            String act = intent.getAction();
            if (SpeakerService.ACTION_STATE.equals(act)) {
                String st = intent.getStringExtra("state");
                if (st != null) {
                    onState(st);
                }
                return;
            }
            if (SpeakerService.ACTION_RUNNING.equals(act) || SpeakerService.ACTION_MIC.equals(act)) {
                if (chrome != null) {
                    syncChrome();
                }
                return;
            }
            if (SpeakerService.ACTION_EVENT.equals(act)) {
                onEvent(intent.getStringExtra("type"), intent.getStringExtra("json"));
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BootTrace.mark(this, "home:onCreate");
        Theme.apply(this);
        appliedDark = Theme.isDark();
        getWindow().setBackgroundDrawable(new ColorDrawable(Theme.BG));
        buildUi();
        // 语音「打开屏幕」唤醒后可越过系统锁屏直接显示首页
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        BootTrace.mark(this, "home:buildUi");
        Ui.fullscreen(this);
        bindListeners();

        registerRx();
        Prefs.addListener(prefsListener);
        WebAdminServer.get(this).addListener(webStatusListener);
        UpdateManager.get(this).addListener(updateListener);
        try {
            com.xiaozhi.speaker.data.AlarmStore.all(this);
        } catch (Throwable ignored) {
        }

        applyConfig();
        BootTrace.mark(this, "home:applyConfig");
        updateOverlays();
        BootTrace.mark(this, "home:updateOverlays");
        Perms.ensure(this, REQ_PERMS, "mic", "notif");
        syncNowPlaying();

        if (Prefs.serviceOn(this)) {
            SpeakerService.start(this);
            // 只有真正冷启动才主动刷一次天气；主题切换/重建不再触发联网刷新。
            if (savedInstanceState == null) {
                SpeakerService.command(this, "{\"cmd\":\"weather_refresh\"}");
            }
        }
        WebAdminService.sync(this);
        syncWebHint();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                syncWebHint();
            }
        }, 3000L);
        // 走到这里说明首页完整跑通：写 BOOT_OK，下次启动不会被当成「上次没起来」
        BootTrace.ok(this);
        syncChrome();
        resetScreenTimer();
    }

    private void buildUi() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int compact = (w < Ui.dp(500) || dm.heightPixels < Ui.dp(460)) ? 1 : 0;

        root = new FrameLayout(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                resetScreenTimer();
                if (swipeGesture != null && swipeGesture.onInterceptTouchEvent(ev, getWidth(), getHeight())) {
                    cancelTapGestureDetector(ev);
                    return true;
                }
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                resetScreenTimer();
                if (swipeGesture != null) {
                    boolean wasDragging = swipeGesture.isDragging();
                    if (swipeGesture.onTouchEvent(ev, getWidth(), getHeight())) {
                        if (!wasDragging) {
                            cancelTapGestureDetector(ev);
                        }
                        return true;
                    }
                }
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && !chromeShown) {
                    setChromeVisible(true);
                }
                return gestures != null ? gestures.onTouchEvent(ev) : super.onTouchEvent(ev);
            }
        };
        root.setBackgroundColor(Theme.BG);
        setContentView(root);

        album = new AlbumView(this);
        root.addView(album, match());

        LinearLayout page = Ui.column(this);
        pageBox = page;
        int hPad = compact == 1 ? Ui.dp(12f) : Ui.dp(20f);
        int vPad = compact == 1 ? Ui.dp(10f) : Ui.dp(16f);
        page.setPadding(hPad, vPad, hPad, vPad);

        // 1) 顶栏：左侧语音状态胶囊 + 右侧天气胶囊
        LinearLayout topBar = Ui.row(this);
        topBarView = topBar;
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        orb = new StatusOrb(this);
        topBar.addView(orb, Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        View spacer = new View(this);
        topBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        weather = new WeatherView(this);
        topBar.addView(weather, Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        page.addView(topBar, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // 2) 中央舞台：双栏自适应容器（横屏苹果 StandBy 分栏，竖屏上下分布，互不遮挡）
        stageContainer = Ui.row(this);
        stageContainer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stageLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        stageLp.topMargin = Ui.dp(6f);
        stageLp.bottomMargin = Ui.dp(6f);

        leftPane = Ui.column(this);
        leftPane.setGravity(Gravity.CENTER);
        rightPane = Ui.column(this);
        rightPane.setGravity(Gravity.CENTER);

        clock = new ClockView(this);
        leftPane.addView(clock, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        applePlayer = new ApplePlayerCard(this);
        applePlayer.setVisibility(View.GONE);
        leftPane.addView(applePlayer, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        captions = new CaptionStrip(this);
        rightPane.addView(captions, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));

        stageContainer.addView(leftPane, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        rightPane.setVisibility(View.GONE);
        stageContainer.addView(rightPane, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        page.addView(stageContainer, stageLp);

        // 3) 底部居中控制坞 + Web 后台地址提示
        FrameLayout dockWrap = new FrameLayout(this);
        dockWrapView = dockWrap;
        lyricsStrip = new LyricsStrip(this);
        lyricsStrip.setVisibility(View.GONE);
        chrome = new HomeChrome(this);
        FrameLayout.LayoutParams dLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        dLp.gravity = Gravity.CENTER_HORIZONTAL;
        dockWrap.addView(chrome, dLp);
        page.addView(dockWrap, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        webHint = Ui.text(this, "", Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        webHint.setGravity(Gravity.CENTER);
        webHint.setSingleLine(true);
        webHint.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams whLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        whLp.topMargin = Ui.dp(4f);
        page.addView(webHint, whLp);
        Ui.clickable(webHint, new Runnable() {
            @Override
            public void run() {
                open(WebSettingsActivity.class);
            }
        });

        root.addView(page, match());

        // 4) Siri 语音动效层（非拦截触摸，待机零耗时）
        siriOverlay = new SiriEffectOverlay(this);
        root.addView(siriOverlay, match());

        // 5) 亮度/音量手势调节浮动胶囊 HUD（非拦截触摸，拖动时展示）
        gestureHud = new GestureHudView(this);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        hudLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        hudLp.topMargin = Ui.dp(56f);
        root.addView(gestureHud, hudLp);

        buildOverlay(w);
        updateStageLayout(true);
    }

    private void updateStageLayout(boolean force) {
        if (stageContainer == null || leftPane == null || rightPane == null) {
            return;
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        boolean landscape = w > h;
        boolean playerVis = applePlayer != null && applePlayer.getVisibility() == View.VISIBLE;
        boolean captionVis = captions != null && captions.getVisibility() == View.VISIBLE && !captions.isEmpty();

        final int mode;
        if (!playerVis && !captionVis) {
            mode = L_IDLE;
        } else if (landscape) {
            if (playerVis && captionVis) {
                mode = L_LAND_BOTH;
            } else if (playerVis) {
                mode = L_LAND_PLAYER;
            } else {
                mode = L_LAND_CAPTION;
            }
        } else {
            mode = L_PORTRAIT_ACTIVE;
        }

        if (!force && mode == lastLayoutMode) {
            return;
        }
        lastLayoutMode = mode;

        // 仅在「横屏纯播放」时把播放卡摆到右栏与左栏时钟分庭抗礼，其余情况摆在时钟下方或主列中
        ViewGroup targetPlayerParent = (mode == L_LAND_PLAYER) ? rightPane : leftPane;
        if (applePlayer.getParent() != targetPlayerParent) {
            ViewGroup curParent = (ViewGroup) applePlayer.getParent();
            if (curParent != null) {
                curParent.removeView(applePlayer);
            }
            if (targetPlayerParent == leftPane) {
                leftPane.addView(applePlayer);
            } else {
                rightPane.addView(applePlayer, 0);
            }
        }

        if (landscape) {
            stageContainer.setOrientation(LinearLayout.HORIZONTAL);
            stageContainer.setGravity(Gravity.CENTER_VERTICAL);
            if (mode == L_IDLE) {
                clock.setCompact(false);
                restoreClockFlowLayout();
                LinearLayout.LayoutParams lLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT);
                leftPane.setLayoutParams(lLp);
                leftPane.setGravity(Gravity.CENTER);
                rightPane.setVisibility(View.GONE);
            } else if (mode == L_LAND_BOTH) {
                clock.setCompact(true);
                applePlayer.setCompact(true);
                LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 0.46f);
                lLp.rightMargin = Ui.dp(14f);
                leftPane.setLayoutParams(lLp);
                leftPane.setGravity(Gravity.CENTER_HORIZONTAL);

                // 时钟占剩余垂直空间（ClockView 会按受限高度自动等比缩字号），保证上方时钟与下方播控卡片绝不上下截断
                LinearLayout.LayoutParams clkLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, 0, 1f);
                clkLp.gravity = Gravity.CENTER_HORIZONTAL;
                clock.setLayoutParams(clkLp);

                LinearLayout.LayoutParams pLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                pLp.gravity = Gravity.CENTER_HORIZONTAL;
                pLp.topMargin = Ui.dp(6f);
                applePlayer.setLayoutParams(pLp);

                rightPane.setVisibility(View.VISIBLE);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 0.54f);
                rightPane.setLayoutParams(rLp);

                LinearLayout.LayoutParams cLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT);
                captions.setLayoutParams(cLp);
            } else if (mode == L_LAND_PLAYER) {
                clock.setCompact(h < Ui.dp(500));
                applePlayer.setCompact(false);
                restoreClockFlowLayout();
                LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.43f);
                lLp.rightMargin = Ui.dp(16f);
                leftPane.setLayoutParams(lLp);
                leftPane.setGravity(Gravity.CENTER);

                rightPane.setVisibility(View.VISIBLE);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.57f);
                rightPane.setLayoutParams(rLp);

                int pW = Math.min(Math.round(w * 0.50f), Ui.dp(480f));
                LinearLayout.LayoutParams pLp = Ui.llp(pW, LinearLayout.LayoutParams.WRAP_CONTENT);
                pLp.gravity = Gravity.CENTER_HORIZONTAL;
                applePlayer.setLayoutParams(pLp);
            } else {
                clock.setCompact(false);
                restoreClockFlowLayout();
                LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.42f);
                lLp.rightMargin = Ui.dp(16f);
                leftPane.setLayoutParams(lLp);
                leftPane.setGravity(Gravity.CENTER);

                rightPane.setVisibility(View.VISIBLE);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 0.58f);
                rightPane.setLayoutParams(rLp);

                LinearLayout.LayoutParams cLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT);
                captions.setLayoutParams(cLp);
            }
        } else {
            stageContainer.setOrientation(LinearLayout.VERTICAL);
            stageContainer.setGravity(Gravity.CENTER_HORIZONTAL);
            if (mode == L_IDLE) {
                clock.setCompact(false);
                restoreClockFlowLayout();
                leftPane.setLayoutParams(Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT));
                leftPane.setGravity(Gravity.CENTER);
                rightPane.setVisibility(View.GONE);
            } else {
                clock.setCompact(true);
                applePlayer.setCompact(h < Ui.dp(640));
                restoreClockFlowLayout();
                leftPane.setLayoutParams(Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
                leftPane.setGravity(Gravity.CENTER);
                int pW = Math.min(Math.round(w * 0.94f), Ui.dp(520f));
                LinearLayout.LayoutParams pLp = Ui.llp(pW, LinearLayout.LayoutParams.WRAP_CONTENT);
                pLp.gravity = Gravity.CENTER_HORIZONTAL;
                pLp.topMargin = Ui.dp(10f);
                applePlayer.setLayoutParams(pLp);

                if (captionVis) {
                    rightPane.setVisibility(View.VISIBLE);
                    int rW = Math.min(Math.round(w * 0.94f), Ui.dp(560f));
                    LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(rW, 0, 1f);
                    rLp.gravity = Gravity.CENTER_HORIZONTAL;
                    rLp.topMargin = Ui.dp(10f);
                    rightPane.setLayoutParams(rLp);
                    captions.setLayoutParams(Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.MATCH_PARENT));
                } else {
                    rightPane.setVisibility(View.GONE);
                }
            }
        }
    }

    private void restoreClockFlowLayout() {
        if (clock == null) {
            return;
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clock.setLayoutParams(lp);
        clock.setPlacement(Prefs.getString(this, "ui.clockAlign", "center"),
                Prefs.getInt(this, "ui.clockOffsetY", 0));
    }

    private void buildOverlay(int w) {
        overlay = new FrameLayout(this);
        overlay.setVisibility(View.GONE);
        overlay.setAlpha(0f);

        View scrim = new View(this);
        scrim.setBackgroundColor(Theme.alpha(Theme.BG, 0.78f));
        Ui.clickable(scrim, new Runnable() {
            @Override
            public void run() {
            }
        });
        overlay.addView(scrim, match());

        int cardW = Math.min(Math.round(w * 0.86f), Ui.dp(400f));
        cardW = Math.max(cardW, Ui.dp(270f));

        guideCard = buildGuideCard();
        permCard = buildPermCard();

        FrameLayout.LayoutParams gLp = new FrameLayout.LayoutParams(
                cardW, FrameLayout.LayoutParams.WRAP_CONTENT);
        gLp.gravity = Gravity.CENTER;
        overlay.addView(guideCard, gLp);

        FrameLayout.LayoutParams pLp = new FrameLayout.LayoutParams(
                cardW, FrameLayout.LayoutParams.WRAP_CONTENT);
        pLp.gravity = Gravity.CENTER;
        overlay.addView(permCard, pLp);

        root.addView(overlay, match());
    }

    private View buildGuideCard() {
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_SHEET).fill(Theme.CARD);
        card.setPadding(Ui.dp(22f), Ui.dp(20f), Ui.dp(22f), Ui.dp(18f));

        LinearLayout col = Ui.column(this);
        TextView title = Ui.text(this, "先配置 AI 对话服务", Theme.T_HEAD, Theme.TEXT, Theme.medium());
        TextView sub = Ui.text(this, "你可以使用「直连模式」（填 DeepSeek 等大模型密钥），或切换回「小智 AI」官方云端。",
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams subLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(8f);

        LinearLayout btnRow = Ui.row(this);
        LinearLayout.LayoutParams rowLp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = Ui.dp(16f);

        TextView btnDirect = pillButton("配置直连 AI →", Theme.ACCENT);
        Ui.clickable(btnDirect, new Runnable() {
            @Override
            public void run() {
                open(com.xiaozhi.speaker.ui.settings.DirectAiSettingsActivity.class);
            }
        });
        btnRow.addView(btnDirect);

        TextView btnXz = pillButton("使用小智 AI", Theme.TEXT_DIM);
        LinearLayout.LayoutParams xzLp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        xzLp.leftMargin = Ui.dp(10f);
        Ui.clickable(btnXz, new Runnable() {
            @Override
            public void run() {
                Prefs.switchAiMode(HomeActivity.this, false);
                updateOverlays();
            }
        });
        btnRow.addView(btnXz, xzLp);

        col.addView(title);
        col.addView(sub, subLp);
        col.addView(btnRow, rowLp);
        guideWebHint = Ui.text(this, "", Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        LinearLayout.LayoutParams gwhLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        gwhLp.topMargin = Ui.dp(10f);
        col.addView(guideWebHint, gwhLp);
        card.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private View buildPermCard() {
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_SHEET).fill(Theme.CARD);
        card.setPadding(Ui.dp(22f), Ui.dp(20f), Ui.dp(22f), Ui.dp(18f));

        LinearLayout col = Ui.column(this);
        TextView title = Ui.text(this, "需要麦克风权限", Theme.T_HEAD, Theme.TEXT, Theme.medium());
        TextView sub = Ui.text(this, "授权后可用「小智小智 / 小智同学 / 你好小智 / 小智你好」随时唤醒对话。",
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams subLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(8f);
        TextView btn = pillButton("去授权", Theme.ACCENT);
        LinearLayout.LayoutParams btnLp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = Ui.dp(16f);
        Ui.clickable(btn, new Runnable() {
            @Override
            public void run() {
                Perms.ensure(HomeActivity.this, REQ_PERMS, "mic", "notif", "images");
            }
        });

        col.addView(title);
        col.addView(sub, subLp);
        col.addView(btn, btnLp);
        permWebHint = Ui.text(this, "", Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        LinearLayout.LayoutParams pwhLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        pwhLp.topMargin = Ui.dp(10f);
        col.addView(permWebHint, pwhLp);
        card.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private TextView pillButton(String text, int accent) {
        TextView b = Ui.text(this, text, Theme.T_BODY, accent, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(18f), Ui.dp(10f), Ui.dp(18f), Ui.dp(10f));
        Ui.pressable(b, Theme.R_PILL, Theme.alpha(accent, 0.16f), Theme.alpha(accent, 0.28f));
        return b;
    }

    private void bindListeners() {
        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (playerPausedHidden && MusicPlayer.get(HomeActivity.this).isPaused()) {
                    playerPausedHidden = false;
                    syncNowPlaying();
                    return true;
                }
                // 单击屏幕：把自动隐藏的控件叫回来（再闲置会自动收起）
                if (!chromeShown) {
                    setChromeVisible(true);
                    return true;
                }
                return false;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                toggleChrome();
                return true;
            }
        });
        int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        swipeGesture = new ScreenSwipeGesture(touchSlop, new ScreenSwipeGesture.Callback() {
            @Override
            public boolean isGestureEnabled() {
                return overlay == null || overlay.getVisibility() != View.VISIBLE;
            }

            @Override
            public void onDragStart(int zone) {
                if (zone == ScreenSwipeGesture.ZONE_BRIGHTNESS) {
                    float winB = getWindow().getAttributes().screenBrightness;
                    dragStartBrightness = winB > 0f ? winB : DeviceControl.configuredBrightness(HomeActivity.this);
                    dragLastBrightness = dragStartBrightness;
                    if (gestureHud != null) {
                        gestureHud.showValue(zone, dragStartBrightness, Math.round(dragStartBrightness * 100f));
                    }
                } else if (zone == ScreenSwipeGesture.ZONE_VOLUME) {
                    AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) {
                        dragMaxVolume = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                        dragStartVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                        dragLastVolume = dragStartVolume;
                        float ratio = dragStartVolume / (float) dragMaxVolume;
                        if (gestureHud != null) {
                            gestureHud.showValue(zone, ratio, Math.round(ratio * 100f));
                        }
                    }
                }
            }

            @Override
            public void onDragMove(int zone, float deltaY, int height) {
                if (zone == ScreenSwipeGesture.ZONE_BRIGHTNESS) {
                    float b = ScreenSwipeGesture.computeBrightness(dragStartBrightness, deltaY, height);
                    dragLastBrightness = b;
                    applyWindowBrightnessValue(b);
                    if (gestureHud != null) {
                        gestureHud.showValue(zone, b, Math.round(b * 100f));
                    }
                } else if (zone == ScreenSwipeGesture.ZONE_VOLUME) {
                    AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                    if (am == null) {
                        return;
                    }
                    int vol = ScreenSwipeGesture.computeVolume(dragStartVolume, dragMaxVolume, deltaY, height);
                    if (vol != dragLastVolume) {
                        dragLastVolume = vol;
                        try {
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                    float ratio = vol / (float) dragMaxVolume;
                    if (gestureHud != null) {
                        gestureHud.showValue(zone, ratio, Math.round(ratio * 100f));
                    }
                }
            }

            @Override
            public void onDragEnd(int zone) {
                if (zone == ScreenSwipeGesture.ZONE_BRIGHTNESS) {
                    DeviceControl.setBrightness(HomeActivity.this, Math.round(dragLastBrightness * 100f));
                }
                if (gestureHud != null) {
                    gestureHud.scheduleHide();
                }
            }
        });

        orb.setOnOrbClick(new Runnable() {
            @Override
            public void run() {
                onOrbTap();
            }
        });
        orb.setOnOrbLongClick(new Runnable() {
            @Override
            public void run() {
                open(SettingsActivity.class);
            }
        });

        chrome.setOnTalk(new Runnable() {
            @Override
            public void run() {
                onOrbTap();
            }
        });
        chrome.setOnSettings(new Runnable() {
            @Override
            public void run() {
                open(SettingsActivity.class);
            }
        });
        chrome.setOnAlarm(new Runnable() {
            @Override
            public void run() {
                open(AlarmListActivity.class);
            }
        });
        chrome.setOnMusic(new Runnable() {
            @Override
            public void run() {
                open(MusicSettingsActivity.class);
            }
        });
        chrome.setOnThemeToggle(new Runnable() {
            @Override
            public void run() {
                Theme.toggle(HomeActivity.this);
                applyThemeInPlace();
            }
        });
        chrome.setOnMicToggle(new Runnable() {
            @Override
            public void run() {
                toggleMic();
            }
        });

        applePlayer.setListener(new ApplePlayerCard.Listener() {
            @Override
            public void onPlayPause() {
                MusicPlayer mp = MusicPlayer.get(HomeActivity.this);
                if (mp.isPaused()) {
                    mp.resume();
                } else {
                    mp.pause();
                }
                syncNowPlaying();
            }

            @Override
            public void onPrev() {
                MusicPlayer.get(HomeActivity.this).previous();
            }

            @Override
            public void onNext() {
                MusicPlayer.get(HomeActivity.this).next();
            }

            @Override
            public void onSeekBy(int deltaMs) {
                MusicPlayer.get(HomeActivity.this).seekBy(deltaMs);
                syncNowPlaying();
            }

            @Override
            public void onSeekTo(int positionMs) {
                MusicPlayer.get(HomeActivity.this).seekTo(positionMs);
                syncNowPlaying();
            }

            @Override
            public void onCyclePlayMode() {
                MusicPlayer mp = MusicPlayer.get(HomeActivity.this);
                mp.cyclePlayMode();
                Toast2.show(HomeActivity.this, "播放模式：" + mp.playModeText());
                syncNowPlaying();
            }

            @Override
            public void onStop() {
                MusicPlayer.get(HomeActivity.this).stop();
                syncNowPlaying();
            }

            @Override
            public void onOpenDetail() {
                open(MusicSettingsActivity.class);
            }
        });

        weather.setOnRefresh(new Runnable() {
            @Override
            public void run() {
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        syncChrome();
                    }
                }, 800L);
            }
        });
        captions.setOnTap(new Runnable() {
            @Override
            public void run() {
                captions.clear();
            }
        });
        captions.setOnVisibilityChange(new Runnable() {
            @Override
            public void run() {
                updateStageLayout(false);
            }
        });
    }

    private void applyConfig() {
        clock.applyConfig();
        album.onConfigChanged();
        clock.setOnWallpaper(album.hasVisualBackground());
        if (orb != null) {
            orb.refreshWakeHint();
        }

        captions.setMaxLines(Prefs.getInt(this, "ui.captionLines", 6));
        captions.applyTheme();
        if (!Prefs.getBool(this, "ui.subtitles", true)) {
            captions.clear();
        }
        applePlayer.applyTheme();
        if (lyricsStrip != null) {
            lyricsStrip.applyTheme();
            lyricsStrip.configure(Prefs.getString(this, "ui.lyricAlign", "center"));
        }
        positionLyrics();
        syncLyrics();

        siriEffectsOn = Prefs.getBool(this, "ui.siriEffects", true);
        if (siriOverlay != null) {
            siriOverlay.setEffectsEnabled(siriEffectsOn);
            siriOverlay.setState(orbState);
        }
        syncMicDbLoop();

        String city = Prefs.getString(this, "weather.city", "北京");
        if (!hasWeather) {
            // Activity 重建（横竖屏/配置变更）时用最近一次天气事件补回画面，避免闪成「--°」。
            JSONObject cachedWeather = null;
            try {
                cachedWeather = SkillRouter.get(this).lastWeather();
            } catch (Throwable ignored) {
            }
            if (cachedWeather != null) {
                applyWeather(cachedWeather);
            } else {
                weather.showEmpty(city);
            }
        } else {
            weather.setCity(city);
        }
        syncWebHint();
        updateStageLayout(true);
        applyWindowBrightness();
        resetScreenTimer();
        scheduleChromeAutoHide();
    }

    private void syncWebHint() {
        boolean enabled = Prefs.getBool(this, "web.enabled", true);
        boolean show = Prefs.getBool(this, "web.showHint", true);
        WebAdminServer srv = WebAdminServer.get(this);
        String url = enabled && srv.isRunning() ? srv.primaryUrl() : "";
        String line = url.length() > 0 ? ("Web 后台  " + url) : "";
        if (webHint != null) {
            boolean vis = chromeShown && show && line.length() > 0;
            webHint.setText(line);
            webHint.setVisibility(vis ? View.VISIBLE : View.GONE);
        }
        String cardLine = line.length() > 0 ? ("也可以用局域网浏览器访问 " + url + " 进行后台配置") : "";
        if (guideWebHint != null) {
            guideWebHint.setText(cardLine);
            guideWebHint.setVisibility(cardLine.length() > 0 ? View.VISIBLE : View.GONE);
        }
        if (permWebHint != null) {
            permWebHint.setText(cardLine);
            permWebHint.setVisibility(cardLine.length() > 0 ? View.VISIBLE : View.GONE);
        }
    }

    private boolean isConfigured() {
        if (Prefs.getBool(this, "xiaozhi.enabled", true)) {
            return true;
        }
        String ep = Prefs.getString(this, "llm.endpoint", "").trim();
        if (ep.isEmpty()) {
            return false;
        }
        String key = Prefs.getString(this, "llm.apiKey", "").trim();
        if (!key.isEmpty()) {
            return true;
        }
        // 本机或局域网自建大模型（如 Ollama / vLLM）可无需 API Key
        String low = ep.toLowerCase(java.util.Locale.US);
        return low.contains("://localhost") || low.contains("://127.")
                || low.contains("://192.168.") || low.contains("://10.") || low.contains("://172.");
    }

    private void updateOverlays() {
        boolean micOk = Perms.hasMic(this) || Build.VERSION.SDK_INT < 23;
        boolean cfgOk = isConfigured();
        boolean needPerm = !micOk;
        boolean needGuide = micOk && !cfgOk;
        if (!needPerm && !needGuide) {
            overlay.setVisibility(View.GONE);
            return;
        }
        if (guideCard != null) {
            guideCard.setVisibility(needGuide ? View.VISIBLE : View.GONE);
        }
        if (permCard != null) {
            permCard.setVisibility(needPerm ? View.VISIBLE : View.GONE);
        }
        overlay.setVisibility(View.VISIBLE);
        overlay.setAlpha(1f);
    }

    private void onOrbTap() {
        if (StatusOrb.SPEAKING.equals(orbState)) {
            SpeakerService.command(this, "{\"cmd\":\"stop_speak\"}");
            return;
        }
        if (Prefs.micMuted(this)) {
            // 主动点按对话：解除静音再聆听
            SpeakerService.setMicMuted(this, false);
            syncChrome();
        }
        ensureServiceOn();
        SpeakerService.command(this, "{\"cmd\":\"start_listen\"}");
        ding();
    }

    /**
     * 底部坞第一个按钮：麦克风静音开关。
     *
     * <p>只停麦克风采集/唤醒/聆听，不再 stopService——正在播放的音乐、闹钟与天气刷新
     * 都继续运行。常驻服务整体停用仍走设置页/通知栏的「停止」。
     */
    private void toggleMic() {
        boolean serviceUp = Prefs.serviceOn(this) || SpeakerService.isRunning();
        boolean muted = Prefs.micMuted(this);
        if (!serviceUp) {
            // 服务未开：打开常驻服务并同时解除静音
            if (!Perms.hasMic(this) && Build.VERSION.SDK_INT >= 23) {
                Perms.ensure(this, REQ_PERMS, "mic", "notif");
                updateOverlays();
                Toast2.show(this, "请先允许麦克风权限");
                return;
            }
            SpeakerService.setMicMuted(this, false);
            Prefs.setServiceOn(this, true);
            SpeakerService.start(this);
            syncChrome();
            return;
        }
        if (muted) {
            if (!Perms.hasMic(this) && Build.VERSION.SDK_INT >= 23) {
                Perms.ensure(this, REQ_PERMS, "mic", "notif");
                updateOverlays();
                Toast2.show(this, "请先允许麦克风权限");
                return;
            }
            SpeakerService.setMicMuted(this, false);
            Toast2.show(this, "麦克风已开启");
        } else {
            SpeakerService.setMicMuted(this, true);
            Toast2.show(this, "麦克风已静音，音乐不会中断");
        }
        syncChrome();
    }

    private void ensureServiceOn() {
        if (!Prefs.serviceOn(this)) {
            Prefs.setServiceOn(this, true);
        }
        SpeakerService.start(this);
        syncChrome();
    }

    private void toggleChrome() {
        setChromeVisible(!chromeShown);
    }

    /** 统一收口底部控制栏与 Web 提示的显隐（左上角语音状态与右上角天气始终保持可见）。 */
    private void setChromeVisible(boolean visible) {
        chromeShown = visible;
        if (chrome != null) {
            chrome.setChromeVisible(visible, true);
        }
        syncWebHint();
        if (visible) {
            scheduleChromeAutoHide();
        } else {
            ui.removeCallbacks(hideChromeIdle);
        }
    }

    /** 重新计时：闲置 autoHideMs（默认 5s，0 = 不自动隐藏）后收起控件。 */
    private void scheduleChromeAutoHide() {
        ui.removeCallbacks(hideChromeIdle);
        if (!chromeShown) {
            return;
        }
        int ms = Prefs.getInt(this, "ui.autoHideMs", (int) CHROME_IDLE_HIDE_MS);
        if (ms <= 0) {
            return;
        }
        ui.postDelayed(hideChromeIdle, Math.max(1_500, Math.min(ms, 60_000)));
    }

    private void open(Class<?> cls) {
        try {
            startActivity(new Intent(this, cls));
        } catch (Throwable t) {
            Toast2.show(this, "该页面暂不可用");
        }
    }

    private void ding() {
        try {
            if (tone == null) {
                tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
            }
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 110);
        } catch (Throwable ignored) {
        }
    }

    private void registerRx() {
        if (receiverOn) {
            return;
        }
        IntentFilter f = new IntentFilter();
        f.addAction(SpeakerService.ACTION_EVENT);
        f.addAction(SpeakerService.ACTION_STATE);
        f.addAction(SpeakerService.ACTION_RUNNING);
        f.addAction(SpeakerService.ACTION_MIC);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(rx, f);
            }
            receiverOn = true;
        } catch (Throwable t) {
            receiverOn = false;
        }
    }

    private void unregisterRx() {
        if (!receiverOn) {
            return;
        }
        try {
            unregisterReceiver(rx);
        } catch (Throwable ignored) {
        }
        receiverOn = false;
    }

    private static boolean isListeningState(String st) {
        return StatusOrb.WAKED.equals(st)
                || StatusOrb.LISTENING.equals(st)
                || StatusOrb.FOLLOWUP.equals(st);
    }

    private void onState(String st) {
        orbState = st == null ? StatusOrb.SLEEP : st;
        orb.setState(orbState);
        if (siriOverlay != null) {
            siriOverlay.setState(orbState);
        }
        ui.removeCallbacks(hideCaptionIdle);
        if (StatusOrb.WAKED.equals(orbState) || StatusOrb.LISTENING.equals(orbState)) {
            captions.markNewTurn();
        } else if (StatusOrb.SLEEP.equals(orbState)) {
            scheduleCaptionAutoHideIfSleeping();
        }
        syncMicDbLoop();
        syncChrome();
        // 低端机保 TTS/ASR：对话期间暂停动态壁纸（视频解码/HTML canvas 会吃掉两个核），
        // 回到待机再恢复；Activity 不在前台时由生命周期负责暂停，这里不抢回。
        if (resumedUi && album != null) {
            if (StatusOrb.SLEEP.equals(orbState)) {
                album.resume();
            } else {
                album.pause();
            }
        }
        // 说话/聆听时把控件亮出来，方便用户看到状态与按钮
        if (!StatusOrb.SLEEP.equals(orbState) && !chromeShown) {
            setChromeVisible(true);
        } else {
            scheduleChromeAutoHide();
        }
    }

    private void scheduleCaptionAutoHideIfSleeping() {
        ui.removeCallbacks(hideCaptionIdle);
        if (StatusOrb.SLEEP.equals(orbState) && captions != null && captions.getVisibility() == View.VISIBLE) {
            ui.postDelayed(hideCaptionIdle, CAPTION_IDLE_HIDE_MS);
        }
    }

    private void syncMicDbLoop() {
        ui.removeCallbacks(micDbTick);
        if (siriEffectsOn && isListeningState(orbState)) {
            ui.post(micDbTick);
        }
    }

    /**
     * 刷新底部控制坞。
     *
     * <p>麦克风图标 = 常驻服务可用且未静音（只看目标状态，避免 stopService 异步期间
     * 按钮保持旧样子）；状态圆点另看真实存活状态，由 ACTION_RUNNING / ACTION_MIC
     * 广播刷新。
     */
    private void syncChrome() {
        boolean running = SpeakerService.isRunning();
        boolean serviceUp = Prefs.serviceOn(this) || running;
        boolean micOn = serviceUp && !Prefs.micMuted(this);
        if (chrome != null) {
            chrome.setMicOn(micOn);
            chrome.setServiceRunning(micOn && running);
        }
    }

    private void syncNowPlaying() {
        MusicPlayer mp = MusicPlayer.get(this);
        ui.removeCallbacks(hidePlayerPaused);
        if (!mp.isActive()) {
            playerPausedHidden = false;
            applePlayer.render(mp);
        } else if (mp.isPaused()) {
            if (playerPausedHidden) {
                applePlayer.setVisibility(View.GONE);
            } else {
                applePlayer.render(mp);
                ui.postDelayed(hidePlayerPaused, PLAYER_PAUSE_HIDE_MS);
            }
        } else {
            playerPausedHidden = false;
            applePlayer.render(mp);
        }
        syncLyrics();
        updateStageLayout(false);
        ui.removeCallbacks(progressTick);
        boolean playing = mp.isPlaying();
        if (playing) {
            ui.post(progressTick);
        }
        syncUiJankMonitor(playing);
    }

    /**
     * 按设置把歌词条安插在首页主列的顶部或底部（底部位于播放坞栏上方）。
     * 只在位置真正变化时 remove/add，避免普通刷新导致重排与闪动。
     */
    private void positionLyrics() {
        if (lyricsStrip == null || pageBox == null || topBarView == null || dockWrapView == null) {
            return;
        }
        String pos = Prefs.getString(this, "ui.lyricPosition", "bottom");
        if (!"top".equals(pos)) {
            pos = "bottom";
        }
        if (pos.equals(lyricPosition) && lyricsStrip.getParent() == pageBox) {
            return;
        }
        ViewGroup parent = (ViewGroup) lyricsStrip.getParent();
        if (parent != null) {
            parent.removeView(lyricsStrip);
        }
        int index;
        if ("top".equals(pos)) {
            int topIdx = pageBox.indexOfChild(topBarView);
            index = topIdx < 0 ? 0 : topIdx + 1;
        } else {
            int dockIdx = pageBox.indexOfChild(dockWrapView);
            index = dockIdx < 0 ? pageBox.getChildCount() : dockIdx;
        }
        LinearLayout.LayoutParams lp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(4f);
        lp.bottomMargin = Ui.dp(4f);
        pageBox.addView(lyricsStrip, index, lp);
        lyricPosition = pos;
    }

    /** 只有「开启歌词 + 正在播放音乐 + 已取到歌词 + 播控卡可见」时才展示歌词条。 */
    private void syncLyrics() {
        if (lyricsStrip == null || applePlayer == null) {
            return;
        }
        MusicPlayer mp = MusicPlayer.get(this);
        boolean enabled = Prefs.getBool(this, "ui.lyrics", true);
        boolean show = enabled && mp.isActive() && !mp.isPictureBook() && mp.hasLyrics()
                && applePlayer.getVisibility() == View.VISIBLE;
        if (!show) {
            lyricsStrip.setVisibility(View.GONE);
            return;
        }
        positionLyrics();
        lyricsStrip.setVisibility(View.VISIBLE);
        lyricsStrip.bind(mp, mp.currentPositionMs());
    }

    /** 只在播放音乐期间用 Choreographer 统计主线程掉帧；停止时落一条摘要日志。 */
    private void syncUiJankMonitor(boolean playing) {
        if (playing && !uiJankOn) {
            uiJankOn = true;
            float hz = 60f;
            try {
                Display d = getWindowManager().getDefaultDisplay();
                if (d != null) {
                    hz = d.getRefreshRate();
                }
            } catch (Throwable ignored) {
            }
            PerfDiag.startUiMonitor(hz);
            Choreographer.getInstance().postFrameCallback(jankFrame);
        } else if (!playing && uiJankOn) {
            uiJankOn = false;
            Choreographer.getInstance().removeFrameCallback(jankFrame);
            PerfDiag.stopUiMonitor();
            String s = PerfDiag.uiSummary();
            if (!"none".equals(s)) {
                Logs.i(TAG, "music jank summary: " + s);
            }
        }
    }

    private void onEvent(String type, String json) {
        if (type == null) {
            return;
        }
        JSONObject o = null;
        if (json != null && json.length() > 0) {
            try {
                o = new JSONObject(json);
            } catch (Throwable ignored) {
            }
        }
        if ("state".equals(type)) {
            if (o != null) {
                onState(o.optString("state", StatusOrb.SLEEP));
            }
        } else if ("wake".equals(type)) {
            // 应答音「我在」由常驻服务 WakeAck 统一播放（息屏/后台也能响），主页不再重复叮一声
            onState(StatusOrb.WAKED);
        } else if ("xiaozhi_status".equals(type)) {
            if (o != null) {
                orb.setConnectionStatus(o.optString("state", ""), o.optString("msg", ""));
            }
        } else if ("music_state".equals(type)) {
            playerPausedHidden = false;
            syncNowPlaying();
        } else if ("asr_partial".equals(type)) {
            ui.removeCallbacks(hideCaptionIdle);
            if (subtitlesOn() && o != null) {
                captions.showPartialUser(o.optString("text", ""));
            }
        } else if ("asr_final".equals(type)) {
            ui.removeCallbacks(hideCaptionIdle);
            if (subtitlesOn() && o != null) {
                captions.addUser(o.optString("text", ""));
            }
        } else if ("reply_delta".equals(type)) {
            ui.removeCallbacks(hideCaptionIdle);
            if (subtitlesOn() && o != null) {
                captions.appendReply(o.optString("text", ""));
            }
        } else if ("reply_final".equals(type)) {
            if (subtitlesOn() && o != null) {
                captions.finalizeReply(o.optString("text", ""));
            }
            scheduleCaptionAutoHideIfSleeping();
        } else if ("weather".equals(type)) {
            applyWeather(o);
        } else if ("error".equals(type)) {
            String msg = o == null ? "" : o.optString("msg", "");
            Toast2.show(this, msg.length() > 0 ? msg : "出错了，稍后再试");
        } else if ("notice".equals(type)) {
            String msg = o == null ? "" : o.optString("msg", "");
            if (msg.length() > 0) {
                Toast2.show(this, msg);
            }
        }
    }

    private boolean subtitlesOn() {
        return Prefs.getBool(this, "ui.subtitles", true);
    }

    /** 把一条 weather 事件（或缓存的最近一次事件）画到右上角天气胶囊。 */
    private void applyWeather(JSONObject o) {
        if (o == null || weather == null) {
            return;
        }
        hasWeather = true;
        weather.setWeather(o.optString("city", ""),
                o.optDouble("temp", 0d), o.optInt("code", -1),
                o.optDouble("high", 0d), o.optDouble("low", 0d),
                o.optString("desc", ""));
    }

    /** 取消单击/双击检测器，避免左右滑动手势结束后误触发单击或双击。 */
    private void cancelTapGestureDetector(MotionEvent source) {
        if (gestures == null || source == null) {
            return;
        }
        MotionEvent cancel = MotionEvent.obtain(source);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        gestures.onTouchEvent(cancel);
        cancel.recycle();
    }

    /** 把 ui.brightness 应用到当前窗口。 */
    private void applyWindowBrightness() {
        applyWindowBrightnessValue(DeviceControl.configuredBrightness(this));
    }

    private void applyWindowBrightnessValue(float b) {
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = Math.max(0.01f, Math.min(1f, b));
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    private void resetScreenTimer() {
        ui.removeCallbacks(screenOff);
        boolean keepOn = Prefs.getBool(this, "ui.keepScreenOn", true);
        int min = Prefs.getInt(this, "ui.screenOffMin", 0);
        if (keepOn) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            return;
        }
        if (min <= 0) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui.postDelayed(screenOff, min * 60000L);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            Ui.fullscreen(this);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateStageLayout(true);
    }

    /**
     * 原地切换浅/深色主题：不重建 Activity。
     *
     * <p>重建会连带重新加载壁纸、重置天气、重启常驻服务并触发一次强制天气刷新，
     * 之前「点一下深浅色切换才有背景 / 天气被带着刷新」就是这些副作用。这里只
     * 刷新已有视图的颜色，壁纸、天气与底部坞状态原样保留。
     */
    private void applyThemeInPlace() {
        Theme.apply(this);
        appliedDark = Theme.isDark();
        try {
            getWindow().setBackgroundDrawable(new ColorDrawable(Theme.BG));
        } catch (Throwable ignored) {
        }
        if (root != null) {
            root.setBackgroundColor(Theme.BG);
        }
        if (orb != null) {
            orb.refreshTheme();
        }
        if (weather != null) {
            weather.refreshTheme();
        }
        if (clock != null) {
            clock.refreshTheme();
        }
        if (chrome != null) {
            chrome.refreshTheme();
        }
        if (webHint != null) {
            webHint.setTextColor(Theme.TEXT_FAINT);
        }
        if (gestureHud != null) {
            gestureHud.applyTheme();
        }
        rebuildOverlayForTheme();
        applyConfig();
        syncChrome();
        updateOverlays();
        Ui.fullscreen(this);
    }

    /** 引导/权限浮层在构建时缓存了主题色，切主题时整体重建。 */
    private void rebuildOverlayForTheme() {
        if (root == null || overlay == null) {
            return;
        }
        root.removeView(overlay);
        overlay = null;
        guideCard = null;
        permCard = null;
        guideWebHint = null;
        permWebHint = null;
        buildOverlay(getResources().getDisplayMetrics().widthPixels);
        syncWebHint();
        updateOverlays();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumedUi = true;
        Theme.apply(this);
        if (Theme.isDark() != appliedDark) {
            applyThemeInPlace();
        }
        Ui.fullscreen(this);
        applyWindowBrightness();
        ui.removeCallbacks(tick);
        ui.post(tick);
        album.resume();
        if (!StatusOrb.SLEEP.equals(orbState)) {
            // 回到前台时若对话仍在进行，继续保持动态壁纸暂停以让出 CPU
            album.pause();
        }
        clock.setOnWallpaper(album.hasVisualBackground());
        if (siriOverlay != null) {
            siriOverlay.resume();
        }
        updateOverlays();
        syncChrome();
        syncNowPlaying();
        scheduleCaptionAutoHideIfSleeping();
        syncMicDbLoop();
        syncWebHint();
        updateStageLayout(true);
        resetScreenTimer();
        String resumeMsg = UpdateManager.get(this).resumePendingInstall(this);
        if (resumeMsg != null) {
            Toast2.show(this, resumeMsg);
        }
        maybePromptUpdateInstall(UpdateManager.get(this).getState());
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumedUi = false;
        ui.removeCallbacks(tick);
        ui.removeCallbacks(progressTick);
        ui.removeCallbacks(micDbTick);
        ui.removeCallbacks(screenOff);
        ui.removeCallbacks(hideCaptionIdle);
        ui.removeCallbacks(hidePlayerPaused);
        syncUiJankMonitor(false);
        if (siriOverlay != null) {
            siriOverlay.pause();
        }
        if (gestureHud != null) {
            gestureHud.hideImmediate();
        }
        album.pause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterRx();
        Prefs.removeListener(prefsListener);
        WebAdminServer.get(this).removeListener(webStatusListener);
        UpdateManager.get(this).removeListener(updateListener);
        if (updateDialog != null) {
            try {
                updateDialog.dismiss();
            } catch (Throwable ignored) {
            }
            updateDialog = null;
        }
        ui.removeCallbacksAndMessages(null);
        if (album != null) {
            album.release();
        }
        if (orb != null) {
            orb.release();
        }
        if (tone != null) {
            try {
                tone.release();
            } catch (Throwable ignored) {
            }
            tone = null;
        }
    }

    private void maybePromptUpdateInstall(UpdateManager.State s) {
        if (!resumedUi || isFinishing() || s == null || s.checking || s.downloading
                || !s.downloaded || s.info == null) {
            return;
        }
        final String version = s.info.version;
        if (version == null || version.length() == 0 || version.equals(dismissedUpdateVersion)) {
            return;
        }
        if (updateDialog != null && updateDialog.isShowing()) {
            return;
        }
        updateDialog = new AlertDialog.Builder(this)
                .setTitle("发现新版本 v" + version)
                .setMessage("更新包已下载完成并通过校验，是否立即安装？")
                .setPositiveButton("立即安装", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dismissedUpdateVersion = version;
                        String msg = UpdateManager.get(HomeActivity.this).installDownloaded(HomeActivity.this);
                        if (msg != null) {
                            Toast2.show(HomeActivity.this, msg);
                        }
                    }
                })
                .setNegativeButton("稍后", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dismissedUpdateVersion = version;
                    }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(DialogInterface dialog) {
                        dismissedUpdateVersion = version;
                    }
                })
                .create();
        try {
            updateDialog.show();
        } catch (Throwable t) {
            updateDialog = null;
            Logs.w("XZHome", "弹出更新安装确认框失败", t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_PERMS) {
            updateOverlays();
            syncChrome();
            if (Prefs.serviceOn(this)) {
                SpeakerService.start(this);
            }
        }
    }

    @Override
    public void onBackPressed() {
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }
}
