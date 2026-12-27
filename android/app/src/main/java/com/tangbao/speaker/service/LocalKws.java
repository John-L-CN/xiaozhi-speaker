package com.tangbao.speaker.service;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.SherpaNative;
import com.tangbao.speaker.core.CoreBridge;
import com.tangbao.speaker.data.Prefs;
import com.tangbao.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * 端侧唤醒词引擎（sherpa-onnx KWS，zipformer zh-en 3M，2025-12-20，fp32 权重约 13 MB）。
 *
 * <p>定位：<b>不需要录制</b>的唤醒词。模型只吃关键词的音素序列，
 * 内置「糖包糖包 / 你好糖包 / 糖包你好」，并支持中文自定义词，
 * 自定义按 {@code t áng b āo @糖包} 的格式写拼音即可（{@link WakeWords}）。
 *
 * <p>线程模型：
 * <ul>
 *   <li>{@link #init(Context)} 起一条 {@code xz-kws-load} 线程把 assets 里的模型
 *       落到 {@code files/kws/}、生成 keywords.txt、加载引擎（约 200~400 ms）；</li>
 *   <li>{@link #feed(short[], int)} 由采集线程每 20 ms 调一次，命中就通过
 *       {@code CoreBridge.request({"cmd":"wake_hit"})} 告诉核心，核心再决定是
 *       「唤醒」还是「唤醒词打断」；</li>
 *   <li>引擎不可用（老系统 / 缺模型 / JNI 加载失败）时静默降级为录制模板唤醒。</li>
 * </ul>
 */
public final class LocalKws {

    private static final String TAG = "XZKws";

    /** assets 下的目录（与 ASR 模型的 models/asr 并列）。 */
    public static final String ASSET_DIR = "models/kws";
    public static final String FILE_ENCODER = "encoder.onnx";
    public static final String FILE_DECODER = "decoder.onnx";
    public static final String FILE_JOINER = "joiner.onnx";
    public static final String FILE_TOKENS = "tokens.txt";
    private static final String FILE_KEYWORDS = "keywords.txt";
    private static final String MARKER = ".model_version";
    private static final String MARKER_VALUE = "kws-zipformer-zh-en-3M-2025-12-20-fp32-v1";

    /** 命中后的冷却（与核心的 wake.cooldownMs 叠加，避免一连串重复命中）。 */
    private static final long HIT_COOLDOWN_MS = 1200;
    /** KWS 异步队列上限：50 帧 = 1 秒。正常情况下应始终接近 0，积压说明推理跟不上实时。 */
    private static final int QUEUE_FRAMES = 50;

    private static final LocalKws INSTANCE = new LocalKws();

    public static LocalKws get() {
        return INSTANCE;
    }

    private final Object lock = new Object();

    private volatile Context app;
    /** 以下加载状态都由 {@link #lock} 保护：同一时刻只允许一个加载线程。 */
    private boolean loading;
    /** 加载期间又来了 reload：本次加载结束后再按最新配置重载一次（合并多次请求）。 */
    private boolean pendingReload;
    /** release() 取消了尚未结束的加载；此时若又有 init()，要在当前加载线程收尾时补一次。 */
    private boolean cancelled;
    /** 每次 release()/开始下一轮加载都会自增；旧加载线程发现代数不匹配就丢弃自己新建的引擎。 */
    private int generation;

    private volatile boolean ready;
    private volatile String reason = "尚未初始化";
    private volatile String activeWords = "";

    private volatile KeywordSpotter spotter;
    private volatile OnlineStream stream;

    private volatile float threshold = 0.25f;
    private volatile float boost = WakeWords.DEFAULT_KWS_BOOST;
    private volatile String loadedWordsInput = "";
    private volatile float loadedThreshold = -1f;
    private volatile float loadedManualThr = -1f;
    private volatile float loadedBoost = -1f;
    private volatile float loadedSensitivity = -1f;
    private volatile String loadedLevel = "";
    private final WakeEvidence evidence = new WakeEvidence();
    private volatile long lastHitAtMs;
    private volatile int reported = -1;

    private final ArrayBlockingQueue<short[]> decodeQueue =
            new ArrayBlockingQueue<short[]>(QUEUE_FRAMES);
    private final Object workerLock = new Object();
    private Thread decodeWorker;
    /** 推理跟不上、丢弃过旧帧时必须重置 sherpa 流，不能把有缺口的两段音频硬拼在一起。 */
    private volatile boolean resetPending;
    private volatile int droppedFrames;
    private volatile int kwsCandidates;
    private volatile int kwsAccepted;
    private volatile int kwsRejected;
    private volatile long lastDecodeMs;
    private volatile long lastOverflowLogMs;
    /** 单次推理异常不再永久停用 KWS：先重置流重试，连续多次才判定引擎不可用。 */
    private volatile int consecutiveErrors;

    /** 喂帧用的临时缓冲（采集线程固定 320 采样，避免每帧 new）。 */
    private volatile float[] scratch;
    /** 累计解码次数（诊断用）。 */
    private volatile int decodes;
    private volatile boolean paused;

    /** 唤醒引擎状态变化监听（加载开始/结束/释放），回调在主线程。 */
    public interface Listener {
        void onKwsChanged();
    }

    private static final java.util.List<Listener> LISTENERS =
            new java.util.concurrent.CopyOnWriteArrayList<Listener>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile List<String> warnings = new ArrayList<String>();
    private volatile String loadError = "";
    private volatile boolean prefsHooked;
    private volatile String lastPrefsSig = "";

    private LocalKws() {
    }

    public void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) {
            LISTENERS.add(l);
        }
    }

    public void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    public boolean isLoading() {
        synchronized (lock) {
            return loading;
        }
    }

    public List<String> warnings() {
        return warnings;
    }

    /** 非空表示最近一次重载未生效（例如仍沿用旧引擎），供设置页展示原因。 */
    public String loadError() {
        return loadError == null ? "" : loadError;
    }

    /** 当前 Prefs 期望生效的唤醒词人话标签（加载中预览用）。 */
    public String targetWordsLabel() {
        Context c = app;
        if (c == null) {
            return activeWords();
        }
        return WakeWords.labelsText(wordsInput(c));
    }

    private void notifyStateChanged() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : LISTENERS) {
                    try {
                        l.onKwsChanged();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public boolean isReady() {
        return ready && spotter != null && stream != null;
    }

    public String reason() {
        return reason == null ? "" : reason;
    }

    private boolean configMatchesLocked(Context c) {
        if (!ready || c == null) {
            return false;
        }
        if (!wordsInput(c).equals(loadedWordsInput)) {
            return false;
        }
        String level = WakeWords.normalizeLevel(Prefs.getString(c, "wake.level", ""));
        if (!level.equals(loadedLevel)) {
            return false;
        }
        float sens = Prefs.getFloat(c, "wake.sensitivity", 0.62f);
        float manualThr = WakeWords.clampKwsThreshold(
                Prefs.getFloat(c, "wake.kwsThreshold", WakeWords.DEFAULT_KWS_THRESHOLD));
        float wantThr = WakeWords.effectiveKwsThreshold(level, sens, manualThr);
        float wantBoost = WakeWords.effectiveKwsBoost(level,
                Prefs.getFloat(c, "wake.kwsScore", WakeWords.DEFAULT_KWS_BOOST));
        return Math.abs(wantThr - loadedThreshold) <= 1e-4f
                && Math.abs(wantBoost - loadedBoost) <= 1e-4f;
    }

    /** 已生效的唤醒词（人话，逗号分隔）。 */
    public String activeWords() {
        return activeWords == null ? "" : activeWords;
    }

    /** 当前命中门限（0~1）。 */
    public float threshold() {
        return threshold;
    }

    /** 已加载的唤醒词输入串（配置变化比对用）。 */
    public String inputWords() {
        return loadedWordsInput == null ? "" : loadedWordsInput;
    }

    /** 累计解码次数（诊断用；只增不减）。 */
    public int decodeCount() {
        return decodes;
    }

    /** 因推理积压而丢弃的帧数（诊断用；>0 表示设备 CPU 跟不上 KWS 实时）。 */
    public int droppedFrames() {
        return droppedFrames;
    }

    public int candidateCount() { return kwsCandidates; }
    public int acceptedCount() { return kwsAccepted; }
    public int rejectedCount() { return kwsRejected; }
    public long lastDecodeMs() { return lastDecodeMs; }

    /** 当前待解码帧数（诊断用）。 */
    public int queuedFrames() {
        return decodeQueue.size();
    }

    /** 已加载的统一灵敏度档位（空串 = 旧配置，沿用灵敏度/手调门限）。 */
    public String inputLevel() {
        return loadedLevel == null ? "" : loadedLevel;
    }

    /** 已加载的唤醒灵敏度（配置变化比对用）。 */
    public float inputSensitivity() {
        return loadedSensitivity;
    }

    /** 已加载的端侧门限（实际生效值，含灵敏度自动换算）。 */
    public float inputThreshold() {
        return loadedThreshold;
    }

    /** 已加载的手调门限原值（0 = 自动），用于判断配置是否变过。 */
    public float inputManualThreshold() {
        return loadedManualThr;
    }

    /** 已加载的关键词加权（配置变化比对用）。 */
    public float inputBoost() {
        return loadedBoost;
    }

    /** 当前生效的关键词加权（0 号 path 的 boosting score）。 */
    public float boost() {
        return boost;
    }

    public void init(Context ctx) {
        if (ctx == null) {
            return;
        }
        Context c = ctx.getApplicationContext();
        app = c;
        boolean drift;
        synchronized (lock) {
            ensurePrefsHookLocked(c);
            drift = !loading && !configMatchesLocked(c);
        }
        requestLoad(drift);
    }

    private static String prefsSig(Context c) {
        String level = Prefs.getString(c, "wake.level", "");
        return wordsInput(c) + "\n" + level
                + "\n" + Prefs.getFloat(c, "wake.sensitivity", 0.62f)
                + "\n" + Prefs.getFloat(c, "wake.kwsThreshold", WakeWords.DEFAULT_KWS_THRESHOLD)
                + "\n" + Prefs.getFloat(c, "wake.kwsScore", WakeWords.DEFAULT_KWS_BOOST);
    }

    /** 进程内直接监听唤醒配置变更并负责重载，不依赖 SpeakerService 是否已启动/绑定。 */
    private void ensurePrefsHookLocked(Context c) {
        if (prefsHooked) {
            return;
        }
        prefsHooked = true;
        lastPrefsSig = prefsSig(c);
        Prefs.addListener(new Prefs.Listener() {
            @Override
            public void onConfigChanged(org.json.JSONObject cfg) {
                Context a = app;
                if (a == null) {
                    return;
                }
                String sig = prefsSig(a);
                if (sig.equals(lastPrefsSig)) {
                    return;
                }
                lastPrefsSig = sig;
                requestLoad(true);
            }
        });
    }

    /** 唤醒词 / 门限 / 灵敏度改过：按最新配置重载（模型文件不重下；旧引擎在加载期间继续工作）。 */
    public void reload(Context ctx) {
        Context c = ctx == null ? app : ctx.getApplicationContext();
        if (c == null) {
            return;
        }
        app = c;
        requestLoad(true);
    }

    /**
     * 串行加载。加载中再来的 reload 只置一个 pending 标记，结束后按最新 Prefs 重载一次，
     * 不会出现两个线程互相推倒对方引擎的竞态。init() 在已就绪时是幂等的；
     * 上次加载失败（ready=false）时再次 init() 会重试。
     */
    private void requestLoad(boolean force) {
        boolean start = false;
        boolean notify = false;
        synchronized (lock) {
            if (loading) {
                // 加载中又有 reload（或 release 后重新 init）：合并成结束后再加载一次；
                // 加载线程存活期间永远不新开第二条加载线程，彻底避免并发互相 release。
                if (force || cancelled) {
                    pendingReload = true;
                    notify = true;
                }
            } else if (force || !ready) {
                loading = true;
                pendingReload = false;
                cancelled = false;
                start = true;
            }
        }
        if (notify || start) {
            notifyStateChanged();
        }
        if (!start) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loaderLoop();
            }
        }, "xz-kws-load");
        t.setDaemon(true);
        t.start();
    }

    private void loaderLoop() {
        while (true) {
            final int myGen;
            synchronized (lock) {
                if (!loading) {
                    return;
                }
                cancelled = false;
                myGen = ++generation;
            }
            loadOnce(myGen);
            boolean finished = false;
            synchronized (lock) {
                if (pendingReload) {
                    pendingReload = false;
                } else {
                    loading = false;
                    cancelled = false;
                    finished = true;
                }
            }
            notifyStateChanged();
            if (finished) {
                return;
            }
        }
    }

    public void release() {
        stopWorker();
        OnlineStream s;
        KeywordSpotter k;
        synchronized (lock) {
            // 让还在跑的加载线程作废，它会在收尾时释放自己新建的引擎。
            // loading 保持原值直到加载线程退出——期间再 init() 会合并成 pendingReload，
            // 保证始终只有一条加载线程。
            generation++;
            cancelled = true;
            pendingReload = false;
            ready = false;
            reason = "尚未初始化";
            s = stream;
            stream = null;
            k = spotter;
            spotter = null;
        }
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
        if (k != null) {
            try {
                k.release();
            } catch (Throwable ignored) {
            }
        }
        notifyStateChanged();
    }

    /**
     * 喂一帧 16 kHz PCM16（采集线程调用，固定 320 采样）。
     *
     * <p>返回命中的唤醒词，没有命中返回 null（仅调试用；真正的分发在 {@link #feedAndDispatch}）。
     */
    public String feed(short[] pcm, int len) {
        if (!ready || pcm == null || len <= 0) {
            return null;
        }
        float[] buf = scratch;
        if (buf == null || buf.length < len) {
            buf = new float[len];
            scratch = buf;
        }
        for (int i = 0; i < len; i++) {
            buf[i] = pcm[i] / 32768f;
        }
        try {
            synchronized (lock) {
                // 在锁内取引擎引用：reload 换引擎/ release 释放旧引擎都在同一把锁下，
                // 不会出现 feed 拿着已释放的 stream 去解码。
                KeywordSpotter k = spotter;
                OnlineStream s = stream;
                if (!ready || k == null || s == null) {
                    return null;
                }
                if (resetPending) {
                    resetPending = false;
                    evidence.clear();
                    k.reset(s);
                }
                evidence.push(pcm, len);
                s.acceptWaveform(buf.length == len ? buf : Arrays.copyOf(buf, len), 16000);
                boolean rdy = k.isReady(s);
                while (rdy) {
                    decodes++;
                    k.decode(s);
                    KeywordSpotterResult r = k.getResult(s);
                    String hit = r == null || r.keyword == null ? "" : r.keyword.trim();
                    if (hit.length() > 0) {
                        Logs.i(TAG, "raw hit=" + hit);
                        k.reset(s);
                        kwsCandidates++;
                        boolean accepted = evidence.supportsHit(WakeWords.LEVEL_SENSITIVE.equals(inputLevel()));
                        evidence.clear();
                        if (!accepted) {
                            kwsRejected++;
                            Logs.i(TAG, "忽略缺少连续能量变化的唤醒候选");
                            return null;
                        }
                        kwsAccepted++;
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - lastHitAtMs >= HIT_COOLDOWN_MS) {
                            lastHitAtMs = now;
                            consecutiveErrors = 0;
                            return hit;
                        }
                    }
                    // 解完一帧就重新看能不能继续解（isReady 会随内部特征窗口变化）
                    rdy = k.isReady(s);
                }
            }
            consecutiveErrors = 0;
        } catch (Throwable t) {
            int n = consecutiveErrors + 1;
            consecutiveErrors = n;
            resetPending = true;
            Logs.w(TAG, "kws feed failed (" + n + ")", t);
            if (n >= 5 || t instanceof OutOfMemoryError || t instanceof UnsatisfiedLinkError) {
                setUnavailable("唤醒引擎运行时异常：" + t.getClass().getSimpleName());
            }
        }
        return null;
    }

    /**
     * 采集线程用：异步入队并在专用后台线程解码，绝不阻塞 AudioRecord 实时采集循环。
     *
     * <p>调试用：{@link #setPaused(boolean)} 打开时采集线程不再喂帧，
     * 便于用一段 WAV 在无麦克风环境里做端到端验证。
     */
    public void feedAndDispatch(short[] pcm, int len) {
        if (paused || !ready || pcm == null || len <= 0) {
            return;
        }
        ensureWorker();
        short[] copy = Arrays.copyOf(pcm, len);
        if (!decodeQueue.offer(copy)) {
            // 队列已满：清除积压音频并标记在下一帧解码前重置引擎。
            // 旧实现只丢帧不重置，sherpa 会把断档前后硬拼成一段“新语音”，
            // 播放/思考时 CPU 一忙就再也拼不出完整唤醒词（远场/打断识别率骤降）。
            resetStream();
            decodeQueue.offer(copy);
            droppedFrames += QUEUE_FRAMES;
            long now = SystemClock.elapsedRealtime();
            if (now - lastOverflowLogMs > 5000L) {
                lastOverflowLogMs = now;
                Logs.w(TAG, "kws queue overflow: dropped=" + droppedFrames
                        + " queued=" + decodeQueue.size() + " (reset stream)");
            }
        }
    }

    private void ensureWorker() {
        synchronized (workerLock) {
            if (decodeWorker != null && decodeWorker.isAlive()) {
                return;
            }
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // 唤醒识别必须优先于普通后台任务；TTS 播放同时跑时也不能被饿死。
                        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                    } catch (Throwable ignored) {
                        // 个别 ROM 限制线程优先级
                    }
                    while (true) {
                        try {
                            short[] pcm = decodeQueue.take();
                            if (!ready || paused) {
                                continue;
                            }
                            long t0 = System.nanoTime();
                            String hit = feed(pcm, pcm.length);
                            lastDecodeMs = (System.nanoTime() - t0) / 1000000L;
                            if (hit != null && !resetPending && ready && !paused) {
                                dispatchHit(hit);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        } catch (Throwable t) {
                            Logs.w(TAG, "kws worker error", t);
                        }
                    }
                }
            }, "xz-kws-decode");
            t.setDaemon(true);
            decodeWorker = t;
            t.start();
        }
    }

    private void stopWorker() {
        Thread t;
        synchronized (workerLock) {
            t = decodeWorker;
            decodeWorker = null;
            decodeQueue.clear();
        }
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
        }
    }

    /** 采集链路切换或重开时标记重置流，避免把前后不同增益/有缺口的音频拼在一起。 */
    public void resetStream() {
        decodeQueue.clear();
        resetPending = true;
    }

    /** 调试/测试用：临时只让外部喂帧（不打断音频线程的其它逻辑）。 */
    public void setPaused(boolean p) {
        paused = p;
        Logs.i(TAG, "mic feed paused=" + p);
    }

    /** 把一次命中发给核心（唤醒 / 唤醒词打断由核心仲裁）。 */
    public void dispatchHit(String hit) {
        Logs.i(TAG, "wake hit: " + hit);
        try {
            JSONObject j = new JSONObject();
            j.put("cmd", "wake_hit");
            j.put("word", hit);
            j.put("score", 1.0);
            CoreBridge.request(j.toString());
        } catch (Throwable t) {
            Logs.w(TAG, "dispatch wake_hit failed", t);
        }
    }

    // ---------------------------------------------------------------- 加载

    /**
     * 一次完整加载：在锁外把新引擎建好，再在 {@code lock} 内原子替换旧引擎。
     * 旧引擎在加载期间仍然可用（不会出现 reload 窗口的“尚未初始化”）；加载失败也保留旧引擎。
     * 加载期间若 release() 让代数变化，新引擎直接丢弃释放，绝不写回状态。
     */
    private void loadOnce(int gen) {
        String why = "";
        String thrNote = "";
        float sens = 0f;
        float manualThr = 0f;
        float thr = 0f;
        float boost = 0f;
        String level = "";
        String wordsInput = "";
        WakeWords.Built built = null;
        KeywordSpotter builtK = null;
        OnlineStream builtS = null;
        boolean ok = false;
        try {
            Context c = app;
            if (c == null) {
                throw new IllegalStateException("没有 Context");
            }
            if (!SherpaNative.load()) {
                throw new IllegalStateException(SherpaNative.lastError());
            }
            long tPrep = SystemClock.elapsedRealtime();
            File dir = prepareFiles(c);
            String tokensTxt = readFile(new File(dir, FILE_TOKENS));
            Set<String> tokens = WakeWords.parseTokenSet(tokensTxt);

            sens = Prefs.getFloat(c, "wake.sensitivity", 0.62f);
            // 统一档位优先：有档位 → 门限/加权都由档位换算（用户不再面对门限、增益旋钮）。
            // 没有档位的旧配置：手调 wake.kwsThreshold（>0）直接用；为 0 时按灵敏度自动换算。
            level = WakeWords.normalizeLevel(Prefs.getString(c, "wake.level", ""));
            manualThr = WakeWords.clampKwsThreshold(
                    Prefs.getFloat(c, "wake.kwsThreshold", WakeWords.DEFAULT_KWS_THRESHOLD));
            thr = WakeWords.effectiveKwsThreshold(level, sens, manualThr);
            boost = WakeWords.effectiveKwsBoost(level,
                    Prefs.getFloat(c, "wake.kwsScore", WakeWords.DEFAULT_KWS_BOOST));
            // 建 keywords.txt 时：档位模式把换算后的门限写进 #；旧模式保持「手调>0 才写 #，否则回落全局」
            float lineThr = WakeWords.isValidLevel(level) ? thr : manualThr;
            thrNote = WakeWords.isValidLevel(level) ? "(档位 " + level + ")"
                    : (manualThr > 0f ? "(手调)" : "(灵敏度 " + sens + ")");
            wordsInput = wordsInput(c);
            built = WakeWords.build(wordsInput, tokens, lineThr, boost);
            for (String w : built.warnings) {
                Logs.i(TAG, w);
            }

            File keywordsFile = new File(dir, FILE_KEYWORDS);
            writeFile(keywordsFile, built.keywordsText);

            OnlineModelConfig mc = new OnlineModelConfig();
            mc.transducer = new OnlineTransducerModelConfig(
                    new File(dir, FILE_ENCODER).getAbsolutePath(),
                    new File(dir, FILE_DECODER).getAbsolutePath(),
                    new File(dir, FILE_JOINER).getAbsolutePath());
            mc.tokens = new File(dir, FILE_TOKENS).getAbsolutePath();
            // 3M zipformer fp32 在 8 核机上给 4 线程，四核 2 线程，双核 1 线程，
            // 避免播放同时占核时 KWS 推理掉到实时以下。
            int cores = Runtime.getRuntime().availableProcessors();
            mc.numThreads = cores >= 8 ? 4 : (cores >= 4 ? 2 : 1);
            mc.provider = "cpu";
            mc.modelType = "zipformer2";
            mc.debug = false;

            KeywordSpotterConfig cfg = new KeywordSpotterConfig();
            cfg.featConfig = new FeatureConfig(16000, 80);
            cfg.modelConfig = mc;
            cfg.maxActivePaths = WakeWords.MAX_ACTIVE_PATHS;
            cfg.keywordsFile = keywordsFile.getAbsolutePath();
            cfg.keywordsScore = boost;
            cfg.keywordsThreshold = thr;
            // 官方默认 1；原来用 2，关键词后必须再等更多空白帧才确认，
            // 在连续说话/播报中喊唤醒词时容易错过。改为 1 提升即时打断。
            cfg.numTrailingBlanks = 1;

            long tBuild = SystemClock.elapsedRealtime();
            builtK = new KeywordSpotter(cfg);
            long tDone = SystemClock.elapsedRealtime();
            builtS = builtK.createStream();
            Logs.i(TAG, "kws load timing: prepare=" + (tBuild - tPrep) + "ms engine="
                    + (tDone - tBuild) + "ms total=" + (tDone - tPrep) + "ms");
            ok = true;
        } catch (Throwable t) {
            why = describe(t);
            Logs.w(TAG, "local kws unavailable: " + why, t);
            releaseLocal(builtK, builtS);
            builtK = null;
            builtS = null;
        }

        OnlineStream oldS = null;
        KeywordSpotter oldK = null;
        boolean stale = false;
        boolean changed = false;
        synchronized (lock) {
            if (gen != generation) {
                stale = true;
            } else if (ok && builtK != null && builtS != null) {
                oldS = stream;
                oldK = spotter;
                stream = builtS;
                evidence.clear();
                spotter = builtK;
                loadedWordsInput = wordsInput;
                loadedThreshold = thr;
                loadedManualThr = manualThr;
                loadedBoost = boost;
                loadedSensitivity = sens;
                loadedLevel = level;
                threshold = thr;
                this.boost = boost;
                activeWords = join(built.labels);
                ready = true;
                reason = "";
                warnings = new ArrayList<String>(built.warnings);
                loadError = "";
                changed = true;
            } else {
                // 加载失败：旧引擎（若仍在正常工作）继续用，不把正在工作的唤醒也停掉；
                // 若旧引擎本身已因运行时异常停用，则保持停用并沿用原原因。
                if (spotter == null || stream == null) {
                    ready = false;
                    reason = why.length() == 0 ? "唤醒引擎未就绪" : why;
                    loadError = reason;
                    warnings = new ArrayList<String>();
                } else if (ready) {
                    reason = "";
                    loadError = why.length() == 0
                            ? "新唤醒词未生效，仍沿用原唤醒词"
                            : "新唤醒词未生效，仍沿用原唤醒词：" + why;
                    warnings = new ArrayList<String>();
                }
            }
        }
        if (stale) {
            // release() 已作废这次加载：释放刚建好的引擎，不碰共享状态
            releaseLocal(builtK, builtS);
            return;
        }
        if (changed) {
            releaseLocal(oldK, oldS);
            Logs.i(TAG, "kws ready: " + activeWords + " threshold=" + threshold
                    + thrNote + " boost=" + boost + " maxPaths=" + WakeWords.MAX_ACTIVE_PATHS);
        }
        report(ready, reason);
    }

    /** 释放引擎对象（先 stream 后 spotter）；空引用/重复释放都安全。 */
    private static void releaseLocal(KeywordSpotter k, OnlineStream s) {
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
        if (k != null) {
            try {
                k.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String join(List<String> labels) {
        StringBuilder sb = new StringBuilder();
        for (String s : labels) {
            if (sb.length() > 0) {
                sb.append('、');
            }
            sb.append(s);
        }
        return sb.toString();
    }

    /** 唤醒词输入：优先 wake.words 数组，空则用默认。 */
    public static String wordsInput(Context c) {
        JSONArray arr = Prefs.words(c);
        List<String> words = new ArrayList<String>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String w = arr.optString(i, "").trim();
                if (w.length() > 0) {
                    words.add(w);
                }
            }
        }
        if (words.isEmpty()) {
            return WakeWords.DEFAULT_WAKE_WORDS;
        }
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(w);
        }
        return sb.toString();
    }

    /** 读取当前 KWS tokens.txt 的合法 token 集合（校验自定义音素行/唤醒词用）。 */
    public static Set<String> tokens(Context c) {
        if (c == null) {
            return null;
        }
        try {
            File f = new File(new File(c.getFilesDir(), "kws"), FILE_TOKENS);
            if (f.isFile()) {
                return WakeWords.parseTokenSet(readFile(f));
            }
            InputStream in = c.getAssets().open(ASSET_DIR + "/" + FILE_TOKENS);
            try {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                return WakeWords.parseTokenSet(new String(bos.toByteArray(), "UTF-8"));
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** assets/models/kws → files/kws（首次或版本变更时拷贝）。 */
    private File prepareFiles(Context c) throws Exception {
        File dir = new File(c.getFilesDir(), "kws");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建目录：" + dir);
        }
        File marker = new File(dir, MARKER);
        String[] names = {FILE_ENCODER, FILE_DECODER, FILE_JOINER, FILE_TOKENS};
        boolean copied = marker.isFile() && MARKER_VALUE.equals(readFile(marker));
        if (copied) {
            for (String n : names) {
                File f = new File(dir, n);
                if (!f.isFile() || f.length() <= 0) {
                    copied = false;
                    break;
                }
            }
        }
        if (copied) {
            return dir;
        }
        for (String n : names) {
            File out = new File(dir, n);
            copyAsset(c, ASSET_DIR + "/" + n, out);
        }
        writeFile(marker, MARKER_VALUE);
        Logs.i(TAG, "kws model installed to " + dir);
        return dir;
    }

    private static void copyAsset(Context c, String asset, File out) throws Exception {
        InputStream in = null;
        FileOutputStream os = null;
        File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
        try {
            in = c.getAssets().open(asset);
            os = new FileOutputStream(tmp);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignored) {
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (out.isFile() && !out.delete()) {
            throw new IllegalStateException("无法覆盖 " + out.getName());
        }
        if (!tmp.renameTo(out)) {
            throw new IllegalStateException("无法重命名 " + out.getName());
        }
    }

    static String readFile(File f) throws Exception {
        if (!f.isFile()) {
            return "";
        }
        InputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[(int) Math.max(1, f.length())];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            return new String(buf, 0, off, "UTF-8");
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeFile(File f, String text) throws Exception {
        FileOutputStream os = new FileOutputStream(f);
        try {
            os.write((text == null ? "" : text).getBytes("UTF-8"));
            os.flush();
        } finally {
            try {
                os.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void setUnavailable(String why) {
        synchronized (lock) {
            ready = false;
            reason = why;
        }
        report(false, why);
    }

    /** 核心就绪后补发当前状态（提前并行加载时，首次 report 可能早于 CoreBridge.init）。 */
    public void publishStatus() {
        report(ready, reason);
    }

    /** 只把状态变化告诉核心（避免同一失败刷屏）。 */
    private void report(boolean isReady, String why) {
        if (!CoreBridge.get().isInited()) {
            // 核心还没初始化：这次状态不算已上报，等 initCore 完成后 publishStatus 补发
            reported = -1;
            return;
        }
        String r = why == null ? "" : why;
        if (reported == (isReady ? 1 : 0) && r.equals(lastReportedReason)) {
            return;
        }
        reported = isReady ? 1 : 0;
        lastReportedReason = r;
        try {
            JSONObject j = new JSONObject();
            j.put("cmd", "kws_ready");
            j.put("ready", isReady);
            j.put("reason", r);
            j.put("words", activeWords());
            CoreBridge.request(j.toString());
        } catch (Throwable t) {
            Logs.w(TAG, "report kws_ready failed", t);
            reported = -1;
        }
    }

    private volatile String lastReportedReason = "";

    private static String describe(Throwable t) {
        if (t instanceof UnsatisfiedLinkError || t instanceof ExceptionInInitializerError
                || t instanceof NoClassDefFoundError) {
            return "唤醒引擎不可用（sherpa-onnx 库加载失败）";
        }
        if (t instanceof OutOfMemoryError) {
            return "内存不足，无法加载唤醒引擎";
        }
        String m = t.getMessage();
        return "唤醒引擎加载失败" + (m == null || m.length() == 0 ? "" : "：" + m);
    }
}
