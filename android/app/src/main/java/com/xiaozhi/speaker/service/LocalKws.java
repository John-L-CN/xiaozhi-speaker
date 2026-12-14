package com.xiaozhi.speaker.service;

import android.content.Context;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import com.k2fsa.sherpa.onnx.SherpaNative;
import com.xiaozhi.speaker.core.CoreBridge;
import com.xiaozhi.speaker.data.Prefs;
import com.xiaozhi.speaker.util.Logs;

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
 * 端侧唤醒词引擎（sherpa-onnx KWS，zipformer wenetspeech 3.3M）。
 *
 * <p>定位：<b>不需要录制</b>的唤醒词。模型只吃关键词的音素序列，
 * 内置「小智小智 / 小智同学 / 你好小智」，
 * 自定义按 {@code x iǎo zh ì @小智} 的格式写拼音即可（{@link WakeWords}）。
 *
 * <p>线程模型：
 * <ul>
 *   <li>{@link #init(Context)} 起一条 {@code xz-kws-init} 线程把 assets 里的模型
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
    public static final String FILE_ENCODER = "encoder.int8.onnx";
    public static final String FILE_DECODER = "decoder.onnx";
    public static final String FILE_JOINER = "joiner.int8.onnx";
    public static final String FILE_TOKENS = "tokens.txt";
    private static final String FILE_KEYWORDS = "keywords.txt";
    private static final String MARKER = ".model_version";
    private static final String MARKER_VALUE = "kws-wenetspeech-3.3M-2024-01-01-v2";

    /** 命中后的冷却（与核心的 wake.cooldownMs 叠加，避免一连串重复命中）。 */
    private static final long HIT_COOLDOWN_MS = 1200;

    private static final LocalKws INSTANCE = new LocalKws();

    public static LocalKws get() {
        return INSTANCE;
    }

    private final Object lock = new Object();

    private volatile Context app;
    private volatile boolean loading;
    private volatile boolean loaded;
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
    private volatile long lastHitAtMs;
    private volatile int reported = -1;

    private final ArrayBlockingQueue<short[]> decodeQueue = new ArrayBlockingQueue<short[]>(25);
    private final Object workerLock = new Object();
    private Thread decodeWorker;

    /** 喂帧用的临时缓冲（采集线程固定 320 采样，避免每帧 new）。 */
    private volatile float[] scratch;
    /** 累计解码次数（诊断用）。 */
    private volatile int decodes;
    private volatile boolean paused;

    private LocalKws() {
    }

    public boolean isReady() {
        return ready && spotter != null && stream != null;
    }

    public String reason() {
        return reason == null ? "" : reason;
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
        app = ctx.getApplicationContext();
        synchronized (lock) {
            if (loading || loaded) {
                return;
            }
            loading = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                load();
            }
        }, "xz-kws-init");
        t.setDaemon(true);
        t.start();
    }

    /** 唤醒词 / 灵敏度改过：重载关键词（模型不重下）。 */
    public void reload(Context ctx) {
        Context c = ctx == null ? app : ctx.getApplicationContext();
        if (c == null) {
            return;
        }
        app = c;
        synchronized (lock) {
            loaded = false;
            loading = true;
            // 强制重建：唤醒词/门限改了，不能走「同模型直接复用」的快捷路径
            loadedWordsInput = "";
            loadedThreshold = -1f;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                load();
            }
        }, "xz-kws-reload");
        t.setDaemon(true);
        t.start();
    }

    public void release() {
        stopWorker();
        synchronized (lock) {
            loaded = false;
            loading = false;
            ready = false;
            reason = "尚未初始化";
        }
        OnlineStream s = stream;
        stream = null;
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
        KeywordSpotter k = spotter;
        spotter = null;
        if (k != null) {
            try {
                k.release();
            } catch (Throwable ignored) {
            }
        }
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
        KeywordSpotter k = spotter;
        OnlineStream s = stream;
        if (k == null || s == null) {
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
                s.acceptWaveform(buf, 16000);
                boolean rdy = k.isReady(s);
                while (rdy) {
                    decodes++;
                    k.decode(s);
                    KeywordSpotterResult r = k.getResult(s);
                    String hit = r == null || r.keyword == null ? "" : r.keyword.trim();
                    if (hit.length() > 0) {
                        Logs.i(TAG, "raw hit=" + hit);
                        k.reset(s);
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - lastHitAtMs >= HIT_COOLDOWN_MS) {
                            lastHitAtMs = now;
                            return hit;
                        }
                    }
                    // 解完一帧就重新看能不能继续解（isReady 会随内部特征窗口变化）
                    rdy = k.isReady(s);
                }
            }
        } catch (Throwable t) {
            Logs.w(TAG, "kws feed failed", t);
            setUnavailable("唤醒引擎运行时异常：" + t.getClass().getSimpleName());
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
            decodeQueue.poll();
            decodeQueue.offer(copy);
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
                    while (true) {
                        try {
                            short[] pcm = decodeQueue.take();
                            if (!ready || paused) {
                                continue;
                            }
                            String hit = feed(pcm, pcm.length);
                            if (hit != null) {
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

    private void load() {
        boolean ok = false;
        String why = "";
        String thrNote = "";
        try {
            Context c = app;
            if (c == null) {
                throw new IllegalStateException("没有 Context");
            }
            if (!SherpaNative.load()) {
                throw new IllegalStateException(SherpaNative.lastError());
            }
            File dir = prepareFiles(c);
            String tokensTxt = readFile(new File(dir, FILE_TOKENS));
            Set<String> tokens = WakeWords.parseTokenSet(tokensTxt);

            float sens = Prefs.getFloat(c, "wake.sensitivity", 0.62f);
            // 门限优先级：用户手调 wake.kwsThreshold（>0）直接用；为 0 时才按灵敏度自动换算。
            float manualThr = WakeWords.clampKwsThreshold(
                    Prefs.getFloat(c, "wake.kwsThreshold", WakeWords.DEFAULT_KWS_THRESHOLD));
            float thr = manualThr > 0f ? manualThr : WakeWords.thresholdFloat(sens);
            float boost = WakeWords.clampKwsBoost(
                    Prefs.getFloat(c, "wake.kwsScore", WakeWords.DEFAULT_KWS_BOOST));
            thrNote = manualThr > 0f ? "(手调)" : "(灵敏度 " + sens + ")";
            String wordsInput = wordsInput(c);
            WakeWords.Built built = WakeWords.build(wordsInput, tokens, manualThr, boost);
            for (String w : built.warnings) {
                Logs.i(TAG, w);
            }

            boolean sameModel = spotter != null && stream != null;
            if (sameModel && wordsInput.equals(loadedWordsInput)
                    && Math.abs(thr - loadedThreshold) < 1e-4f
                    && Math.abs(boost - loadedBoost) < 1e-4f) {
                ok = true;
            } else {
                release();
                File keywordsFile = new File(dir, FILE_KEYWORDS);
                writeFile(keywordsFile, built.keywordsText);

                OnlineModelConfig mc = new OnlineModelConfig();
                mc.transducer = new OnlineTransducerModelConfig(
                        new File(dir, FILE_ENCODER).getAbsolutePath(),
                        new File(dir, FILE_DECODER).getAbsolutePath(),
                        new File(dir, FILE_JOINER).getAbsolutePath());
                mc.tokens = new File(dir, FILE_TOKENS).getAbsolutePath();
                mc.numThreads = Runtime.getRuntime().availableProcessors() >= 4 ? 2 : 1;
                mc.provider = "cpu";
                mc.modelType = "zipformer2";
                mc.debug = false;

                KeywordSpotterConfig cfg = new KeywordSpotterConfig();
                cfg.featConfig = new FeatureConfig(16000, 80);
                cfg.modelConfig = mc;
                cfg.maxActivePaths = 4;
                cfg.keywordsFile = keywordsFile.getAbsolutePath();
                cfg.keywordsScore = boost;
                cfg.keywordsThreshold = thr;
                cfg.numTrailingBlanks = 2;

                KeywordSpotter k = new KeywordSpotter(cfg);
                OnlineStream s = k.createStream();
                spotter = k;
                stream = s;
                loadedWordsInput = wordsInput;
                loadedThreshold = thr;
                loadedManualThr = manualThr;
                loadedBoost = boost;
                loadedSensitivity = sens;
                threshold = thr;
                this.boost = boost;
                activeWords = join(built.labels);
                ok = true;
            }
        } catch (Throwable t) {
            why = describe(t);
            Logs.w(TAG, "local kws unavailable: " + why, t);
        }

        synchronized (lock) {
            loading = false;
            loaded = true;
            if (ok) {
                ready = true;
                reason = "";
                Logs.i(TAG, "kws ready: " + activeWords + " threshold=" + threshold
                        + thrNote + " boost=" + boost);
            } else {
                ready = false;
                if (spotter == null) {
                    release();
                }
                reason = why.length() == 0 ? "唤醒引擎未就绪" : why;
            }
        }
        report(ready, reason);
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

    /** 只把状态变化告诉核心（避免同一失败刷屏）。 */
    private void report(boolean isReady, String why) {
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
