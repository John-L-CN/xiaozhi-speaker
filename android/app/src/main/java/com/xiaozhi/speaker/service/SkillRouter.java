package com.xiaozhi.speaker.service;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Build;

import com.xiaozhi.speaker.data.Alarm;
import com.xiaozhi.speaker.data.AlarmStore;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * 本地技能执行器：把 Rust 发来的 {@code skill} 事件翻译成真正的动作。
 *
 * <p>分工：Rust 只负责「听懂」（把一句话解析成 intent），这里负责「做到」
 * （排闹钟、改音量、起播音乐、用系统 TTS 回一句话）。
 *
 * <p>计时器不合用 {@link AlarmReceiver}：那个接收器以 {@code AlarmStore} 为准，
 * 而倒计时是临时的一次性事件，不该污染用户的闹钟列表。所以计时器自己排
 * {@link TimerReceiver} 的 PendingIntent（类名字符串形式，避免编译期耦合），
 * 到点由 TimerReceiver 响铃 + 拉全屏界面 + 念一句话。
 */
public final class SkillRouter {

    private static final String TAG = "XZSkill";

    /** 计时器登记簿（单独一份 SharedPreferences，不污染会同步给 Rust 的配置 JSON）。 */
    private static final String SP = "xiaozhi_skills";
    private static final String KEY_TIMERS = "timers";

    /** 计时器广播接收器（字符串类名，避免和 service 包互相 import）。 */
    private static final String TIMER_RECEIVER = "com.xiaozhi.speaker.service.TimerReceiver";
    private static final String ACTION_TIMER = "com.xiaozhi.speaker.TIMER";
    private static final String TIMER_ID_PREFIX = "timer:";

    private static final String EXTRA_ID = "alarm_id";
    private static final String EXTRA_LABEL = "timer_label";
    private static final String EXTRA_AT = "timer_at";

    private static volatile SkillRouter INSTANCE;

    /** 进程内单例（服务持有；UI 不需要，但同进程共享同一个音乐播放器）。 */
    public static SkillRouter get(Context c) {
        SkillRouter r = INSTANCE;
        if (r != null) {
            return r;
        }
        synchronized (SkillRouter.class) {
            if (INSTANCE == null) {
                INSTANCE = new SkillRouter(c.getApplicationContext());
            }
            return INSTANCE;
        }
    }

    private final Context app;
    private final MusicPlayer music;

    /** 最近一次 weather 事件（问「今天天气怎么样」时优先用它）。 */
    private volatile JSONObject lastWeather;
    private volatile String lastUserText = "";

    private BroadcastReceiver weatherReceiver;

    private SkillRouter(Context app) {
        this.app = app;
        this.music = MusicPlayer.get(app);
        registerWeatherCache();
    }

    // ---------------------------------------------------------------- 事件入口

    /** 服务把 {@code skill} / {@code musicResult} / {@code musicUrl} 事件丢进来。 */
    public void onEvent(String type, JSONObject json) {
        if (type == null || json == null) {
            return;
        }
        if ("skill".equals(type)) {
            onSkill(json);
            return;
        }
        // Rust 的 Event 用 serde snake_case（music_result / music_url），
        // 这里两种写法都认，改协议也不会哑掉
        if ("musicResult".equals(type) || "music_result".equals(type)) {
            music.onMusicResult(json);
            return;
        }
        if ("musicUrl".equals(type) || "music_url".equals(type)) {
            music.onMusicUrl(json);
        }
    }

    /** 服务销毁时调用：反注册监听、停音乐、放掉 TTS。 */
    public void release() {
        unregisterWeatherCache();
        music.release();
        SkillTts.get(app).release();
        synchronized (SkillRouter.class) {
            if (INSTANCE == this) {
                INSTANCE = null;
            }
        }
    }

    private void onSkill(JSONObject j) {
        String intent = j.optString("intent", "");
        if (intent.length() == 0) {
            return;
        }
        boolean silent = j.optBoolean("silent", false);
        try {
            switch (intent) {
                case "timer":
                    onTimer(j.optLong("ms", 0L), j.optString("label", ""));
                    break;
                case "timerCancel":
                    onTimerCancel();
                    break;
                case "alarm":
                    onAlarm(j, silent);
                    break;
                case "musicPlay": {
                    final String q = j.optString("query", "");
                    final String mode = j.optString("play_mode", j.optString("playMode", ""));
                    deferMusic(new Runnable() {
                        @Override
                        public void run() {
                            music.playByQuery(q, "", mode);
                        }
                    });
                    if (!silent) {
                        if (q.length() == 0) {
                            say(MusicPlayer.MODE_SINGLE.equals(MusicPlayer.normalizePlayMode(mode))
                                    && mode.length() > 0 ? "好的，单曲循环播放" : "好的，放音乐");
                        } else {
                            say("好的，现在为你搜索" + q);
                        }
                    }
                    break;
                }
                case "musicPause":
                    music.pause();
                    if (!silent) {
                        say("已暂停");
                    }
                    break;
                case "musicResume":
                    deferMusic(new Runnable() {
                        @Override
                        public void run() {
                            music.resume();
                        }
                    });
                    if (!silent) {
                        say("继续播放");
                    }
                    break;
                case "musicNext":
                    deferMusic(new Runnable() {
                        @Override
                        public void run() {
                            music.next();
                        }
                    });
                    if (!silent) {
                        say("下一首");
                    }
                    break;
                case "musicPrev":
                    deferMusic(new Runnable() {
                        @Override
                        public void run() {
                            music.previous();
                        }
                    });
                    if (!silent) {
                        say("上一首");
                    }
                    break;
                case "musicPlayMode": {
                    String m = j.optString("mode", "order");
                    final boolean wasPaused = music.isPaused();
                    music.setPlayMode(m);
                    if (wasPaused) {
                        // 唤醒时音乐被临时暂停：切完随机/顺序模式后要接着播，不能一直停在暂停态。
                        deferMusic(new Runnable() {
                            @Override
                            public void run() {
                                music.resume();
                            }
                        });
                    }
                    if (!silent) {
                        say("已切换为" + music.playModeText());
                    }
                    break;
                }
                case "playlistSearch": {
                    String q = j.optString("query", "");
                    if (q.length() > 0) {
                        JSONObject cmd = new JSONObject()
                                .put("cmd", "music_playlist_search")
                                .put("keyword", q)
                                .put("limit", 5);
                        SpeakerService.command(app, cmd.toString());
                    }
                    break;
                }
                case "playlistPlay": {
                    JSONObject cmd = new JSONObject().put("cmd", "music_playlist_play");
                    if (j.has("query") && !j.isNull("query")) {
                        cmd.put("keyword", j.optString("query", ""));
                    }
                    if (j.has("index") && !j.isNull("index")) {
                        cmd.put("index", j.optInt("index", 1));
                    }
                    String pm = j.optString("play_mode", j.optString("playMode", ""));
                    if (pm.length() > 0) {
                        cmd.put("playMode", pm);
                    }
                    SpeakerService.command(app, cmd.toString());
                    break;
                }
                case "musicStop":
                    music.stop();
                    if (!silent) {
                        say("已停止播放");
                    }
                    break;
                case "volumeUp":
                    onVolume("up", 0, silent);
                    break;
                case "volumeDown":
                    onVolume("down", 0, silent);
                    break;
                case "volumeSet":
                    onVolume("set", j.optInt("percent", -1), silent);
                    break;
                case "mute":
                    onMute(j.optBoolean("on", true));
                    break;
                case "brightnessUp":
                    onBrightness("up", 0, silent);
                    break;
                case "brightnessDown":
                    onBrightness("down", 0, silent);
                    break;
                case "brightnessSet":
                    onBrightness("set", j.optInt("percent", -1), silent);
                    break;
                case "screenOn":
                    DeviceControl.screenOn(app);
                    if (!silent) {
                        say("屏幕已打开");
                    }
                    break;
                case "screenOff": {
                    boolean locked = DeviceControl.screenOff(app);
                    if (!silent) {
                        say(locked ? "屏幕已关闭" : "请先在屏幕上的系统弹窗里允许设备管理员权限，确认后会自动熄屏");
                    }
                    break;
                }
                case "appOpen": {
                    String msg = DeviceControl.openApp(app, j.optString("name", ""));
                    if (!silent) {
                        say(msg);
                    }
                    break;
                }
                case "appClose": {
                    String msg = DeviceControl.closeApp(app, j.optString("name", ""));
                    if (!silent) {
                        say(msg);
                    }
                    break;
                }
                case "askTime":
                    if (SkillTts.get(app).isUnavailable() && fallbackToXiaozhi("现在几点了")) {
                        break;
                    }
                    askTime();
                    break;
                case "askDate":
                    if (SkillTts.get(app).isUnavailable() && fallbackToXiaozhi("今天几号星期几")) {
                        break;
                    }
                    askDate();
                    break;
                case "askWeather":
                    if ((SkillTts.get(app).isUnavailable() || isForecastWeatherQuery(lastUserText))
                            && fallbackToXiaozhi("今天天气怎么样")) {
                        break;
                    }
                    askWeather();
                    break;
                case "askWebUrl":
                    askWebUrl();
                    break;
                case "stop":
                    // 停止一切发声：音乐 + 技能确认语（云端播报由服务自己收口）
                    music.stop();
                    SkillTts.get(app).stop();
                    break;
                default:
                    Logs.i(TAG, "unknown intent " + intent);
                    break;
            }
        } catch (Throwable t) {
            // 任何执行异常都不能把服务打崩
            Logs.w(TAG, "skill " + intent + " failed", t);
            say("这个操作没做成");
        }
    }

    /** 音乐动作排到本轮播报结束后执行，避免一开播就把助手的确认语打断。 */
    private void deferMusic(Runnable action) {
        SpeakerService.runAfterSpeaking(app, action);
    }

    /** 记录最近一句用户语音转写文本（用于本地技能无法播报或需预报时回落给小智云端）。 */
    public void rememberLastUserText(String text) {
        lastUserText = text == null ? "" : text.trim();
    }

    /**
     * 设备无系统 TTS 或询问多日/明天天气等本地缓存答不了的问题时，回落交给小智云端回答并播报。
     */
    private boolean fallbackToXiaozhi(String defaultQuery) {
        if (!Prefs.getBool(app, "xiaozhi.enabled", true)) {
            return false;
        }
        String q = lastUserText;
        if (q == null || q.length() == 0) {
            q = defaultQuery;
        }
        if (q == null || q.length() == 0) {
            return false;
        }
        try {
            String cmd = "{\"cmd\":\"xz_send_text\",\"text\":" + JSONObject.quote(q) + "}";
            Logs.i(TAG, "fallback local skill to xiaozhi: " + q);
            SpeakerService.command(app, cmd);
            return true;
        } catch (Throwable t) {
            Logs.w(TAG, "fallback to xiaozhi failed", t);
            return false;
        }
    }

    private static boolean isForecastWeatherQuery(String text) {
        if (text == null || text.length() == 0) {
            return false;
        }
        return text.contains("明天") || text.contains("后天") || text.contains("大后天")
                || text.contains("下周") || text.contains("周末") || text.contains("未来")
                || text.contains("几天") || text.contains("预报");
    }

    /** 缓存最近一次天气（供 Web 后台总览使用）。 */
    public JSONObject lastWeather() {
        return lastWeather;
    }

    /** 列出未过期的倒计时（供 Web 后台查看）。 */
    public synchronized JSONArray listTimers() {
        JSONArray arr = timers();
        JSONArray keep = new JSONArray();
        JSONArray out = new JSONArray();
        long now = System.currentTimeMillis();
        boolean pruned = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            long at = o.optLong("at", 0L);
            if (at <= now) {
                pruned = true;
                continue;
            }
            keep.put(o);
            try {
                JSONObject item = new JSONObject();
                item.put("id", o.optString("id", ""));
                item.put("at", at);
                item.put("remainSec", Math.max(0L, (at - now + 999L) / 1000L));
                item.put("label", o.optString("label", ""));
                out.put(item);
            } catch (Throwable ignored) {
            }
        }
        if (pruned) {
            saveTimers(keep);
        }
        return out;
    }

    /** 创建倒计时（供 Web 后台或本地技能统一使用）。 */
    public synchronized JSONObject createTimer(long ms, String labelRaw, boolean speak) {
        JSONObject res = new JSONObject();
        String label = labelRaw == null ? "" : labelRaw.trim();
        if (ms <= 0) {
            try {
                res.put("ok", false);
                res.put("msg", "倒计时时长必须大于 0");
            } catch (Throwable ignored) {
            }
            return res;
        }
        long at = System.currentTimeMillis() + ms;
        String id = TIMER_ID_PREFIX + at;
        AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            try {
                res.put("ok", false);
                res.put("msg", "这台设备不支持定时器");
            } catch (Throwable ignored) {
            }
            return res;
        }
        PendingIntent pi = timerIntent(id, label, at);
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "setExact failed, fallback to set()", t);
            try {
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            } catch (Throwable t2) {
                Logs.w(TAG, "set() also failed", t2);
                try {
                    res.put("ok", false);
                    res.put("msg", "定时器排不上，可能被系统限制");
                } catch (Throwable ignored) {
                }
                return res;
            }
        }
        rememberTimer(id, at, label);
        if (speak) {
            say("好的，" + humanDuration(ms) + "后提醒你" + (label.length() > 0 ? label : ""));
        }
        try {
            res.put("ok", true);
            res.put("id", id);
            res.put("at", at);
            res.put("label", label);
        } catch (Throwable ignored) {
        }
        return res;
    }

    /** 取消所有还没响的倒计时，返回取消数量。 */
    public synchronized int cancelTimers(boolean speak) {
        AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        JSONArray arr = timers();
        int count = 0;
        long now = System.currentTimeMillis();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String id = o.optString("id", "");
            if (id.length() == 0 || am == null) {
                continue;
            }
            String label = o.optString("label", "");
            try {
                am.cancel(timerIntent(id, label, o.optLong("at", 0L)));
                if (o.optLong("at", 0L) > now) {
                    count++;
                }
            } catch (Throwable t) {
                Logs.w(TAG, "cancel timer failed", t);
            }
        }
        saveTimers(new JSONArray());
        if (speak) {
            say(count > 0 ? "已取消计时" : "现在没有正在计时的提醒");
        }
        return count;
    }

    // ---------------------------------------------------------------- 计时器

    private void onTimer(long ms, String labelRaw) {
        if (ms <= 0) {
            say("要计时多久呢？可以说「十分钟后提醒我」");
            return;
        }
        JSONObject r = createTimer(ms, labelRaw, true);
        if (!r.optBoolean("ok", false)) {
            say(r.optString("msg", "定时器排不上"));
        }
    }

    /** 取消所有还没响的计时器。 */
    private void onTimerCancel() {
        cancelTimers(true);
    }

    /** 到点后的登记清理（TimerReceiver 调用）。 */
    public static void onTimerFired(Context c, String id) {
        if (c == null || id == null || id.length() == 0) {
            return;
        }
        try {
            SkillRouter r = get(c);
            JSONArray arr = r.timers();
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                if (!id.equals(o.optString("id", ""))) {
                    keep.put(o);
                }
            }
            r.saveTimers(keep);
        } catch (Throwable t) {
            Logs.w(TAG, "timer bookkeeping failed", t);
        }
    }

    private PendingIntent timerIntent(String id, String label, long at) {
        Intent i = new Intent();
        // 字符串类名：TimerReceiver 在 manifest 里声明，进程死了也能收到
        i.setClassName(app.getPackageName(), TIMER_RECEIVER);
        i.setAction(ACTION_TIMER);
        i.putExtra(EXTRA_ID, id);
        i.putExtra(EXTRA_LABEL, label);
        i.putExtra(EXTRA_AT, at);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(app, id.hashCode(), i, flags);
    }

    /** 「十分钟」这样的中文时长：秒 / 分 / 小时。 */
    static String humanDuration(long ms) {
        long sec = Math.max(1L, Math.round(ms / 1000.0));
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        StringBuilder sb = new StringBuilder();
        if (h > 0) {
            sb.append(h).append(" 小时");
        }
        if (m > 0) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(m).append(" 分钟");
        }
        if (s > 0 && h == 0) {
            // 有小时/分钟时省略零头秒，念起来更自然
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(s).append(" 秒");
        }
        return sb.length() == 0 ? "一会儿" : sb.toString();
    }

    // ---------------------------------------------------------------- 闹钟

    private void onAlarm(JSONObject j, boolean silent) {
        int hour = clamp(j.optInt("hour", 7), 0, 23);
        int minute = clamp(j.optInt("minute", 0), 0, 59);
        boolean tomorrow = j.optBoolean("tomorrow", false);
        String label = j.optString("label", "");
        if (label == null || label.trim().length() == 0) {
            label = "闹钟";
        }
        JSONArray wd = j.optJSONArray("weekday");

        Alarm a = new Alarm();
        a.id = "s" + System.currentTimeMillis();
        a.hour = hour;
        a.minute = minute;
        a.enabled = true;
        a.label = label;
        a.ringtone = "system";
        a.vibrate = true;
        a.fadeSec = 20;
        a.snoozeMin = 9;
        a.speakWeather = false;
        a.rules = new JSONArray();

        String when;
        try {
            if (wd != null && wd.length() > 0) {
                JSONArray days = new JSONArray();
                StringBuilder names = new StringBuilder();
                String[] wk = {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};
                for (int i = 0; i < wd.length(); i++) {
                    int d = wd.optInt(i, 0);
                    if (d < 1 || d > 7) {
                        continue;
                    }
                    days.put(d);
                    if (names.length() > 0) {
                        names.append('、');
                    }
                    names.append(wk[d]);
                }
                JSONObject rule = new JSONObject();
                rule.put("kind", "weekdays");
                rule.put("days", days);
                a.rules.put(rule);
                // 旧字段兼容（部分页面/旧版本按 repeat 描述）
                int[] rep = new int[days.length()];
                for (int i = 0; i < days.length(); i++) {
                    rep[i] = days.optInt(i, 1);
                }
                a.repeat = rep;
                when = (isWorkdays(rep) ? "工作日" : names.toString()) + " " + timeText(hour, minute);
            } else if (tomorrow) {
                JSONObject rule = new JSONObject();
                rule.put("kind", "once");
                rule.put("date", dateAfter(1));
                a.rules.put(rule);
                when = "明天 " + timeText(hour, minute);
            } else {
                a.rules.put(Alarm.rule("daily"));
                when = "每天 " + timeText(hour, minute);
            }
        } catch (Throwable t) {
            Logs.w(TAG, "build alarm rule failed", t);
            a.rules.put(Alarm.rule("daily"));
            when = "每天 " + timeText(hour, minute);
        }

        try {
            // 排期（nextAtMs）由 AlarmStore 问 Rust 算，Java 不自己算一套
            AlarmStore.save(app, a);
        } catch (Throwable t) {
            Logs.w(TAG, "save alarm failed", t);
            say("闹钟没存上，可能存储不可用");
            return;
        }
        if (!silent) {
            say("已设好" + when + " 的闹钟");
        }
    }

    private static boolean isWorkdays(int[] rep) {
        if (rep == null || rep.length != 5) {
            return false;
        }
        for (int d = 1; d <= 5; d++) {
            boolean has = false;
            for (int x : rep) {
                if (x == d) {
                    has = true;
                    break;
                }
            }
            if (!has) {
                return false;
            }
        }
        return true;
    }

    /** 「7:00」这样的中文报时（个位数小时不带前导零）。 */
    private static String timeText(int hour, int minute) {
        return hour + ":" + (minute < 10 ? "0" + minute : String.valueOf(minute));
    }

    /** 今天起算 offset 天后的日期（yyyy-MM-dd），给「仅一次」规则用。 */
    private static String dateAfter(int offset) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, offset);
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.getTime());
    }

    // ---------------------------------------------------------------- 音量

    private void onVolume(String what, int percent, boolean silent) {
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            say("拿不到音频服务");
            return;
        }
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int prevMode = am.getMode();
        boolean switchedMode = false;
        int cur;
        try {
            // 对话期间 AudioInput 会切到 MODE_IN_COMMUNICATION，Android 7 等系统下此时调 STREAM_MUSIC
            // 会落在本机 speaker 而非已连接的蓝牙 A2DP 音箱；临时切回 MODE_NORMAL 让系统把音量作用到真实媒体输出设备。
            if (prevMode == AudioManager.MODE_IN_COMMUNICATION) {
                am.setMode(AudioManager.MODE_NORMAL);
                switchedMode = true;
            }
            if ("up".equals(what)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE,
                        AudioManager.FLAG_SHOW_UI);
            } else if ("down".equals(what)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI);
            } else if (percent >= 0) {
                int p = clamp(percent, 0, 100);
                int vol = Math.round(max * (p / 100f));
                vol = clamp(vol, 0, max);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, AudioManager.FLAG_SHOW_UI);
                if (!silent) {
                    say(p == 0 ? "已静音" : "音量已调到 " + p + "%");
                }
                return;
            }
            cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        } catch (Throwable t) {
            // 免打扰/固定音量设备（部分车机）禁止改音量
            Logs.w(TAG, "volume change failed", t);
            say("改不了音量，可能被系统限制");
            return;
        } finally {
            if (switchedMode) {
                try {
                    am.setMode(prevMode);
                } catch (Throwable ignored) {
                }
            }
        }
        int pct = Math.round(cur * 100f / max);
        if (!silent) {
            say(pct <= 0 ? "已静音" : "音量 " + pct + "%");
        }
    }

    private void onMute(boolean on) {
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return;
        }
        int prevMode = am.getMode();
        boolean switchedMode = false;
        try {
            if (prevMode == AudioManager.MODE_IN_COMMUNICATION) {
                am.setMode(AudioManager.MODE_NORMAL);
                switchedMode = true;
            }
            if (Build.VERSION.SDK_INT >= 23) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        on ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE,
                        AudioManager.FLAG_SHOW_UI);
            } else {
                // API 19/20 只有 setStreamMute（23 起废弃，但老系统上这是唯一办法）
                Api19.setMute(am, on);
            }
            say(on ? "已静音" : "已取消静音");
        } catch (Throwable t) {
            // 部分 ROM 禁止第三方静音媒体流
            Logs.w(TAG, "mute failed", t);
            say(on ? "静音没成功" : "取消静音没成功");
        } finally {
            if (switchedMode) {
                try {
                    am.setMode(prevMode);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- 亮度 / 屏幕 / 应用

    private void onBrightness(String what, int percent, boolean silent) {
        int actual;
        if ("up".equals(what)) {
            actual = DeviceControl.adjustBrightness(app, true);
        } else if ("down".equals(what)) {
            actual = DeviceControl.adjustBrightness(app, false);
        } else {
            int p = percent < 0 ? DeviceControl.currentBrightnessPercent(app) : percent;
            actual = DeviceControl.setBrightness(app, p);
        }
        if (!silent) {
            say("亮度已调到 " + actual + "%");
        }
    }

    // ---------------------------------------------------------------- 问答

    private void askTime() {
        String t = new SimpleDateFormat("HH 点 mm 分", Locale.US).format(new Date());
        say("现在是 " + t);
    }

    private void askDate() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy 年 M 月 d 日", Locale.US);
        String[] wk = {"日", "一", "二", "三", "四", "五", "六"};
        Calendar c = Calendar.getInstance();
        String w = wk[c.get(Calendar.DAY_OF_WEEK) - 1];
        say("今天是 " + f.format(c.getTime()) + "，星期" + w);
    }

    private void askWeather() {
        JSONObject w = lastWeather;
        if (w != null) {
            String city = w.optString("city", "");
            String desc = w.optString("desc", "");
            double temp = w.optDouble("temp", Double.NaN);
            double high = w.optDouble("high", Double.NaN);
            double low = w.optDouble("low", Double.NaN);
            StringBuilder sb = new StringBuilder();
            if (city.length() > 0) {
                sb.append(city);
            }
            if (desc.length() > 0) {
                sb.append(desc).append('，');
            }
            if (!Double.isNaN(high) && !Double.isNaN(low)) {
                sb.append("最低 ").append(Math.round(low)).append(" 度，最高 ")
                        .append(Math.round(high)).append(" 度");
            } else if (!Double.isNaN(temp)) {
                sb.append(Math.round(temp)).append(" 度");
            }
            say(sb.length() == 0 ? "还没获取到天气" : sb.toString());
            return;
        }
        // 没有事件缓存：顺手让核心刷一次，下次问就有数据了
        String city = Prefs.getString(app, "weather.city", "");
        try {
            SpeakerService.command(app, "{\"cmd\":\"weather_refresh\"}");
        } catch (Throwable t) {
            Logs.w(TAG, "weather refresh dispatch failed", t);
        }
        say(city.length() > 0
                ? "还没获取到" + city + "的天气，正在刷新，稍后再问我一次"
                : "还没获取到天气，先到设置里填一下城市");
    }

    /** 播报本机 Web 后台访问地址（无屏设备实用技能）。 */
    private void askWebUrl() {
        if (!Prefs.getBool(app, "web.enabled", true)) {
            say("Web 后台管理当前未开启，请在设备设置或使用 ADB 开启");
            return;
        }
        com.xiaozhi.speaker.web.WebAdminServer srv = com.xiaozhi.speaker.web.WebAdminServer.get(app);
        int port = srv.boundPort();
        if (port <= 0) {
            port = Prefs.getInt(app, "web.port", 8080);
        }
        java.util.List<String> ips = com.xiaozhi.speaker.web.NetUtil.localIpv4List();
        if (ips.isEmpty()) {
            say("Web 后台运行在端口 " + port + "，但当前还没连上局域网，请先检查 Wi-Fi");
            return;
        }
        String ipSpoken = ips.get(0).replace(".", " 点 ");
        say("Web 后台已开启，请在手机或电脑浏览器访问 " + ipSpoken + "，端口 " + port);
    }

    // ---------------------------------------------------------------- 天气缓存

    /**
     * 服务只把 skill / music 事件分发给本类，天气事件不会转过来，
     * 所以这里自己挂一个 ACTION_EVENT 接收器，只为了记住「最近一次天气」。
     */
    private void registerWeatherCache() {
        weatherReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !SpeakerService.ACTION_EVENT.equals(i.getAction())) {
                    return;
                }
                if (!"weather".equals(i.getStringExtra("type"))) {
                    return;
                }
                String raw = i.getStringExtra("json");
                if (raw == null) {
                    return;
                }
                try {
                    lastWeather = new JSONObject(raw);
                } catch (Throwable t) {
                    Logs.w(TAG, "weather parse failed", t);
                }
            }
        };
        try {
            IntentFilter f = new IntentFilter(SpeakerService.ACTION_EVENT);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(weatherReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(weatherReceiver, f);
            }
        } catch (Throwable t) {
            // 注册失败只是问天气时会说「还没获取到」，不影响其它技能
            Logs.w(TAG, "weather cache register failed", t);
            weatherReceiver = null;
        }
    }

    private void unregisterWeatherCache() {
        BroadcastReceiver r = weatherReceiver;
        weatherReceiver = null;
        if (r == null) {
            return;
        }
        try {
            app.unregisterReceiver(r);
        } catch (Throwable ignored) {
            // 已反注册
        }
    }

    // ---------------------------------------------------------------- 计时器登记簿

    private SharedPreferences sp() {
        return app.getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    private JSONArray timers() {
        String raw = sp().getString(KEY_TIMERS, "");
        if (raw == null || raw.length() == 0) {
            return new JSONArray();
        }
        try {
            return new JSONArray(raw);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private void rememberTimer(String id, long at, String label) {
        JSONArray arr = timers();
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("at", at);
            o.put("label", label == null ? "" : label);
            arr.put(o);
        } catch (Throwable t) {
            Logs.w(TAG, "remember timer failed", t);
            return;
        }
        saveTimers(arr);
    }

    private void saveTimers(JSONArray arr) {
        sp().edit().putString(KEY_TIMERS, arr == null ? "[]" : arr.toString()).apply();
    }

    // ---------------------------------------------------------------- 工具

    private void say(String text) {
        if (text != null && text.trim().length() > 0) {
            SpeakerService.emitReplyText(app, text.trim());
        }
        SkillTts.get(app).speak(text);
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** API 19/20 的静音（23 起废弃）。 */
    private static final class Api19 {
        @SuppressWarnings("deprecation")
        static void setMute(AudioManager am, boolean on) {
            am.setStreamMute(AudioManager.STREAM_MUSIC, on);
        }
    }
}
