package com.tangbao.speaker.service;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.lyrics.LrcLine;
import com.tangbao.speaker.lyrics.LyricsRepository;
import com.tangbao.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;

/**
 * 音乐播放器（进程内单例，由 {@link SkillRouter} / 服务持有）。
 *
 * <p>它只是「执行层」：搜索与取流都由 Rust 完成（{@code music_search} / {@code music_resolve}），
 * 这里只负责等待事件、拿 MediaPlayer 放音频、维护队列索引与播放状态，
 * 并把状态通过 {@link SpeakerService#ACTION_EVENT} 广播给 UI。
 *
 * <p>为什么命令走 {@link SpeakerService#command}：那个入口在服务没起来时会先把服务拉起来，
 * 并把命令排队到核心初始化完成之后（服务里 {@code flushPendingCmds}），
 * 于是「设置页点播放 → 服务还没启动」也不会丢请求，也不会踩到「核心未初始化」。
 *
 * <p>线程模型：公开方法（主线程 / Web 线程）只推进状态机与队列；所有 MediaPlayer 调用
 * （建档、setDataSource、prepareAsync、start/pause/seek/release、位置轮询）都在专属
 * {@code xz-music-player} 线程串行执行。主线程刷新进度只读 {@link #currentPositionMs()}
 * 的缓存值，不做 binder 调用，也不阻塞 UI / 壁纸视频。
 *
 * <p>状态机（{@link #state}）：
 * <pre>
 *   IDLE ──playByQuery──▶ SEARCHING ──musicResult──▶ RESOLVING ──musicUrl──▶ PREPARING
 *        ──playTrack────────────────────────────────▶ RESOLVING
 *   PREPARING ──onPrepared──▶ PLAYING ──pause──▶ PAUSED ──resume──▶ PLAYING
 *   PLAYING ──onCompletion──▶ RESOLVING(next) / IDLE(队列空)
 *   任意状态 ──stop──▶ IDLE
 * </pre>
 */
public final class MusicPlayer {

    private static final String TAG = "XZMusic";

    /** 空闲（也没在放）。 */
    public static final int S_IDLE = 0;
    /** 已发搜索命令，等 musicResult。 */
    public static final int S_SEARCHING = 1;
    /** 已发取流命令，等 musicUrl。 */
    public static final int S_RESOLVING = 2;
    /** 有 URL，MediaPlayer 正在 prepareAsync。 */
    public static final int S_PREPARING = 3;
    public static final int S_PLAYING = 4;
    public static final int S_PAUSED = 5;

    /** 播放模式：order（顺序播放）/ single（单曲循环）/ shuffle（随机播放）。 */
    public static final String MODE_ORDER = "order";
    public static final String MODE_SINGLE = "single";
    public static final String MODE_SHUFFLE = "shuffle";

    /** 队列类型：单曲/搜索结果、歌单、绘本专辑。自动播完后的行为不同。 */
    static final int KIND_SINGLE = 0;
    static final int KIND_PLAYLIST = 1;
    static final int KIND_BOOK = 2;

    /** 自动播完当前曲目后的动作。 */
    static final int COMPLETE_STOP = 0;
    static final int COMPLETE_NEXT = 1;
    static final int COMPLETE_REPLAY = 2;

    private static volatile MusicPlayer INSTANCE;

    /** 进程内单例：服务与 UI（设置页「播放」按钮）拿到的是同一个实例。 */
    public static MusicPlayer get(Context c) {
        MusicPlayer m = INSTANCE;
        if (m != null) {
            return m;
        }
        synchronized (MusicPlayer.class) {
            if (INSTANCE == null) {
                INSTANCE = new MusicPlayer(c.getApplicationContext());
            }
            return INSTANCE;
        }
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 搜索结果队列（元素是 track 的 JSON 对象）。 */
    private final List<JSONObject> queue = new ArrayList<>();
    private final List<Integer> shuffleBag = new ArrayList<>();
    private final List<Integer> shuffleHistory = new ArrayList<>();
    private final Random rng = new Random();

    /**
     * 所有 MediaPlayer 调用都在这个专属线程上串行执行：
     * MediaPlayer 不是线程安全的；网络流的 setDataSource / prepareAsync 与 getCurrentPosition
     * 会同步阻塞调用线程（线程内 binder 等待 mediaserver），放在主线程会让界面与壁纸视频掉帧。
     */
    private HandlerThread playerThread;
    private volatile Handler playerHandler;
    /** 仅 playerHandler 线程读写。 */
    private MediaPlayer hostPlayer;
    /** 播报歌名期间暂存已预加载好的播放器，等 TTS 说完再 mp.start() 避免声音重叠。 */
    private final Object announceLock = new Object();
    private boolean announceWaiting;
    private int announceWaitGen = -1;
    private MediaPlayer preparedPendingStart;
    private int preparedPendingDur;
    /** 后台轮询缓存的位置（主线程 / Web 线程只读这个字段，绝不同步调用 MediaPlayer）。 */
    private volatile int cachedPositionMs;
    private volatile int pollGen = -1;
    private final Runnable positionPoll = new Runnable() {
        @Override
        public void run() {
            final int g = pollGen;
            final MediaPlayer p = hostPlayer;
            if (g < 0 || p == null || g != gen) {
                return;
            }
            try {
                cachedPositionMs = Math.max(0, p.getCurrentPosition());
            } catch (Throwable ignored) {
                // 已释放 / 状态切换中：下一轮按 gen 判定退出
            }
            Handler h = playerHandler;
            if (h != null && pollGen == g) {
                h.postDelayed(this, 250L);
            }
        }
    };
    private volatile int index;
    private volatile int state = S_IDLE;
    /** 代次：每次换歌/停止 +1，旧播放器的回调一律丢弃（player 线程也会读，必须 volatile）。 */
    private volatile int gen;
    /** 连续失败计数：队列里自动跳过不可播曲目，最多连跳 3 首。 */
    private int consecutiveErrors;
    private boolean singleFallbackTried;
    private boolean announceNext = true;
    private volatile boolean prepared;
    private volatile int durationMs;
    private volatile int bufferedPercent;
    private volatile String playMode = MODE_ORDER;
    private volatile String playlistName = "";
    /** 当前队列类型：见 KIND_*。 */
    private volatile int queueKind = KIND_SINGLE;
    private String keyword = "";
    private String trackName = "";
    private String trackArtist = "";
    private String trackSource = "";
    private String currentUrl = "";
    /** 当前曲目的完整元数据（取歌词时用来带上平台 songmid/hash）。 */
    private volatile JSONObject currentTrack;
    /** 当前曲目已解析出的歌词；只读快照，主线程的歌词视图 4Hz 读取。 */
    private volatile List<LrcLine> lyricLines = Collections.emptyList();
    private volatile String lyricTrackKey = "";
    /** 取歌词代次：切歌/停止后旧请求的回包直接丢弃。 */
    private volatile int lyricGen;
    private volatile Future<?> lyricFuture;
    /** 歌词联网请求在小型后台池执行，绝不占用主线程/播放器线程；切歌不会排在上一个超时请求后面。 */
    private final ExecutorService lyricExecutor = Executors.newFixedThreadPool(3, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xz-lyrics");
            t.setDaemon(true);
            return t;
        }
    });

    private MusicPlayer(Context app) {
        this.app = app;
    }

    // ---------------------------------------------------------------- 查询

    public boolean isPlaying() {
        return state == S_PLAYING || state == S_PREPARING;
    }

    public boolean isPaused() {
        return state == S_PAUSED;
    }

    public boolean isActive() {
        return state != S_IDLE;
    }

    public int state() {
        return state;
    }

    public String currentName() {
        return trackName;
    }

    public String currentArtist() {
        return trackArtist;
    }

    public String currentSource() {
        return trackSource;
    }

    /** 当前曲目的时间轴歌词（已排序；无歌词时为空列表）。 */
    public List<LrcLine> lyrics() {
        return lyricLines;
    }

    public boolean hasLyrics() {
        return !lyricLines.isEmpty();
    }

    public boolean isPictureBook() {
        return "listenbook".equalsIgnoreCase(trackSource);
    }

    public String playMode() {
        return playMode;
    }

    public String playlistName() {
        return playlistName;
    }

    public String playModeText() {
        String m = playMode;
        if (MODE_SINGLE.equals(m)) {
            return "单曲循环";
        }
        if (MODE_SHUFFLE.equals(m)) {
            return "随机播放";
        }
        return "顺序播放";
    }

    public static String normalizePlayMode(String raw) {
        if (raw == null) {
            return MODE_ORDER;
        }
        String s = raw.trim().toLowerCase(Locale.US);
        if ("single".equals(s) || "one".equals(s) || "loop".equals(s)
                || "loop_one".equals(s) || "loop_single".equals(s)
                || "repeat_one".equals(s) || "repeat-one".equals(s)
                || "单曲".equals(s) || "单曲循环".equals(s)) {
            return MODE_SINGLE;
        }
        if ("shuffle".equals(s) || "random".equals(s) || "rand".equals(s)
                || "随机".equals(s) || "随机播放".equals(s)) {
            return MODE_SHUFFLE;
        }
        return MODE_ORDER;
    }

    /** 根据事件字段判断队列类型：绘本优先，其次有歌单名的是歌单，其余按单曲处理。 */
    static int queueKindFor(String playlistName, String trackSource) {
        if ("listenbook".equalsIgnoreCase(trackSource)) {
            return KIND_BOOK;
        }
        if (playlistName != null && playlistName.trim().length() > 0) {
            return KIND_PLAYLIST;
        }
        return KIND_SINGLE;
    }

    /** 绘本播失败只报绘本错误，绝不拿绘本名去音乐源搜歌兜底。 */
    static boolean allowsMusicSearchFallback(int kind) {
        return kind != KIND_BOOK;
    }

    /**
     * 自动播完当前曲目后的动作：
     * - 绘本：按章节顺序播完整个专辑后停止，绝不循环；
     * - 歌单：保持原有行为，单曲循环/顺序/随机按用户要求循环；
     * - 单曲/搜索结果：只有显式单曲循环才重播，否则播放一遍后停止。
     */
    static int completionAction(int kind, String mode, int index, int queueSize) {
        if (kind == KIND_BOOK) {
            return index + 1 < queueSize ? COMPLETE_NEXT : COMPLETE_STOP;
        }
        if (MODE_SINGLE.equals(mode)) {
            return COMPLETE_REPLAY;
        }
        if (kind == KIND_PLAYLIST && queueSize > 1) {
            return COMPLETE_NEXT;
        }
        return COMPLETE_STOP;
    }

    public synchronized String setPlayMode(String raw) {
        String nextMode = normalizePlayMode(raw);
        playMode = nextMode;
        if (MODE_SHUFFLE.equals(nextMode)) {
            rebuildShuffleBagLocked();
        }
        applyLooping();
        broadcast();
        return nextMode;
    }

    public synchronized String cyclePlayMode() {
        if (MODE_ORDER.equals(playMode)) {
            return setPlayMode(MODE_SINGLE);
        }
        if (MODE_SINGLE.equals(playMode)) {
            return setPlayMode(MODE_SHUFFLE);
        }
        return setPlayMode(MODE_ORDER);
    }

    public int queueIndex() {
        return queue.isEmpty() ? 0 : index + 1;
    }

    public int queueTotal() {
        return queue.size();
    }

    public int durationMs() {
        return prepared ? durationMs : 0;
    }

    public int bufferedPercent() {
        return bufferedPercent;
    }

    /** 读后台缓存的位置：不碰 MediaPlayer、无 binder 调用，主线程 4Hz 刷新也零阻塞。 */
    public int currentPositionMs() {
        if (!prepared || (state != S_PLAYING && state != S_PAUSED)) {
            return 0;
        }
        int pos = Math.max(0, cachedPositionMs);
        if (durationMs > 0 && pos > durationMs) {
            return durationMs;
        }
        return pos;
    }

    /** 状态的中文描述（UI 直接用）。 */
    public String stateText() {
        switch (state) {
            case S_SEARCHING:
                return keyword.length() == 0 ? "正在搜索…" : "正在搜索「" + keyword + "」…";
            case S_RESOLVING:
                return "正在获取播放地址…";
            case S_PREPARING:
                return "正在缓冲…";
            case S_PLAYING:
                return "正在播放";
            case S_PAUSED:
                return "已暂停";
            default:
                return "未播放";
        }
    }

    // ---------------------------------------------------------------- 播放控制

    /**
     * 按关键词播放：搜索 → 取第一首 → 取流 → 播放。
     *
     * <p>若「直链」已配置且关键词为空，直接播直链（单曲循环/调试模式）。
     */
    public void playByQuery(String query) {
        playByQueryInternal(query, "", "", false);
    }

    public void playByQuery(String query, String source) {
        playByQueryInternal(query, source, "", false);
    }

    public void playByQuery(String query, String source, String requestedPlayMode) {
        playByQueryInternal(query, source, requestedPlayMode, false);
    }

    private void playByQueryInternal(String query, String source, String requestedPlayMode, boolean isFallback) {
        String q = query == null ? "" : query.trim();
        singleFallbackTried = isFallback;
        String reqMode = requestedPlayMode == null ? "" : requestedPlayMode.trim();
        if (reqMode.length() > 0) {
            playMode = normalizePlayMode(reqMode);
        } else {
            // 单曲点播默认只播一遍，不继承上一次的单曲循环/随机状态
            playMode = MODE_ORDER;
        }
        queueKind = KIND_SINGLE;
        playlistName = "";
        shuffleBag.clear();
        shuffleHistory.clear();
        String direct = Prefs.getString(app, "music.directUrl", "");
        String mode = Prefs.getString(app, "music.mode", "lx_api");
        if (q.length() == 0) {
            if (direct.length() > 0) {
                // 没给关键词但配了直链：直接放直链
                queue.clear();
                index = 0;
                consecutiveErrors = 0;
                announceNext = true;
                currentTrack = null;
                playUrl(direct, "直链播放", "", "direct", true);
                return;
            }
            fail("没听清要放什么，可以说「放周杰伦的晴天」");
            return;
        }
        if ("direct".equals(mode) && direct.length() > 0) {
            queue.clear();
            index = 0;
            consecutiveErrors = 0;
            announceNext = true;
            currentTrack = null;
            playUrl(direct, q, "", "direct", true);
            return;
        }
        keyword = q;
        queue.clear();
        index = 0;
        consecutiveErrors = 0;
        announceNext = true;
        currentTrack = null;
        clearLyrics();
        state = S_SEARCHING;
        broadcast();
        try {
            JSONObject req = new JSONObject();
            req.put("cmd", "music_play_query");
            req.put("keyword", q);
            if (source != null && !source.trim().isEmpty()) {
                req.put("source", source.trim());
            }
            if (reqMode.length() > 0) {
                req.put("playMode", normalizePlayMode(reqMode));
            }
            SpeakerService.command(app, req.toString());
        } catch (Throwable t) {
            // JSON 组装失败/服务调度失败
            Logs.w(TAG, "search dispatch failed", t);
            fail("搜索请求发送失败");
        }
    }

    /** 直接播放已搜索并取流成功的一首歌或歌单（语音指令与工具调用统一走这里）。 */
    public void playResolved(JSONObject json, boolean announce) {
        if (json == null) {
            return;
        }
        String url = json.optString("url", "");
        JSONObject track = json.optJSONObject("track");
        String name = track != null ? track.optString("name", "") : json.optString("name", "");
        String artist = track != null ? track.optString("artist", "") : json.optString("artist", "");
        String src = track != null ? track.optString("source", "") : json.optString("source", "");
        String targetId = track != null ? track.optString("id", "") : "";
        String plName = json.optString("playlist_name", json.optString("playlistName", "")).trim();
        String reqMode = json.optString("play_mode", json.optString("playMode", "")).trim();

        String kindSrc = track != null ? track.optString("source", "") : src;
        queueKind = queueKindFor(plName, kindSrc);
        playlistName = plName;
        if (reqMode.length() > 0) {
            playMode = normalizePlayMode(reqMode);
        } else if (queueKind != KIND_PLAYLIST) {
            // 单曲/绘本默认顺序播放一遍；不被上一首遗留的单曲循环模式污染
            playMode = MODE_ORDER;
        } else if (plName.length() > 0 && MODE_SINGLE.equals(playMode)) {
            // 切换到新歌单若未指定模式，不要沿用上一首的单曲循环
            playMode = MODE_ORDER;
        }

        queue.clear();
        shuffleBag.clear();
        shuffleHistory.clear();
        index = 0;
        JSONArray arr = json.optJSONArray("tracks");
        int matchedIdx = -1;
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) {
                    if (matchedIdx < 0 && targetId.length() > 0 && targetId.equals(item.optString("id", ""))
                            && (src.isEmpty() || src.equalsIgnoreCase(item.optString("source", "")))) {
                        matchedIdx = queue.size();
                    }
                    queue.add(item);
                }
            }
            if (matchedIdx < 0 && targetId.length() > 0) {
                for (int i = 0; i < queue.size(); i++) {
                    JSONObject item = queue.get(i);
                    if (targetId.equals(item.optString("id", ""))) {
                        matchedIdx = i;
                        break;
                    }
                }
            }
            if (matchedIdx < 0 && name.length() > 0) {
                for (int i = 0; i < queue.size(); i++) {
                    JSONObject item = queue.get(i);
                    if (name.equals(item.optString("name", ""))
                            && (artist.isEmpty() || artist.equals(item.optString("artist", "")))) {
                        matchedIdx = i;
                        break;
                    }
                }
            }
        }
        if (matchedIdx >= 0) {
            index = matchedIdx;
        }
        if (queueKind == KIND_SINGLE) {
            // 单曲点播：只保留目标这一首，不把搜索候选塞进自动连播队列
            JSONObject chosen = track;
            if (chosen == null && !queue.isEmpty()) {
                chosen = queue.get(Math.max(0, Math.min(index, queue.size() - 1)));
            }
            queue.clear();
            index = 0;
            if (chosen != null) {
                queue.add(chosen);
            }
        } else if (queue.isEmpty() && track != null) {
            queue.add(track);
            index = 0;
        }
        rebuildShuffleBagLocked();
        if (src.isEmpty() && !queue.isEmpty()) {
            src = queue.get(Math.min(index, queue.size() - 1)).optString("source", "");
        }
        if (url.length() == 0) {
            fail("播放地址是空的");
            return;
        }
        boolean shouldAnnounce = announce || (state == S_SEARCHING && announceNext);
        consecutiveErrors = 0;
        currentTrack = queue.isEmpty() ? track : queue.get(Math.min(index, queue.size() - 1));
        playUrl(url, name, artist, src, shouldAnnounce);
        announceNext = true;
    }

    /** 直接播放搜索结果里的一首（设置页「播放」按钮走这里）。 */
    public void playTrack(JSONObject track) {
        if (track == null) {
            return;
        }
        playlistName = "";
        queueKind = KIND_SINGLE;
        playMode = MODE_ORDER;
        queue.clear();
        shuffleBag.clear();
        shuffleHistory.clear();
        queue.add(track);
        index = 0;
        consecutiveErrors = 0;
        singleFallbackTried = false;
        announceNext = true;
        resolveCurrent();
    }

    /** 下一首（按播放模式：随机从洗牌袋取、顺序/单曲切到下一首）。 */
    public synchronized void next() {
        String direct = Prefs.getString(app, "music.directUrl", "");
        if (queue.isEmpty()) {
            if (direct.length() > 0) {
                currentTrack = null;
                playUrl(direct, "直链播放", "", "direct", false);
            } else {
                stop();
            }
            return;
        }
        if (queueKind == KIND_BOOK && index + 1 >= queue.size()) {
            // 绘本最后一集播完/点下一集：结束，不回绕到第一集
            stop();
            return;
        }
        if (MODE_SHUFFLE.equals(playMode) && queue.size() > 1) {
            index = nextShuffleIndex(shuffleBag, shuffleHistory, queue.size(), index, rng);
        } else {
            index = (index + 1) % queue.size();
        }
        announceNext = true;
        resolveCurrent();
    }

    /** 上一首（随机模式下优先回退历史；单曲/队列只有1首时回到开头）。 */
    public synchronized void previous() {
        String direct = Prefs.getString(app, "music.directUrl", "");
        if (queue.isEmpty()) {
            if (direct.length() > 0) {
                currentTrack = null;
                playUrl(direct, "直链播放", "", "direct", false);
            } else {
                stop();
            }
            return;
        }
        if (queue.size() == 1 && prepared) {
            seekTo(0);
            return;
        }
        if (MODE_SHUFFLE.equals(playMode) && queue.size() > 1) {
            index = prevShuffleIndex(shuffleHistory, queue.size(), index);
        } else {
            index = (index - 1 + queue.size()) % queue.size();
        }
        announceNext = true;
        resolveCurrent();
    }

    /** 跳转到指定毫秒位置（仅在媒体准备完毕后生效；seek 在播放器线程执行）。 */
    public void seekTo(int positionMs) {
        if (!prepared || (state != S_PLAYING && state != S_PAUSED)) {
            return;
        }
        int target = Math.max(0, positionMs);
        if (durationMs > 0) {
            target = Math.min(target, Math.max(0, durationMs - 200));
        }
        final int fTarget = target;
        final int g = gen;
        cachedPositionMs = fTarget;
        postPlayer(new Runnable() {
            @Override
            public void run() {
                MediaPlayer p = hostPlayer;
                if (p == null || g != gen) {
                    return;
                }
                try {
                    p.seekTo(fTarget);
                    cachedPositionMs = fTarget;
                } catch (Throwable t) {
                    Logs.w(TAG, "seekTo failed", t);
                }
            }
        });
        broadcast();
    }

    /** 相对当前位置快进/快退（如 -15000 / +15000 毫秒）。 */
    public void seekBy(int deltaMs) {
        if (!prepared || (state != S_PLAYING && state != S_PAUSED)) {
            return;
        }
        seekTo(currentPositionMs() + deltaMs);
    }

    private final DialogPlayback dialog = new DialogPlayback();
    private volatile float lastAppliedGain = 1f;

    public float dialogGain() {
        return dialog.gain(gen);
    }

    public float lastAppliedGain() {
        return lastAppliedGain;
    }

    void beginDialog() {
        if (!isPlaying()) return;
        int g = gen;
        boolean book = isPictureBook() && prepared && state == S_PLAYING;
        dialog.begin(g, book);
        if (book) pauseInternal();
        else refreshDialogVolume(g);
    }

    void endDialog(boolean allowResume) {
        int g = gen;
        boolean restore = dialog.gain(g) != 1f;
        boolean resumeBook = dialog.finish(g, isPaused());
        if (restore) refreshDialogVolume(g);
        if (allowResume && resumeBook && g == gen) resume();
    }

    private void refreshDialogVolume(final int g) {
        postPlayer(() -> {
            if (g != gen || hostPlayer == null || !prepared) return;
            try {
                float gain = dialog.gain(g);
                hostPlayer.setVolume(gain, gain);
                lastAppliedGain = gain;
            } catch (IllegalStateException e) {
                Logs.w(TAG, "dialog volume failed", e);
            }
        });
    }

    /** 暂停（没有在放就忽略）。 */
    public void pause() {
        dialog.manualControl();
        pauseInternal();
    }

    private void pauseInternal() {
        if (!prepared || state != S_PLAYING) {
            return;
        }
        final int g = gen;
        state = S_PAUSED;
        broadcast();
        postPlayer(new Runnable() {
            @Override
            public void run() {
                MediaPlayer p = hostPlayer;
                if (p == null || g != gen) {
                    return;
                }
                try {
                    p.pause();
                } catch (final Throwable t) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (g != gen) {
                                return;
                            }
                            // 播放器已被系统回收
                            Logs.w(TAG, "pause failed", t);
                            fail("暂停失败");
                        }
                    });
                }
            }
        });
    }

    /** 继续播放（暂停中才有意义）。 */
    public void resume() {
        dialog.manualControl();
        if (!prepared || state != S_PAUSED) {
            return;
        }
        final int g = gen;
        state = S_PLAYING;
        broadcast();
        SpeakerService.onMediaPlaybackStarted(app);
        postPlayer(new Runnable() {
            @Override
            public void run() {
                MediaPlayer p = hostPlayer;
                if (p == null || g != gen) {
                    return;
                }
                try {
                    p.start();
                } catch (final Throwable t) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (g != gen) {
                                return;
                            }
                            Logs.w(TAG, "resume failed", t);
                            fail("继续播放失败");
                        }
                    });
                }
            }
        });
    }

    /** 停止并释放 MediaPlayer（队列保留，方便「下一首」还能接着放）。 */
    public void stop() {
        gen++;
        state = S_IDLE;
        clearLyrics();
        releasePlayer();
        broadcast();
    }

    /** 服务销毁时调用：停播并清空队列。 */
    public void release() {
        gen++;
        state = S_IDLE;
        releasePlayer();
        queue.clear();
        shuffleBag.clear();
        shuffleHistory.clear();
        index = 0;
        queueKind = KIND_SINGLE;
        playlistName = "";
        keyword = "";
        trackName = "";
        trackArtist = "";
        trackSource = "";
        currentTrack = null;
        clearLyrics();
    }

    // ---------------------------------------------------------------- 事件

    /** 搜索结果（Rust {@code musicResult} 事件转发过来）。 */
    void onMusicResult(JSONObject json) {
        if (json == null) {
            return;
        }
        if (state != S_SEARCHING) {
            // 设置页的「测试搜索」也会发 music_search，但那时队列由用户点「播放」决定，
            // 这里只处理「用户让我放歌」的那一路
            return;
        }
        JSONArray tracks = json.optJSONArray("tracks");
        if (tracks == null || tracks.length() == 0) {
            fail("没有搜到「" + keyword + "」，换个说法试试");
            return;
        }
        queueKind = KIND_SINGLE;
        queue.clear();
        shuffleBag.clear();
        shuffleHistory.clear();
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject t = tracks.optJSONObject(i);
            if (t != null) {
                queue.add(t);
            }
        }
        if (queue.isEmpty()) {
            fail("搜索结果里没有可播放的曲目");
            return;
        }
        index = MODE_SHUFFLE.equals(playMode) && queue.size() > 1
                ? rng.nextInt(queue.size())
                : 0;
        rebuildShuffleBagLocked();
        resolveCurrent();
    }

    /** 取流结果（Rust {@code musicUrl} 事件转发过来）。 */
    void onMusicUrl(JSONObject json) {
        if (json == null || (state != S_RESOLVING && state != S_SEARCHING)) {
            return;
        }
        if (!json.optBoolean("ok", false)) {
            String msg = json.optString("msg", "");
            handleTrackFailure(msg.length() > 0 ? msg : "取不到播放地址，可能是音乐源没返回链接");
            return;
        }
        if (state != S_RESOLVING) {
            return;
        }
        String url = json.optString("url", "");
        String name = json.optString("name", "");
        String artist = json.optString("artist", "");
        String src = json.optString("source", "");
        JSONObject track = json.optJSONObject("track");
        if (!queue.isEmpty()) {
            JSONObject cur = queue.get(Math.min(index, queue.size() - 1));
            if (name.length() == 0) {
                name = cur.optString("name", "");
            }
            if (artist.length() == 0) {
                artist = cur.optString("artist", "");
            }
            if (src.length() == 0) {
                src = cur.optString("source", "");
            }
            if (track == null) {
                track = cur;
            }
        }
        currentTrack = track;
        playUrl(url, name, artist, src, announceNext);
        announceNext = true;
    }

    // ---------------------------------------------------------------- 内部

    private void rebuildShuffleBagLocked() {
        refillShuffleBag(shuffleBag, queue.size(), index, rng);
    }

    static void refillShuffleBag(List<Integer> bag, int size, int currentIndex, Random random) {
        bag.clear();
        for (int i = 0; i < size; i++) {
            if (size <= 1 || i != currentIndex) {
                bag.add(i);
            }
        }
        Collections.shuffle(bag, random);
    }

    static int nextShuffleIndex(List<Integer> bag, List<Integer> history, int size, int currentIndex, Random random) {
        if (size <= 1) {
            return 0;
        }
        history.add(currentIndex);
        while (history.size() > 100) {
            history.remove(0);
        }
        if (bag.isEmpty()) {
            refillShuffleBag(bag, size, currentIndex, random);
        }
        if (bag.isEmpty()) {
            return (currentIndex + 1) % size;
        }
        return bag.remove(bag.size() - 1);
    }

    static int prevShuffleIndex(List<Integer> history, int size, int currentIndex) {
        if (size <= 1) {
            return 0;
        }
        while (!history.isEmpty()) {
            int prev = history.remove(history.size() - 1);
            if (prev >= 0 && prev < size && prev != currentIndex) {
                return prev;
            }
        }
        return (currentIndex - 1 + size) % size;
    }

    private void applyLooping() {
        final boolean loop = queueKind != KIND_BOOK && MODE_SINGLE.equals(playMode);
        final int g = gen;
        postPlayer(new Runnable() {
            @Override
            public void run() {
                MediaPlayer p = hostPlayer;
                if (p != null && g == gen && prepared) {
                    try {
                        p.setLooping(loop);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private void replaySingleTrack() {
        if (Prefs.isValidHttpUrl(currentUrl)) {
            playUrl(currentUrl, trackName, trackArtist, trackSource, false);
        } else if (!queue.isEmpty()) {
            announceNext = false;
            resolveCurrent();
        } else {
            String direct = Prefs.getString(app, "music.directUrl", "");
            if (direct.length() > 0) {
                playUrl(direct, trackName.length() > 0 ? trackName : "直链播放", trackArtist, "direct", false);
            } else {
                stop();
            }
        }
    }

    /** 把当前索引那一首丢给核心取流。 */
    private void resolveCurrent() {
        if (queue.isEmpty()) {
            stop();
            return;
        }
        if (index < 0 || index >= queue.size()) {
            index = 0;
        }
        JSONObject t = queue.get(index);
        trackName = t.optString("name", "");
        trackArtist = t.optString("artist", "");
        trackSource = t.optString("source", "");
        currentTrack = t;
        clearLyrics();
        String preUrl = t.optString("url", "").trim();
        if (Prefs.isValidHttpUrl(preUrl)) {
            playUrl(preUrl, trackName, trackArtist, trackSource, announceNext);
            announceNext = true;
            return;
        }
        state = S_RESOLVING;
        broadcast();
        try {
            JSONObject req = new JSONObject();
            req.put("cmd", "music_resolve");
            req.put("track", t);
            SpeakerService.command(app, req.toString());
        } catch (Throwable e) {
            Logs.w(TAG, "resolve dispatch failed", e);
            fail("取流请求发送失败");
        }
    }

    /** 播放器专属线程（懒创建，进程内单例）。 */
    private synchronized void ensurePlayerThread() {
        if (playerHandler != null) {
            return;
        }
        HandlerThread t = new HandlerThread("xz-music-player");
        t.start();
        playerThread = t;
        playerHandler = new Handler(t.getLooper());
    }

    private void postPlayer(Runnable r) {
        ensurePlayerThread();
        Handler h = playerHandler;
        if (h != null) {
            h.post(r);
        }
    }

    private void startPositionPoll(final int g, final MediaPlayer p) {
        pollGen = g;
        Handler h = playerHandler;
        if (h != null) {
            h.removeCallbacks(positionPoll);
            h.post(positionPoll);
        }
    }

    private void stopPositionPoll() {
        pollGen = -1;
        Handler h = playerHandler;
        if (h != null) {
            h.removeCallbacks(positionPoll);
        }
    }

    /** 只允许在播放器线程调用。 */
    private static void releaseQuietly(MediaPlayer p) {
        if (p == null) {
            return;
        }
        try {
            if (p.isPlaying()) {
                p.stop();
            }
        } catch (Throwable ignored) {
            // 已出错停止
        }
        try {
            p.reset();
        } catch (Throwable ignored) {
            // 忽略
        }
        try {
            p.release();
        } catch (Throwable ignored) {
            // 重复 release
        }
    }

    /** 网络流播放：状态机在主线程推进，MediaPlayer 的建档/网络连接/prepare 全在播放器线程。 */
    private void playUrl(String url, String name, String artist, String source, boolean allowAnnounce) {
        if (url == null || url.length() == 0) {
            fail("播放地址是空的");
            return;
        }
        trackName = name == null ? "" : name;
        trackArtist = artist == null ? "" : artist;
        trackSource = source == null ? "" : source;
        currentUrl = url;
        gen++;
        final int g = gen;
        startLyricFetch();
        releasePlayer();
        state = S_PREPARING;
        broadcast();

        boolean needAnnounce = allowAnnounce && Prefs.getBool(app, "skills.announceTrack", true)
                && trackName.length() > 0;
        synchronized (announceLock) {
            announceWaiting = needAnnounce;
            announceWaitGen = needAnnounce ? g : -1;
            preparedPendingStart = null;
            preparedPendingDur = 0;
        }
        if (needAnnounce) {
            // 播报歌名：走媒体流的系统 TTS，先并行预加载音频，等播报真正结束再开播，避免叠音
            final String say = playlistName.length() > 0 && index == 0
                    ? "现在为你播放歌单" + playlistName
                    : "现在为你播放" + (trackArtist.length() > 0 ? trackArtist + "的" : "") + trackName;
            main.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        SkillTts.get(app).speak(say, new Runnable() {
                            @Override
                            public void run() {
                                onAnnounceFinished(g);
                            }
                        });
                    } catch (Throwable ignored) {
                        // 播报失败不阻塞播放
                        onAnnounceFinished(g);
                    }
                }
            });
        }

        final String finalUrl = url;
        postPlayer(new Runnable() {
            @Override
            public void run() {
                prepareOnPlayerThread(g, finalUrl);
            }
        });
    }

    /** 播放器线程：create → setDataSource（网络 IO 在此线程，不阻塞 UI）→ prepareAsync。 */
    private void prepareOnPlayerThread(final int g, final String url) {
        if (g != gen) {
            return;
        }
        MediaPlayer p = new MediaPlayer();
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                Api21.mediaAttributes(p);
            } else {
                // API 19/20 没有 setAudioAttributes，只能指定流类型（媒体流，受媒体音量键控制）
                p.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            p.setOnBufferingUpdateListener(new MediaPlayer.OnBufferingUpdateListener() {
                @Override
                public void onBufferingUpdate(MediaPlayer mp, int percent) {
                    if (g == gen) {
                        bufferedPercent = Math.max(0, Math.min(100, percent));
                    }
                }
            });
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    if (g != gen) {
                        return;
                    }
                    int d = 0;
                    try {
                        d = Math.max(0, mp.getDuration());
                    } catch (Throwable ignored) {
                        d = 0;
                    }
                    final int dur = d;
                    try {
                        mp.setLooping(queueKind != KIND_BOOK && MODE_SINGLE.equals(playMode));
                    } catch (Throwable ignored) {
                    }
                    boolean deferStart = false;
                    synchronized (announceLock) {
                        if (announceWaiting && announceWaitGen == g) {
                            preparedPendingStart = mp;
                            preparedPendingDur = dur;
                            deferStart = true;
                        }
                    }
                    if (deferStart) {
                        return;
                    }
                    startPreparedPlayer(g, mp, dur);
                }
            });
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    if (g != gen) {
                        return;
                    }
                    stopPositionPoll();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (g != gen) {
                                return;
                            }
                            int action = completionAction(queueKind, playMode, index, queue.size());
                            if (action == COMPLETE_REPLAY) {
                                replaySingleTrack();
                            } else if (action == COMPLETE_NEXT) {
                                next();
                            } else {
                                stop();
                            }
                        }
                    });
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, final int what, final int extra) {
                    if (g != gen) {
                        return true;
                    }
                    stopPositionPoll();
                    final String host = safeHost(url);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (g != gen) {
                                return;
                            }
                            Logs.w(TAG, "media error what=" + what + " extra=" + extra + " host=" + host);
                            handleTrackFailure("播放出错（网络或解码失败）");
                        }
                    });
                    return true;
                }
            });
            // 网络流：传入浏览器 User-Agent 与平台匹配的 Referer，避免部分音源 CDN 返回 403/416。
            // 部分 ROM（Android 8.1 实测）的 setDataSource(Context, Uri, headers) 不认 http(s)，
            // 会抛 "No content provider"；此时退回 String 路径重载。
            Map<String, String> headers = buildMediaHeaders(url);
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                try {
                    p.setDataSource(app, Uri.parse(url), headers);
                } catch (FileNotFoundException noProvider) {
                    setHttpDataSource(p, url, headers);
                }
            } else {
                p.setDataSource(app, Uri.parse(url), headers);
            }
            hostPlayer = p;
            p.prepareAsync();
        } catch (Throwable t) {
            // URL 非法 / 媒体框架忙 / 播放器数量耗尽
            Logs.w(TAG, "setDataSource failed host=" + safeHost(url), t);
            releaseQuietly(p);
            hostPlayer = null;
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (g == gen) {
                        handleTrackFailure("无法播放这个地址");
                    }
                }
            });
        }
    }

    /**
     * http(s) 数据源：优先反射调用带请求头的 setDataSource(String, Map)（公开 SDK 未暴露），
     * 反射被拦截时退回 setDataSource(String)。两种方式都能被老机器 AWPlayer 识别为网络流。
     */
    private static void setHttpDataSource(MediaPlayer p, String url, Map<String, String> headers)
            throws IOException {
        try {
            Method m = MediaPlayer.class.getMethod("setDataSource", String.class, Map.class);
            m.invoke(p, url, headers);
            return;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            // 其它异常（隐藏 API 受限/ROM 差异）退回公开 String 重载
        } catch (Throwable ignored) {
            // 隐藏 API 受限或 ROM 无此方法：退回公开 String 重载（不带自定义请求头）
        }
        p.setDataSource(url);
    }

    private static Map<String, String> buildMediaHeaders(String url) {
        Map<String, String> h = new HashMap<String, String>();
        h.put("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        String low = url == null ? "" : url.toLowerCase(Locale.ROOT);
        if (low.contains("kuwo.cn")) {
            h.put("Referer", "http://kuwo.cn/");
        } else if (low.contains("qqmusic") || low.contains("y.qq.com") || low.contains("qq.com")) {
            h.put("Referer", "https://y.qq.com/");
        } else if (low.contains("126.net") || low.contains("163.com")) {
            h.put("Referer", "https://music.163.com/");
        } else if (low.contains("kugou.com")) {
            h.put("Referer", "https://www.kugou.com/");
        } else if (low.contains("migu.cn")) {
            h.put("Referer", "https://m.music.migu.cn/");
        }
        return h;
    }

    private static String safeHost(String url) {
        try {
            String h = Uri.parse(url).getHost();
            return h == null ? "" : h;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 单曲取流/播放出错时自动尝试下一首（最多连跳 5 首），单曲时按歌名做跨平台兜底。 */
    private void handleTrackFailure(String msg) {
        if (queue.size() > 1 && consecutiveErrors < Math.min(5, queue.size() - 1)) {
            consecutiveErrors++;
            if (MODE_SHUFFLE.equals(playMode)) {
                index = nextShuffleIndex(shuffleBag, shuffleHistory, queue.size(), index, rng);
            } else {
                index = (index + 1) % queue.size();
            }
            Logs.i(TAG, "skipping failed track (" + msg + "), retry index=" + index);
            resolveCurrent();
            return;
        }
        if (allowsMusicSearchFallback(queueKind) && queue.size() == 1 && !singleFallbackTried && trackName != null && trackName.trim().length() > 0) {
            if (msg != null && (msg.contains("授权") || msg.contains("需更新")
                    || msg.contains("APP_UPGRADE_REQUIRED") || msg.contains("HTTP 401"))) {
                fail(msg);
                return;
            }
            String q = (trackName.trim()
                    + (trackArtist != null && trackArtist.trim().length() > 0 ? (" " + trackArtist.trim()) : ""))
                    .trim();
            Logs.i(TAG, "single track failed (" + msg + "), fallback search-and-play: " + q);
            playByQueryInternal(q, "", playMode, true);
            return;
        }
        fail(msg);
    }

    private void onAnnounceFinished(final int g) {
        final MediaPlayer pending;
        final int dur;
        synchronized (announceLock) {
            if (g != announceWaitGen) {
                return;
            }
            announceWaiting = false;
            pending = preparedPendingStart;
            dur = preparedPendingDur;
            preparedPendingStart = null;
            preparedPendingDur = 0;
        }
        if (pending == null || g != gen) {
            return;
        }
        postPlayer(new Runnable() {
            @Override
            public void run() {
                startPreparedPlayer(g, pending, dur);
            }
        });
    }

    private void startPreparedPlayer(final int g, final MediaPlayer mp, final int dur) {
        if (g != gen || mp == null) {
            return;
        }
        boolean started = true;
        Throwable startErr = null;
        try {
            float gain = dialog.gain(g);
            mp.setVolume(gain, gain);
            lastAppliedGain = gain;
            mp.start();
        } catch (Throwable t) {
            started = false;
            startErr = t;
        }
        if (!started) {
            final Throwable err = startErr;
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (g != gen) {
                        return;
                    }
                    Logs.w(TAG, "start failed", err);
                    fail("开始播放失败");
                }
            });
            return;
        }
        startPositionPoll(g, mp);
        main.post(new Runnable() {
            @Override
            public void run() {
                if (g != gen) {
                    return;
                }
                prepared = true;
                // 准备回调排队时可能刚进入或退出对话，重新读取当前增益。
                refreshDialogVolume(g);
                durationMs = dur;
                consecutiveErrors = 0;
                state = S_PLAYING;
                broadcast();
                // 媒体真正开声即退出实时对话（聆听/追问/思考），待机态仍保留唤醒词
                SpeakerService.onMediaPlaybackStarted(app);
            }
        });
    }

    private void releasePlayer() {
        synchronized (announceLock) {
            announceWaiting = false;
            announceWaitGen = -1;
            preparedPendingStart = null;
            preparedPendingDur = 0;
        }
        prepared = false;
        durationMs = 0;
        bufferedPercent = 0;
        cachedPositionMs = 0;
        stopPositionPoll();
        // 释放在播放器线程执行；与之后 post 的 prepare 按 FIFO 排序，不会误杀新播放器
        postPlayer(new Runnable() {
            @Override
            public void run() {
                MediaPlayer p = hostPlayer;
                hostPlayer = null;
                releaseQuietly(p);
            }
        });
    }

    /** 失败收口：广播 error(code=music) 并回到空闲，不崩。 */
    private void fail(String msg) {
        JSONObject j = new JSONObject();
        try {
            j.put("type", "error");
            j.put("code", "music");
            j.put("msg", msg == null ? "" : msg);
        } catch (Throwable ignored) {
            // 忽略
        }
        sendEvent("error", j.toString());
        gen++;
        state = S_IDLE;
        clearLyrics();
        releasePlayer();
        broadcast();
    }

    // ---------------------------------------------------------------- 歌词

    /** 停止/切歌时丢弃旧歌词与仍在途的取词请求。 */
    private void clearLyrics() {
        lyricGen++;
        lyricTrackKey = "";
        lyricLines = Collections.emptyList();
        Future<?> f = lyricFuture;
        lyricFuture = null;
        if (f != null) {
            f.cancel(true);
        }
    }

    /**
     * 异步获取当前曲目的 LRC 歌词。
     *
     * <p>只有一首歌刚开始播放且本地尚未缓存同一首歌的歌词时才发请求；取回结果时校验代次，
     * 过期的回包不会覆盖新歌。获取失败只是不显示歌词，不影响播放。
     */
    private void startLyricFetch() {
        final String name = trackName == null ? "" : trackName.trim();
        final String artist = trackArtist == null ? "" : trackArtist.trim();
        if (name.length() == 0 || "直链播放".equals(name) || isPictureBook()) {
            clearLyrics();
            return;
        }
        final String key = (name + "\n" + artist).toLowerCase(Locale.ROOT);
        if (key.equals(lyricTrackKey) && !lyricLines.isEmpty()) {
            // 单曲循环/同一首重播：直接复用已取到的歌词，避免闪一下
            return;
        }
        clearLyrics();
        lyricTrackKey = key;
        final int token = lyricGen;
        final JSONObject track = currentTrack;
        final String source = track != null && track.optString("source", "").length() > 0
                ? track.optString("source", "") : trackSource;
        final String trackId = trackIdOf(track, source);
        final String interval = track == null ? "" : track.optString("interval", "");
        final String base = Prefs.getString(app, "music.base", "");
        final String apiKey = Prefs.getString(app, "music.apiKey", "");
        final int timeoutMs = Prefs.getInt(app, "music.timeoutMs", 4000);
        try {
            lyricFuture = lyricExecutor.submit(new Runnable() {
                @Override
                public void run() {
                    final List<LrcLine> got = LyricsRepository.fetch(
                            name, artist, source, trackId, interval, base, apiKey, timeoutMs);
                    Logs.i(TAG, "lyrics " + (got.isEmpty() ? "not found" : "loaded lines=" + got.size())
                            + " track=" + name);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (token != lyricGen) {
                                return;
                            }
                            lyricLines = got.isEmpty()
                                    ? Collections.<LrcLine>emptyList()
                                    : Collections.unmodifiableList(new ArrayList<LrcLine>(got));
                            broadcast();
                        }
                    });
                }
            });
        } catch (Throwable t) {
            Logs.w(TAG, "lyric fetch dispatch failed", t);
            lyricLines = Collections.emptyList();
        }
    }

    /** 按平台挑出最合适的歌曲 ID：QQ 用 songmid、酷狗用 hash，其余用 id。 */
    private static String trackIdOf(JSONObject track, String source) {
        if (track == null) {
            return "";
        }
        String src = source == null ? "" : source.toLowerCase(Locale.ROOT);
        String[] keys;
        if ("tx".equals(src)) {
            keys = new String[]{"songmid", "mid", "songId", "song_id", "id"};
        } else if ("kg".equals(src)) {
            keys = new String[]{"hash", "FileHash", "songmid", "id"};
        } else {
            keys = new String[]{"id", "songmid", "songId", "song_id", "hash"};
        }
        for (String k : keys) {
            String v = track.optString(k, "").trim();
            if (v.length() > 0) {
                return v;
            }
        }
        return "";
    }

    /** 广播播放状态（UI 靠它刷新「正在播放 xxx」）。 */
    private void broadcast() {
        JSONObject j = new JSONObject();
        try {
            j.put("type", "music_state");
            j.put("playing", state == S_PLAYING || state == S_PREPARING);
            j.put("paused", state == S_PAUSED);
            j.put("state", stateName());
            j.put("name", trackName);
            j.put("artist", trackArtist);
            j.put("source", trackSource);
            j.put("isBook", isPictureBook());
            j.put("playMode", playMode);
            j.put("playModeText", playModeText());
            j.put("playlistName", playlistName);
            j.put("index", queue.isEmpty() ? 0 : index + 1);
            j.put("total", queue.size());
            j.put("positionMs", currentPositionMs());
            j.put("durationMs", durationMs());
            j.put("bufferedPercent", bufferedPercent);
            j.put("hasLyrics", hasLyrics());
            j.put("text", stateText());
        } catch (Throwable ignored) {
            // 忽略
        }
        sendEvent("music_state", j.toString());
    }

    private String stateName() {
        switch (state) {
            case S_SEARCHING:
                return "searching";
            case S_RESOLVING:
                return "resolving";
            case S_PREPARING:
                return "preparing";
            case S_PLAYING:
                return "playing";
            case S_PAUSED:
                return "paused";
            default:
                return "idle";
        }
    }

    private void sendEvent(String type, String json) {
        try {
            Intent i = new Intent(SpeakerService.ACTION_EVENT).setPackage(app.getPackageName());
            i.putExtra("type", type);
            i.putExtra("json", json == null ? "{}" : json);
            app.sendBroadcast(i);
        } catch (Throwable t) {
            // 广播队列满 / 应用被冻结
            Logs.w(TAG, "broadcast failed", t);
        }
    }

    /** API 21+：媒体音频属性（等价于 STREAM_MUSIC，但带用途信息）。 */
    private static final class Api21 {
        static void mediaAttributes(MediaPlayer p) {
            android.media.AudioAttributes attrs = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            p.setAudioAttributes(attrs);
        }
    }
}
