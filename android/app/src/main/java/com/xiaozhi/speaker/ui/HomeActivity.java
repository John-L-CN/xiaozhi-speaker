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
import android.text.TextUtils;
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
import com.xiaozhi.speaker.service.MusicPlayer;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.alarm.AlarmListActivity;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;
import com.xiaozhi.speaker.ui.settings.MusicSettingsActivity;
import com.xiaozhi.speaker.ui.settings.SettingsActivity;
import com.xiaozhi.speaker.ui.settings.WebSettingsActivity;
import com.xiaozhi.speaker.ui.settings.XiaozhiSettingsActivity;
import com.xiaozhi.speaker.util.Perms;
import com.xiaozhi.speaker.web.WebAdminServer;
import com.xiaozhi.speaker.web.WebAdminService;

import org.json.JSONObject;

/**
 * 主屏：极简三段式苹果风排版（顶栏状态+天气 / 居中自适应时钟+播放+字幕 / 底部居中控制坞）。
 */
public class HomeActivity extends Activity {

    private static final int REQ_PERMS = 101;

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
    private LinearLayout nowPlayingBar;
    private TextView nowPlayingTitle;
    private TextView nowPlayingPause;
    private FrameLayout overlay;
    private View guideCard;
    private View permCard;
    private TextView webHint;
    private TextView guideWebHint;
    private TextView permWebHint;

    private GestureDetector gestures;
    private ToneGenerator tone;
    private boolean hasWeather;
    private boolean chromeShown = true;
    private boolean receiverOn;
    private String orbState = StatusOrb.SLEEP;
    private boolean appliedDark;

    private final Prefs.Listener prefsListener = new Prefs.Listener() {
        @Override
        public void onConfigChanged(JSONObject cfg) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    Theme.apply(HomeActivity.this);
                    if (Theme.isDark() != appliedDark) {
                        recreate();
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
            if (SpeakerService.ACTION_EVENT.equals(act)) {
                onEvent(intent.getStringExtra("type"), intent.getStringExtra("json"));
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Theme.apply(this);
        appliedDark = Theme.isDark();
        Theme.applySystemBars(this);
        buildUi();
        bindListeners();

        registerRx();
        Prefs.addListener(prefsListener);
        WebAdminServer.get(this).addListener(webStatusListener);
        try {
            com.xiaozhi.speaker.data.AlarmStore.all(this);
        } catch (Throwable ignored) {
        }

        Perms.ensure(this, REQ_PERMS, "mic", "notif");
        applyConfig();
        updateOverlays();
        syncNowPlaying();

        if (Prefs.serviceOn(this)) {
            SpeakerService.start(this);
            SpeakerService.command(this, "{\"cmd\":\"weather_refresh\"}");
        }
        WebAdminService.sync(this);
        syncWebHint();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                syncWebHint();
            }
        }, 3000L);
        syncChrome();
        resetScreenTimer();
    }

    private void buildUi() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int compact = (w < Ui.dp(500) || dm.heightPixels < Ui.dp(460)) ? 1 : 0;

        root = new FrameLayout(this);
        root.setBackgroundColor(Theme.BG);
        setContentView(root);

        album = new AlbumView(this);
        root.addView(album, match());

        LinearLayout page = Ui.column(this);
        int hPad = compact == 1 ? Ui.dp(12f) : Ui.dp(20f);
        int vPad = compact == 1 ? Ui.dp(10f) : Ui.dp(16f);
        page.setPadding(hPad, vPad, hPad, vPad);

        // 1) 顶栏：左侧语音状态胶囊 + 右侧天气胶囊（中间弹性留白）
        LinearLayout topBar = Ui.row(this);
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

        // 2) 中央舞台：居中时钟 + 正在播放胶囊 + 对话字幕（占用剩余全部高度）
        LinearLayout centerStage = Ui.column(this);
        centerStage.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams centerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        centerLp.topMargin = Ui.dp(6f);
        centerLp.bottomMargin = Ui.dp(6f);

        clock = new ClockView(this);
        centerStage.addView(clock, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        nowPlayingBar = buildNowPlayingBar();
        int barMax = Math.min(Math.round(w * 0.90f), Ui.dp(420f));
        LinearLayout.LayoutParams npLp = Ui.llp(barMax, LinearLayout.LayoutParams.WRAP_CONTENT);
        npLp.gravity = Gravity.CENTER_HORIZONTAL;
        npLp.topMargin = Ui.dp(8f);
        centerStage.addView(nowPlayingBar, npLp);

        captions = new CaptionStrip(this);
        int capW = Math.min(Math.round(w * 0.92f), Ui.dp(540f));
        LinearLayout.LayoutParams cLp = Ui.llp(capW, LinearLayout.LayoutParams.WRAP_CONTENT);
        cLp.gravity = Gravity.CENTER_HORIZONTAL;
        cLp.topMargin = Ui.dp(8f);
        centerStage.addView(captions, cLp);

        page.addView(centerStage, centerLp);

        // 3) 底部居中控制坞 + Web 后台地址提示
        FrameLayout dockWrap = new FrameLayout(this);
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
        buildOverlay(w);
    }

    private LinearLayout buildNowPlayingBar() {
        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(14f), Ui.dp(8f), Ui.dp(10f), Ui.dp(8f));
        Ui.bg(bar, Ui.roundStroke(Theme.CARD, 999f, Theme.STROKE, 0.8f));
        bar.setVisibility(View.GONE);

        nowPlayingTitle = Ui.text(this, "", Theme.T_SUB, Theme.TEXT, Theme.medium());
        nowPlayingTitle.setSingleLine(true);
        nowPlayingTitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = Ui.llp(0, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.weight = 1f;
        bar.addView(nowPlayingTitle, tlp);
        Ui.clickable(nowPlayingTitle, new Runnable() {
            @Override
            public void run() {
                open(MusicSettingsActivity.class);
            }
        });

        nowPlayingPause = Ui.text(this, "暂停", Theme.T_SUB, Theme.ACCENT, Theme.medium());
        nowPlayingPause.setPadding(Ui.dp(10f), Ui.dp(4f), Ui.dp(10f), Ui.dp(4f));
        Ui.pressable(nowPlayingPause, 999f, Theme.ACCENT_DIM, Theme.CARD_PRESS);
        Ui.clickable(nowPlayingPause, new Runnable() {
            @Override
            public void run() {
                MusicPlayer mp = MusicPlayer.get(HomeActivity.this);
                if (mp.state() == MusicPlayer.S_PAUSED) {
                    mp.resume();
                } else {
                    mp.pause();
                }
                syncNowPlaying();
            }
        });
        LinearLayout.LayoutParams plp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.leftMargin = Ui.dp(8f);
        bar.addView(nowPlayingPause, plp);

        TextView nextBtn = Ui.text(this, "下一首", Theme.T_SUB, Theme.TEXT_DIM, Theme.medium());
        nextBtn.setPadding(Ui.dp(10f), Ui.dp(4f), Ui.dp(10f), Ui.dp(4f));
        Ui.pressable(nextBtn, 999f, Theme.CONTROL_BG, Theme.CARD_PRESS);
        Ui.clickable(nextBtn, new Runnable() {
            @Override
            public void run() {
                MusicPlayer.get(HomeActivity.this).next();
            }
        });
        LinearLayout.LayoutParams nlp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        nlp.leftMargin = Ui.dp(6f);
        bar.addView(nextBtn, nlp);
        return bar;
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
        TextView title = Ui.text(this, "先启用小智 AI", Theme.T_HEAD, Theme.TEXT, Theme.medium());
        TextView sub = Ui.text(this, "开启后即可用「小智小智 / 小智同学 / 你好小智」语音对话或点歌。",
                Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        LinearLayout.LayoutParams subLp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(8f);
        TextView btn = pillButton("去配置 →", Theme.ACCENT);
        LinearLayout.LayoutParams btnLp = Ui.llp(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = Ui.dp(16f);
        Ui.clickable(btn, new Runnable() {
            @Override
            public void run() {
                open(XiaozhiSettingsActivity.class);
            }
        });

        col.addView(title);
        col.addView(sub, subLp);
        col.addView(btn, btnLp);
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
        TextView sub = Ui.text(this, "授权后可用「小智小智 / 小智同学 / 你好小智」随时唤醒对话。",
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
                recreate();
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

    private void applyConfig() {
        clock.applyConfig();
        album.onConfigChanged();
        captions.setMaxLines(Prefs.getInt(this, "ui.captionLines", 2));
        if (!Prefs.getBool(this, "ui.subtitles", true)) {
            captions.clear();
        }
        String city = Prefs.getString(this, "weather.city", "北京");
        if (!hasWeather) {
            weather.showEmpty(city);
        } else {
            weather.setCity(city);
        }
        syncWebHint();
        resetScreenTimer();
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
        return Prefs.getBool(this, "xiaozhi.enabled", true);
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
        weather.setVisibility(chromeShown ? View.VISIBLE : View.INVISIBLE);
        orb.setVisibility(chromeShown ? View.VISIBLE : View.INVISIBLE);
        syncWebHint();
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
                tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 45);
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

    private void syncChrome() {
        boolean on = Prefs.serviceOn(this) || SpeakerService.isRunning();
        chrome.setMicOn(on);
        chrome.setServiceRunning(on);
    }

    private void syncNowPlaying() {
        MusicPlayer mp = MusicPlayer.get(this);
        int st = mp.state();
        if (st == MusicPlayer.S_IDLE) {
            nowPlayingBar.setVisibility(View.GONE);
            return;
        }
        String title = mp.currentName();
        String artist = mp.currentArtist();
        String text = title.length() == 0 ? mp.stateText()
                : (artist.length() > 0 ? title + " - " + artist : title);
        nowPlayingTitle.setText("♪ " + text);
        nowPlayingPause.setText(st == MusicPlayer.S_PAUSED ? "继续" : "暂停");
        nowPlayingBar.setVisibility(View.VISIBLE);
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
        } else if ("xiaozhi_status".equals(type)) {
            if (o != null) {
                orb.setConnectionStatus(o.optString("state", ""), o.optString("msg", ""));
            }
        } else if ("music_state".equals(type)) {
            syncNowPlaying();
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
    }

    private boolean subtitlesOn() {
        return Prefs.getBool(this, "ui.subtitles", true);
    }

    private void resetScreenTimer() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui.removeCallbacks(screenOff);
        int min = Prefs.getInt(this, "ui.screenOffMin", 0);
        if (min > 0) {
            ui.postDelayed(screenOff, min * 60000L);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Theme.apply(this);
        if (Theme.isDark() != appliedDark) {
            recreate();
            return;
        }
        ui.removeCallbacks(tick);
        ui.post(tick);
        album.resume();
        updateOverlays();
        syncChrome();
        syncNowPlaying();
        syncWebHint();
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
        WebAdminServer.get(this).removeListener(webStatusListener);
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
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }
}
