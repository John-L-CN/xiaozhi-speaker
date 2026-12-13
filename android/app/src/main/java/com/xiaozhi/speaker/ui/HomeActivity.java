package com.xiaozhi.speaker.ui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.alarm.AlarmListActivity;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.ui.settings.AlbumSettingsActivity;
import com.xiaozhi.speaker.ui.settings.XiaozhiSettingsActivity;
import com.xiaozhi.speaker.ui.settings.SettingsActivity;
import com.xiaozhi.speaker.util.Perms;

import org.json.JSONObject;

/**
 * 横屏常驻主页：相册背景 + 时钟/天气 + 中央状态球 + 底部字幕 + 右下圆钮。
 *
 * <p>所有视图用代码构建（FrameLayout 分层），事件来自
 * {@link SpeakerService#ACTION_EVENT} / {@link SpeakerService#ACTION_STATE} 广播，
 * 配置来自 {@link Prefs}，动画统一由本页一个 {@link Handler} 与属性动画驱动。
 */
public class HomeActivity extends Activity {

    private static final int REQ_PERMS = 100;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            clock.tick();
            ui.postDelayed(this, 500L);
        }
    };
    private final Runnable screenOff = new Runnable() {
        @Override
        public void run() {
            // 到点撤销常亮，交回系统息屏策略
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    };

    private FrameLayout root;
    private AlbumView album;
    private ClockView clock;
    private WeatherView weather;
    private StatusOrb orb;
    private CaptionStrip captions;
    private HomeChrome chrome;

    private FrameLayout overlay;
    private View guideCard;
    private View permCard;

    private GestureDetector gestures;
    private ToneGenerator tone;

    private String orbState = StatusOrb.SLEEP;
    private boolean hasWeather;
    private boolean receiverOn;
    private boolean chromeShown = true;

    private final Prefs.Listener prefsListener = new Prefs.Listener() {
        @Override
        public void onConfigChanged(JSONObject cfg) {
            applyConfig();
            updateOverlays();
        }
    };

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null) {
                return;
            }
            String action = intent.getAction();
            if (SpeakerService.ACTION_STATE.equals(action)) {
                String st = intent.getStringExtra("state");
                if (st != null && st.length() > 0) {
                    onState(st);
                }
            } else if (SpeakerService.ACTION_EVENT.equals(action)) {
                String type = intent.getStringExtra("type");
                String json = intent.getStringExtra("json");
                onEvent(type, json);
            }
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.fullscreen(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        buildUi();
        bindListeners();

        registerRx();
        Prefs.addListener(prefsListener);
        // 进程启动时补排闹钟（AlarmManager 里的定时器在进程/设备重启后会丢）
        try {
            com.xiaozhi.speaker.data.AlarmStore.all(this);
        } catch (Throwable ignored) {
        }

        Perms.ensure(this, REQ_PERMS, "mic", "notif");
        applyConfig();
        updateOverlays();

        if (Prefs.serviceOn(this)) {
            SpeakerService.start(this);
            // 启动后顺手取一次天气；无网络/无配置时不会有害
            SpeakerService.command(this, "{\"cmd\":\"weather_refresh\"}");
        }
        syncChrome();

        resetScreenTimer();
    }

    // ---- 视图装配 ----

    private void buildUi() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        int edge = Math.max(Ui.dp(22f), Math.round(w * 0.026f));

        root = new FrameLayout(this);
        root.setBackgroundColor(Theme.BG);
        setContentView(root);

        album = new AlbumView(this);
        root.addView(album, match());

        clock = new ClockView(this);
        FrameLayout.LayoutParams clockLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        clockLp.gravity = Gravity.LEFT | Gravity.TOP;
        clockLp.leftMargin = edge;
        clockLp.topMargin = Math.max(Ui.dp(18f), Math.round(h * 0.065f));
        root.addView(clock, clockLp);

        weather = new WeatherView(this);
        FrameLayout.LayoutParams wLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        wLp.gravity = Gravity.RIGHT | Gravity.TOP;
        wLp.rightMargin = edge;
        wLp.topMargin = clockLp.topMargin;
        root.addView(weather, wLp);

        orb = new StatusOrb(this);
        FrameLayout.LayoutParams oLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        oLp.gravity = Gravity.CENTER;
        oLp.bottomMargin = Ui.dp(40f); // 视觉重心略高于几何中心
        root.addView(orb, oLp);

        captions = new CaptionStrip(this);
        FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(
                Math.max(Ui.dp(300f), Math.round(w * 0.64f)),
                FrameLayout.LayoutParams.WRAP_CONTENT);
        cLp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM;
        cLp.bottomMargin = Math.max(Ui.dp(16f), Math.round(h * 0.035f));
        root.addView(captions, cLp);

        chrome = new HomeChrome(this);
        root.addView(chrome, match());

        buildOverlay(w, h);
    }

    private void buildOverlay(int w, int h) {
        overlay = new FrameLayout(this);
        overlay.setVisibility(View.GONE);
        overlay.setAlpha(0f);

        View scrim = new View(this);
        scrim.setBackgroundColor(Theme.alpha(Theme.BG, 0.72f));
        Ui.clickable(scrim, new Runnable() {
            @Override
            public void run() {
                // 吞掉遮罩上的点击，避免误触背景
            }
        });
        overlay.addView(scrim, match());

        int cardW = Math.min((int) (w * 0.46f), Ui.dp(430f));
        cardW = Math.max(cardW, Ui.dp(320f));

        guideCard = buildGuideCard(cardW);
        permCard = buildPermCard(cardW);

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

    private View buildGuideCard(int width) {
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_SHEET).fill(Theme.alpha(Theme.CARD, 0.96f));
        card.setPadding(Ui.dp(24f), Ui.dp(22f), Ui.dp(24f), Ui.dp(20f));

        LinearLayout col = Ui.column(this);
        TextView title = Ui.text(this, "先连接小智 AI", Theme.T_TITLE, Theme.TEXT, Theme.medium());
        TextView sub = Ui.text(this, "填好 ASR 与 LLM 端点后，小智才能真正听懂你。",
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams subLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(8f);
        TextView btn = pillButton("去配置 →", Theme.ACCENT);
        LinearLayout.LayoutParams btnLp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = Ui.dp(18f);
        Ui.clickable(btn, new Runnable() {
            @Override
            public void run() {
                open(XiaozhiSettingsActivity.class);
            }
        });

        col.addView(title);
        col.addView(sub, subLp);
        col.addView(btn, btnLp);
        card.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private View buildPermCard(int width) {
        SoftCard card = new SoftCard(this);
        card.radius(Theme.R_SHEET).fill(Theme.alpha(Theme.CARD, 0.96f));
        card.setPadding(Ui.dp(24f), Ui.dp(22f), Ui.dp(24f), Ui.dp(20f));

        LinearLayout col = Ui.column(this);
        TextView title = Ui.text(this, "需要麦克风权限", Theme.T_TITLE, Theme.TEXT, Theme.medium());
        TextView sub = Ui.text(this, "小智靠麦克风听你说话。授权后即可用「小智小智」唤醒。",
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams subLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(8f);
        TextView btn = pillButton("去授权", Theme.ACCENT);
        LinearLayout.LayoutParams btnLp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = Ui.dp(18f);
        Ui.clickable(btn, new Runnable() {
            @Override
            public void run() {
                Perms.ensure(HomeActivity.this, REQ_PERMS, "mic", "notif", "images");
            }
        });

        col.addView(title);
        col.addView(sub, subLp);
        col.addView(btn, btnLp);
        card.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private TextView pillButton(String text, int accent) {
        TextView b = Ui.text(this, text, Theme.T_HEAD, accent, Theme.medium());
        b.setGravity(Gravity.CENTER);
        b.setPadding(Ui.dp(18f), Ui.dp(11f), Ui.dp(18f), Ui.dp(11f));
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
            public boolean onDoubleTap(MotionEvent e) {
                toggleChrome();
                return true;
            }
        });
        root.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                resetScreenTimer();
                return gestures.onTouchEvent(e);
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
        chrome.setOnAlbum(new Runnable() {
            @Override
            public void run() {
                open(AlbumSettingsActivity.class);
            }
        });
        chrome.setOnMicToggle(new Runnable() {
            @Override
            public void run() {
                toggleMic();
            }
        });

        weather.setOnRefresh(new Runnable() {
            @Override
            public void run() {
                // command 会在服务未运行时自启，稍后再对齐一次 chrome 状态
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
    }

    // ---- 配置 ----

    private void applyConfig() {
        clock.applyConfig();
        album.onConfigChanged();
        captions.setMaxLines(Prefs.getInt(this, "ui.captionLines", 3));
        if (!Prefs.getBool(this, "ui.subtitles", true)) {
            captions.clear();
        }
        String city = Prefs.getString(this, "weather.city", "北京");
        if (!hasWeather) {
            weather.showEmpty(city);
        } else {
            weather.setCity(city);
        }
        applyClockPlacement();
        long clockTop = Math.max(Ui.dp(18f), Math.round(getResources().getDisplayMetrics().heightPixels * 0.065f));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) clock.getLayoutParams();
        lp.topMargin = (int) clockTop;
        clock.setLayoutParams(lp);
        FrameLayout.LayoutParams wl = (FrameLayout.LayoutParams) weather.getLayoutParams();
        wl.topMargin = (int) clockTop;
        weather.setLayoutParams(wl);
        resetScreenTimer();
    }

    private void applyClockPlacement() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) clock.getLayoutParams();
        if (clock.isMinimal()) {
            lp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
        } else {
            lp.gravity = Gravity.LEFT | Gravity.TOP;
        }
        clock.setLayoutParams(lp);
    }

    /**
     * 是否已经「能用」：现在只有小智一条链路，所以只要启用就算配置好了；
     * 真正的连接/激活状态在小智页里看。
     */
    private boolean isConfigured() {
        return Prefs.getBool(this, "xiaozhi.enabled", true);
    }

    private void updateOverlays() {
        boolean micOk = Perms.hasMic(this) || Build.VERSION.SDK_INT < 23;
        boolean cfgOk = isConfigured();
        boolean needPerm = !micOk;
        boolean needGuide = micOk && !cfgOk;
        if (!needPerm && !needGuide) {
            if (overlay.getVisibility() == View.VISIBLE) {
                overlay.animate().alpha(0f).setDuration(Theme.DUR).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        overlay.setVisibility(View.GONE);
                    }
                }).start();
            }
            return;
        }
        if (guideCard != null) {
            guideCard.setVisibility(needGuide ? View.VISIBLE : View.GONE);
        }
        if (permCard != null) {
            permCard.setVisibility(needPerm ? View.VISIBLE : View.GONE);
        }
        if (overlay.getVisibility() != View.VISIBLE) {
            overlay.setVisibility(View.VISIBLE);
            overlay.setAlpha(0f);
        }
        overlay.animate().alpha(1f).setDuration(Theme.DUR).start();
    }

    // ---- 交互 ----

    private void onOrbTap() {
        if (StatusOrb.SPEAKING.equals(orbState)) {
            SpeakerService.command(this, "{\"cmd\":\"stop_speak\"}");
            return;
        }
        ensureServiceOn();
        SpeakerService.command(this, "{\"cmd\":\"start_listen\"}");
        ding();
    }

    private void toggleMic() {
        boolean on = !Prefs.serviceOn(this);
        if (on && !Perms.hasMic(this) && Build.VERSION.SDK_INT >= 23) {
            Perms.ensure(this, REQ_PERMS, "mic", "notif");
            updateOverlays();
            Toast2.show(this, "请先允许麦克风权限");
            return;
        }
        Prefs.setServiceOn(this, on);
        if (on) {
            SpeakerService.start(this);
        } else {
            SpeakerService.stop(this);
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
        chromeShown = !chromeShown;
        chrome.setChromeVisible(chromeShown, true);
        // 全屏时钟模式：天气一起退场，只留时间与背景
        if (chromeShown) {
            weather.setVisibility(View.VISIBLE);
        }
        weather.animate().alpha(chromeShown ? 1f : 0f)
                .setDuration(Theme.DUR_SLOW).setInterpolator(
                        new android.view.animation.AccelerateDecelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!chromeShown) {
                            weather.setVisibility(View.INVISIBLE);
                        }
                    }
                }).start();
    }

    private void open(Class<?> cls) {
        try {
            startActivity(new Intent(this, cls));
        } catch (Throwable t) {
            Toast2.show(this, "该页面暂不可用");
        }
    }

    /** 唤醒「叮」：ToneGenerator 系统音，不引入音频资源。 */
    private void ding() {
        try {
            if (tone == null) {
                tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 45);
            }
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 110);
        } catch (Throwable ignored) {
        }
    }

    // ---- 广播 ----

    private void registerRx() {
        if (receiverOn) {
            return;
        }
        IntentFilter f = new IntentFilter();
        f.addAction(SpeakerService.ACTION_EVENT);
        f.addAction(SpeakerService.ACTION_STATE);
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

    private void onState(String st) {
        orbState = st;
        orb.setState(st);
        syncChrome();
    }

    /** 让右下麦克风按钮与左下胶囊始终反映真实的开关状态。 */
    private void syncChrome() {
        boolean on = Prefs.serviceOn(this) || SpeakerService.isRunning();
        chrome.setMicOn(on);
        chrome.setServiceRunning(on);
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
            ding();
            onState(StatusOrb.WAKED);
        } else if ("asr_partial".equals(type)) {
            if (subtitlesOn() && o != null) {
                captions.showPartialUser(o.optString("text", ""));
            }
        } else if ("asr_final".equals(type)) {
            if (subtitlesOn() && o != null) {
                captions.addUser(o.optString("text", ""));
            }
        } else if ("reply_delta".equals(type)) {
            if (subtitlesOn() && o != null) {
                captions.appendReply(o.optString("text", ""));
            }
        } else if ("reply_final".equals(type)) {
            if (subtitlesOn() && o != null) {
                captions.finalizeReply(o.optString("text", ""));
            }
        } else if ("weather".equals(type)) {
            if (o != null) {
                hasWeather = true;
                weather.setWeather(o.optString("city", ""),
                        o.optDouble("temp", 0d), o.optInt("code", -1),
                        o.optDouble("high", 0d), o.optDouble("low", 0d),
                        o.optString("desc", ""));
            }
        } else if ("error".equals(type)) {
            String msg = o == null ? "" : o.optString("msg", "");
            Toast2.show(this, msg.length() > 0 ? msg : "出错了，稍后再试");
        }
        // speak_start / speak_end / barge_in / enroll / log / cmd_result：主页不需要处理
    }

    private boolean subtitlesOn() {
        return Prefs.getBool(this, "ui.subtitles", true);
    }

    // ---- 息屏计时 ----

    private void resetScreenTimer() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui.removeCallbacks(screenOff);
        int min = Prefs.getInt(this, "ui.screenOffMin", 0);
        if (min > 0) {
            ui.postDelayed(screenOff, min * 60000L);
        }
    }

    // ---- 生命周期 ----

    @Override
    protected void onResume() {
        super.onResume();
        ui.removeCallbacks(tick);
        ui.post(tick);
        album.resume();
        updateOverlays();
        syncChrome();
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
        ui.removeCallbacks(screenOff);
        album.pause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterRx();
        Prefs.removeListener(prefsListener);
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
        // 常驻主页：返回键不退到黑屏，交给系统回到桌面
        moveTaskToBack(true);
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
    }
}
