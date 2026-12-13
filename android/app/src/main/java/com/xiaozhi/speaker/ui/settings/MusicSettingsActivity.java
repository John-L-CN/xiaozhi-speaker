package com.xiaozhi.speaker.ui.settings;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.service.MusicPlayer;
import com.xiaozhi.speaker.service.SpeakerService;
import com.xiaozhi.speaker.ui.kit.IOSSwitch;
import com.xiaozhi.speaker.ui.kit.IconDraw;
import com.xiaozhi.speaker.ui.kit.SettingsPage;
import com.xiaozhi.speaker.ui.kit.SettingsSection;
import com.xiaozhi.speaker.ui.kit.SoftCard;
import com.xiaozhi.speaker.ui.kit.Theme;
import com.xiaozhi.speaker.ui.kit.Toast2;
import com.xiaozhi.speaker.ui.kit.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 音乐与本地技能设置页。
 *
 * <p>三段：音乐源地址（兼容洛雪音乐生态的 HTTP 服务 / 直链）、用关键词试一次搜索
 * （结果前 5 首可以直接点播放）、以及「播报歌名」「本地技能」两个总开关。
 *
 * <p>搜索与取流都由 Rust 完成，页面只发 {@code music_search} / {@code music_resolve}
 * 命令并监听 {@code musicResult} / {@code musicUrl} 事件回显结果；
 * 点「播放」时把整首歌交给 {@link MusicPlayer}（同进程单例），由它取流并出声。
 */
public class MusicSettingsActivity extends Activity {

    private SettingsPage page;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private EditText baseInput;
    private EditText searchInput;
    private EditText urlInput;
    private EditText directInput;
    private EditText timeoutInput;
    private EditText keywordInput;

    private TextView statusText;
    private LinearLayout resultsBox;

    private BroadcastReceiver evReceiver;
    /** 搜索代次：连续点搜索时只认最后一次的结果。 */
    private int searchGen;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.immersive(this);
        page = new SettingsPage(this, "音乐与技能");
        setContentView(page);

        buildSource();
        buildTest();
        buildSkills();

        page.note("音乐源要兼容洛雪音乐生态的 HTTP 服务：搜索接口 /search、取流接口 /url，"
                + "返回结构自动兼容 data[] / data.list[] / songs[] 等常见写法。");
        page.note("\u300c直链\u300d填了就直接播这个地址（调试或单曲循环用），不走搜索与取流。");
        page.note("不配置音乐源时，音乐功能不可用，但倒计时、闹钟、音量、报时这些本地技能照常工作。");

        registerEvents();
        updatePlayerStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePlayerStatus();
    }

    @Override
    protected void onDestroy() {
        unregisterEvents();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 音乐源

    private void buildSource() {
        SettingsSection sec = page.section("音乐源");

        baseInput = input("http://192.168.1.9:3000", Prefs.getString(this, "music.base", ""));
        searchInput = input("/search?keyword={keyword}&page=1&limit={limit}",
                Prefs.getString(this, "music.searchPath",
                        "/search?keyword={keyword}&page=1&limit={limit}"));
        urlInput = input("/url?id={id}",
                Prefs.getString(this, "music.urlPath", "/url?id={id}"));
        directInput = input("http://…/song.mp3（可留空）",
                Prefs.getString(this, "music.directUrl", ""));
        timeoutInput = input("15000", String.valueOf(Prefs.getInt(this, "music.timeoutMs", 15000)));
        timeoutInput.setInputType(InputType.TYPE_CLASS_NUMBER);

        sec.addFull(field("服务地址（music.base）", baseInput));
        sec.addFull(field("搜索路径（music.searchPath）", searchInput));
        sec.addFull(field("取流路径（music.urlPath）", urlInput));
        sec.addFull(field("音频直链（music.directUrl，可留空）", directInput));
        sec.addFull(field("超时毫秒（music.timeoutMs）", timeoutInput));

        sec.valueRow(IconDraw.CHECK, "保存音乐源", "写入配置并即时生效", new Runnable() {
            @Override
            public void run() {
                save();
            }
        });
    }

    private void save() {
        int timeout = parseInt(text(timeoutInput), 15000);
        if (timeout < 1000) {
            timeout = 1000;
        }
        if (timeout > 120000) {
            timeout = 120000;
        }
        try {
            JSONObject music = new JSONObject()
                    .put("base", text(baseInput))
                    .put("searchPath", orDefault(searchInput,
                            "/search?keyword={keyword}&page=1&limit={limit}"))
                    .put("urlPath", orDefault(urlInput, "/url?id={id}"))
                    .put("directUrl", text(directInput))
                    .put("timeoutMs", timeout);
            JSONObject patch = new JSONObject();
            patch.put("music", music);
            Prefs.patch(this, patch);
            Toast2.show(this, "已保存音乐源");
        } catch (Throwable t) {
            Toast2.show(this, "保存失败：" + t.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- 测试搜索

    private void buildTest() {
        SettingsSection sec = page.section("测试搜索");

        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(16), Ui.dp(12), Ui.dp(16), Ui.dp(8));

        TextView label = Ui.text(this, "关键词", Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        box.addView(label);

        keywordInput = input("周杰伦的晴天", "");
        LinearLayout.LayoutParams kp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        kp.topMargin = Ui.dp(6);
        box.addView(keywordInput, kp);

        statusText = Ui.text(this, "填好音乐源后输入关键词，点下面的按钮试一次。",
                Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        statusText.setLineSpacing(Ui.dp(3), 1f);
        LinearLayout.LayoutParams sp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = Ui.dp(10);
        box.addView(statusText, sp);
        sec.addFull(box);

        sec.valueRow(IconDraw.LIST, "搜索前 5 首", "走 music_search，结果显示在下方", new Runnable() {
            @Override
            public void run() {
                doSearch();
            }
        });

        // 结果列表（卡片，逐行：歌名 - 歌手 + 播放）
        SoftCard card = new SoftCard(this);
        card.fill(Theme.CARD);
        LinearLayout col = Ui.column(this);
        TextView head = Ui.text(this, "搜索结果", Theme.T_SUB, Theme.TEXT_DIM, Theme.regular());
        col.addView(head);
        resultsBox = Ui.column(this);
        LinearLayout.LayoutParams rp = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.topMargin = Ui.dp(6);
        col.addView(resultsBox, rp);
        TextView empty = Ui.text(this, "还没有结果。", Theme.T_SUB, Theme.TEXT_FAINT, Theme.regular());
        resultsBox.addView(empty);
        card.addView(col, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        page.custom(card);
    }

    private void doSearch() {
        String kw = text(keywordInput);
        if (kw.length() == 0) {
            Toast2.show(this, "先输入一个关键词");
            return;
        }
        save();
        final int gen = ++searchGen;
        statusText.setTextColor(Theme.TEXT_DIM);
        statusText.setText("正在搜索「" + kw + "」…");
        try {
            JSONObject req = new JSONObject();
            req.put("cmd", "music_search");
            req.put("keyword", kw);
            // 走服务投递：服务没起来时会被拉起，并把命令排队到核心就绪之后
            SpeakerService.command(this, req.toString());
        } catch (Throwable t) {
            statusText.setTextColor(Theme.RED);
            statusText.setText("搜索请求发送失败");
            return;
        }
        // 15 秒还没结果就提示（核心/音乐源不可用时事件不会来）
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen == searchGen && statusText != null
                        && statusText.getText().toString().startsWith("正在搜索")) {
                    statusText.setTextColor(Theme.ORANGE);
                    statusText.setText("还没结果：检查服务地址、端口与超时设置，"
                            + "或确认常驻聆听服务能启动（设置首页的运行状态卡片）。");
                }
            }
        }, 15000L);
        clearResults();
    }

    private void clearResults() {
        if (resultsBox != null) {
            resultsBox.removeAllViews();
        }
    }

    /** 渲染搜索结果（最多 5 首，每行可点「播放」）。 */
    private void renderResults(JSONArray tracks) {
        if (resultsBox == null) {
            return;
        }
        clearResults();
        if (tracks == null || tracks.length() == 0) {
            resultsBox.addView(Ui.text(this, "没有搜到歌曲。", Theme.T_SUB, Theme.TEXT_FAINT,
                    Theme.regular()));
            return;
        }
        int n = Math.min(5, tracks.length());
        for (int i = 0; i < n; i++) {
            final JSONObject t = tracks.optJSONObject(i);
            if (t == null) {
                continue;
            }
            String name = t.optString("name", "未知曲目");
            String artist = t.optString("artist", "");
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(Ui.dp(48));
            row.setPadding(Ui.dp(2), Ui.dp(4), 0, Ui.dp(4));

            LinearLayout texts = Ui.column(this);
            TextView title = Ui.text(this, name, Theme.T_BODY, Theme.TEXT, Theme.regular());
            title.setSingleLine(true);
            TextView sub = Ui.text(this, artist.length() > 0 ? artist : "未知歌手",
                    Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
            sub.setSingleLine(true);
            texts.addView(title);
            texts.addView(sub);
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView play = Ui.text(this, "播放", Theme.T_SUB, 0xFFFFFFFF, Theme.medium());
            play.setGravity(Gravity.CENTER);
            // 触摸目标 ≥44dp：宽 64dp、高 44dp
            play.setMinWidth(Ui.dp(64));
            play.setMinHeight(Ui.dp(44));
            play.setPadding(Ui.dp(16), Ui.dp(12), Ui.dp(16), Ui.dp(12));
            Ui.pressable(play, 12, Theme.ACCENT, Theme.mix(Theme.ACCENT, 0xFF000000, 0.15f));
            Ui.clickable(play, new Runnable() {
                @Override
                public void run() {
                    playTrack(t, name, artist);
                }
            });
            row.addView(play);
            resultsBox.addView(row, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            if (i < n - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(Theme.alpha(0xFFFFFFFF, 0.08f));
                resultsBox.addView(divider, Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                        Math.max(1, Ui.dp(0.7f))));
            }
        }
    }

    /** 点「播放」：交给同进程的音乐播放器去取流并出声。 */
    private void playTrack(JSONObject track, String name, String artist) {
        try {
            MusicPlayer.get(this).playTrack(track);
            statusText.setTextColor(Theme.TEXT_DIM);
            statusText.setText("正在播放「" + name
                    + (artist.length() > 0 ? " - " + artist : "") + "」…");
        } catch (Throwable t) {
            statusText.setTextColor(Theme.RED);
            statusText.setText("播放失败：" + t.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- 技能开关

    private void buildSkills() {
        SettingsSection sec = page.section("本地技能");

        sec.switchRow(IconDraw.HEART, "播报歌名",
                "播放前用系统 TTS 念一遍歌名与歌手",
                Prefs.getBool(this, "skills.announceTrack", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(MusicSettingsActivity.this, "skills.announceTrack", checked);
                    }
                });

        sec.switchRow(IconDraw.BOLT, "本地技能总开关",
                "打开后，倒计时/闹钟/音量/报时/音乐在本地直接执行，不走云端",
                Prefs.getBool(this, "skills.enabled", true),
                new IOSSwitch.OnCheckedChange() {
                    @Override
                    public void onChanged(boolean checked) {
                        Prefs.setBool(MusicSettingsActivity.this, "skills.enabled", checked);
                        Toast2.show(MusicSettingsActivity.this, checked
                                ? "本地技能已打开" : "本地技能已关闭，指令会交给云端");
                    }
                });

        updatePlayerStatus();
    }

    /** 顶部/底部的播放状态文案（跟 music_state 事件实时刷新）。 */
    private void updatePlayerStatus() {
        if (statusText == null) {
            return;
        }
        MusicPlayer m = MusicPlayer.get(this);
        String text = m.stateText();
        if (m.state() == MusicPlayer.S_PLAYING && m.currentName().length() > 0) {
            String artist = m.currentArtist();
            text = "正在播放：" + m.currentName() + (artist.length() > 0 ? " - " + artist : "");
        }
        // 只在没有更紧急的提示（搜索中/失败）时覆盖
        String cur = statusText.getText().toString();
        if (cur.startsWith("正在搜索") || cur.startsWith("正在播放") || cur.startsWith("还没结果")) {
            return;
        }
        statusText.setTextColor(Theme.TEXT_FAINT);
        statusText.setText(text);
    }

    // ---------------------------------------------------------------- 事件

    private void registerEvents() {
        evReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                String type = i.getStringExtra("type");
                String raw = i.getStringExtra("json");
                if (type == null) {
                    return;
                }
                final String t = type;
                final String r = raw;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        onAsyncEvent(t, r);
                    }
                });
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

    private void onAsyncEvent(String type, String raw) {
        if (raw == null) {
            return;
        }
        try {
            JSONObject o = new JSONObject(raw);
            if ("musicResult".equals(type) || "music_result".equals(type)) {
                onMusicResult(o);
            } else if ("music_state".equals(type)) {
                onMusicState(o);
            } else if ("error".equals(type) && "music".equals(o.optString("code", ""))) {
                if (statusText != null) {
                    statusText.setTextColor(Theme.RED);
                    statusText.setText("音乐出错：" + o.optString("msg", "未知错误"));
                }
            }
        } catch (Throwable ignored) {
            // 事件不是 JSON 或字段缺失：忽略
        }
    }

    private void onMusicResult(JSONObject o) {
        JSONArray tracks = o.optJSONArray("tracks");
        int n = tracks == null ? 0 : tracks.length();
        String kw = o.optString("keyword", "");
        if (n == 0) {
            if (statusText != null) {
                statusText.setTextColor(Theme.ORANGE);
                statusText.setText("没有搜到「" + kw + "」，检查音乐源地址或换个关键词。");
            }
            clearResults();
            return;
        }
        if (statusText != null) {
            statusText.setTextColor(Theme.GREEN);
            statusText.setText("搜到 " + n + " 首（显示前 " + Math.min(5, n) + " 首），点右侧「播放」试试。");
        }
        renderResults(tracks);
    }

    private void onMusicState(JSONObject o) {
        boolean playing = o.optBoolean("playing", false);
        boolean paused = o.optBoolean("paused", false);
        String name = o.optString("name", "");
        String artist = o.optString("artist", "");
        String state = o.optString("state", "");
        if (statusText == null) {
            return;
        }
        if ("idle".equals(state)) {
            statusText.setTextColor(Theme.TEXT_FAINT);
            statusText.setText("已停止播放");
            return;
        }
        statusText.setTextColor(playing ? Theme.GREEN : Theme.TEXT_DIM);
        String label = o.optString("text", "正在播放");
        if (name.length() > 0 && (playing || paused)) {
            label = (paused ? "已暂停：" : "正在播放：") + name
                    + (artist.length() > 0 ? " - " + artist : "");
        }
        statusText.setText(label);
    }

    // ---------------------------------------------------------------- 控件

    private EditText input(String hint, String value) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(value == null ? "" : value);
        e.setHint(hint);
        e.setTextColor(Theme.TEXT);
        e.setHintTextColor(Theme.TEXT_FAINT);
        e.setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(Theme.T_BODY));
        // 透明度叠加用 Theme.alpha，不引入新颜色；最小高度保证触摸目标 ≥44dp
        e.setBackground(Ui.round(Theme.alpha(0xFFFFFFFF, 0.08f), 12));
        e.setPadding(Ui.dp(12), Ui.dp(10), Ui.dp(12), Ui.dp(10));
        e.setMinHeight(Ui.dp(44));
        return e;
    }

    /** 一行字段：小标签 + 输入框。 */
    private View field(String label, EditText e) {
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(6));
        TextView l = Ui.text(this, label, Theme.T_TINY, Theme.TEXT_FAINT, Theme.regular());
        col.addView(l);
        LinearLayout.LayoutParams ep = Ui.llp(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ep.topMargin = Ui.dp(6);
        col.addView(e, ep);
        return col;
    }

    private static String text(EditText e) {
        return e == null ? "" : e.getText().toString().trim();
    }

    private static String orDefault(EditText e, String def) {
        String v = text(e);
        return v.length() == 0 ? def : v;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

}
