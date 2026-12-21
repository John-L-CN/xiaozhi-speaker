package com.xiaozhi.speaker.service;

import android.content.Context;
import android.os.Build;

import com.whl.quickjs.android.QuickJSLoader;
import com.whl.quickjs.wrapper.JSObject;
import com.whl.quickjs.wrapper.QuickJSContext;

import com.xiaozhi.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 洛雪（LX Music）自定义源 `.js` 脚本的内置执行引擎。
 *
 * <p>许多现代洛雪自定义源（含压缩/混淆/多子源聚合脚本）会在运行时通过
 * {@code globalThis.lx.on(EVENT_NAMES.request, ...)} 注册请求处理器，
 * 并借助 {@code lx.request(...)} / {@code lx.utils.buffer} 动态签名或并发探测子源。
 * 本类使用内置的 QuickJS 原生引擎（无 WebView/Chromium），注入完整的
 * {@code globalThis.lx} 运行时与 Java HTTP/加密桥接；Promise job 由 QuickJS wrapper
 * 在每次 evaluate/call 后执行，所有 JS 调用固定串行在单线程执行器上。
 */
public final class LxScriptEngine {

    private static final String TAG = "XZSxScript";
    private static final int MAX_SCRIPT_BYTES = 2 * 1024 * 1024;
    /**
     * 单次 HTTP 响应体上限（256KB）：聚合 JSON 与文本接口绰绰有余，
     * 即使 20 路并发峰值也仅约 5MB，避免低内存机被 LMK 杀掉。
     */
    private static final int MAX_HTTP_BODY_BYTES = 256 * 1024;
    /** 音频探活（Range: bytes=0-x 或 audio/* 流）只读取最多 4KB，防止 CDN 忽略 Range 时倒灌整首音乐。 */
    private static final int MAX_PROBE_BODY_BYTES = 4096;
    private static final int MAX_ZLIB_BYTES = 2 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 6;
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    private static final char[] B64_ALPHA =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] B64_REV = new int[256];
    static {
        Arrays.fill(B64_REV, -1);
        for (int i = 0; i < B64_ALPHA.length; i++) {
            B64_REV[B64_ALPHA[i]] = i;
        }
    }

    private static volatile LxScriptEngine instance;

    public static LxScriptEngine get(Context ctx) {
        LxScriptEngine cur = instance;
        if (cur != null) {
            return cur;
        }
        synchronized (LxScriptEngine.class) {
            if (instance == null) {
                instance = new LxScriptEngine(ctx.getApplicationContext());
            }
            return instance;
        }
    }

    private final Context appCtx;
    /** QuickJS 不是线程安全的：所有 evaluate / callback 都限定在这一条单线程执行器上。 */
    private final ExecutorService jsExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xz-quickjs");
            t.setDaemon(true);
            return t;
        }
    });
    private final ScheduledExecutorService timerPool = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xz-quickjs-timer");
            t.setDaemon(true);
            return t;
        }
    });
    private final ConcurrentHashMap<Integer, ScheduledFuture<?>> timers = new ConcurrentHashMap<>();
    private QuickJSContext qjs;
    private JSObject qjsGlobal;
    private volatile boolean qjsReady;
    /**
     * 子源并发请求线程池（最多 20 并发、闲置 30s 自动回收）。
     * 现代聚合 JS 音源会一次并发探测 10~25 个子源，过小的线程池会导致慢子源把快速子源饿死在队列里。
     */
    private final ExecutorService netPool = createNetPool();
    private final AtomicInteger resolveSeq = new AtomicInteger(0);
    private final ConcurrentHashMap<String, PendingResolve> pendingResolves = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, HttpControl> activeHttp = new ConcurrentHashMap<>();

    private static ExecutorService createNetPool() {
        ThreadPoolExecutor ex = new ThreadPoolExecutor(
                20, 20, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
        ex.allowCoreThreadTimeOut(true);
        return ex;
    }

    private static volatile SSLSocketFactory LEGACY_SSL_FACTORY;

    private static SSLSocketFactory getLegacySslSocketFactory() {
        SSLSocketFactory sf = LEGACY_SSL_FACTORY;
        if (sf != null) {
            return sf;
        }
        synchronized (LxScriptEngine.class) {
            if (LEGACY_SSL_FACTORY != null) {
                return LEGACY_SSL_FACTORY;
            }
            try {
                TrustManager[] trustAll = new TrustManager[] {
                        new X509TrustManager() {
                            @Override
                            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                            }

                            @Override
                            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                            }

                            @Override
                            public X509Certificate[] getAcceptedIssuers() {
                                return new X509Certificate[0];
                            }
                        }
                };
                SSLContext sc = SSLContext.getInstance("TLS");
                sc.init(null, trustAll, new SecureRandom());
                LEGACY_SSL_FACTORY = sc.getSocketFactory();
            } catch (Throwable t) {
                Logs.w(TAG, "legacy SSLContext init failed", t);
            }
            return LEGACY_SSL_FACTORY;
        }
    }

    private static final class HttpControl {
        final String resolveKey;
        volatile boolean cancelled;
        volatile HttpURLConnection conn;

        HttpControl(String resolveKey) {
            this.resolveKey = resolveKey == null ? "" : resolveKey;
        }

        void cancel() {
            cancelled = true;
            HttpURLConnection c = conn;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private final Object initLock = new Object();

    private static final class PendingResolve {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>();
    }

    private LxScriptEngine(Context appCtx) {
        this.appCtx = appCtx;
    }

    /**
     * 同步执行指定 `.js` 自定义源脚本解析播放直链（供 Rust JNI 后台线程调用）。
     *
     * @return JSON 字符串：{@code {"ok":true,"url":"..."}} 或 {@code {"ok":false,"msg":"..."}}
     */
    public String resolveSync(
            String scriptFile,
            String source,
            String trackJson,
            String quality,
            int timeoutMs) {
        if (Thread.currentThread().getName().equals("xz-quickjs")) {
            return errorJson("不可在 QuickJS 线程同步调用 JS 音源");
        }
        if (!isSafeScriptName(scriptFile)) {
            return errorJson("非法 JS 音源文件名");
        }
        int clampedTimeout = Math.max(2000, Math.min(timeoutMs, 45000));

        File script = new File(new File(appCtx.getFilesDir(), "music_scripts"), scriptFile.trim());
        if (!script.isFile() || script.length() <= 0 || script.length() > MAX_SCRIPT_BYTES) {
            return errorJson("未找到有效的本地 JS 音源脚本：" + scriptFile);
        }

        byte[] codeBytes;
        try {
            codeBytes = readFileBytes(script);
        } catch (Throwable t) {
            return errorJson("读取 JS 音源脚本失败：" + t.getMessage());
        }
        try {
            ensureQuickJs(Math.min(clampedTimeout, 8000));
        } catch (Throwable t) {
            return errorJson("QuickJS 引擎初始化失败：" + t.getMessage());
        }

        final String reqKey = String.valueOf(resolveSeq.incrementAndGet());
        final PendingResolve pending = new PendingResolve();
        pendingResolves.put(reqKey, pending);

        try {
            String version = "quickjs:" + script.length() + ":" + script.lastModified();
            String codeStr = new String(codeBytes, StandardCharsets.UTF_8);
            Map<String, String> meta = parseScriptMeta(codeStr);

            JSONObject payload = new JSONObject();
            payload.put("reqKey", reqKey);
            payload.put("scriptKey", scriptFile.trim());
            payload.put("version", version);
            // QuickJS 直接吃 UTF-8 字符串，避免在 JS 里逐字节 base64/TextDecoder 解码大脚本（低端机可达几十秒）。
            payload.put("code", codeStr);
            payload.put("meta", new JSONObject(meta));
            payload.put("source", source == null ? "" : source.trim().toLowerCase(Locale.ROOT));
            payload.put("trackJson", (trackJson == null || trackJson.isEmpty()) ? "{}" : trackJson);
            payload.put("quality", (quality == null || quality.isEmpty()) ? "320k" : quality);
            payload.put("timeoutMs", clampedTimeout);

            final String jsCall = "window.__xzHost&&window.__xzHost.resolve(JSON.parse("
                    + JSONObject.quote(payload.toString()) + "));";

            postJs(() -> {
                QuickJSContext ctx = qjs;
                if (ctx == null) {
                    finishResolve(reqKey, errorJson("JS 引擎已释放"));
                    return;
                }
                try {
                    ctx.evaluate(jsCall, "lx-resolve");
                } catch (Throwable t) {
                    finishResolve(reqKey, errorJson("调用 JS 音源异常：" + t.getMessage()));
                }
            });

            if (!pending.latch.await(clampedTimeout + 1500L, TimeUnit.MILLISECONDS)) {
                return errorJson("JS 音源脚本解析超时");
            }
            String out = pending.result.get();
            return (out == null || out.isEmpty()) ? errorJson("JS 音源未返回有效结果") : out;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return errorJson("JS 音源解析被中断");
        } catch (Throwable t) {
            return errorJson("调用 JS 音源异常：" + t.getMessage());
        } finally {
            pendingResolves.remove(reqKey);
            cancelHttpForResolve(reqKey);
        }
    }

    private void cancelHttpForResolve(String reqKey) {
        if (reqKey == null || reqKey.isEmpty()) {
            return;
        }
        for (HttpControl ctrl : activeHttp.values()) {
            if (reqKey.equals(ctrl.resolveKey)) {
                ctrl.cancel();
            }
        }
    }

    static boolean isSafeScriptName(String name) {
        if (name == null) {
            return false;
        }
        String s = name.trim();
        return !s.isEmpty()
                && s.endsWith(".js")
                && !s.contains("/")
                && !s.contains("\\")
                && !s.contains("..");
    }

    static String errorJson(String msg) {
        try {
            return new JSONObject()
                    .put("ok", false)
                    .put("msg", msg == null ? "JS 音源解析失败" : msg)
                    .toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"msg\":\"JS 音源解析失败\"}";
        }
    }

    static String computeRedirectUrl(String currentUrl, String location) throws Exception {
        return new URL(new URL(currentUrl), location).toString();
    }

    static String joinHeaderValues(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        if (values.size() == 1) {
            return values.get(0);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(values.get(i));
        }
        return sb.toString();
    }

    private void finishResolve(String reqKey, String json) {
        PendingResolve p = pendingResolves.remove(reqKey);
        cancelHttpForResolve(reqKey);
        if (p != null) {
            p.result.compareAndSet(null, json);
            p.latch.countDown();
        }
    }

    /**
     * QuickJS 运行时初始化（必须在 jsExecutor 线程上执行）。
     * 只创建原生上下文与 LX 宿主，不再创建 WebView / Chromium。
     */
    private void initQuickJsOnThread() {
        if (qjsReady && qjs != null) {
            return;
        }
        try {
            QuickJSLoader.init();
            QuickJSContext ctx = QuickJSContext.create();
            ctx.setMemoryLimit(64 * 1024 * 1024);
            ctx.setMaxStackSize(512 * 1024);
            ctx.setConsole(new QuickJSContext.Console() {
                @Override
                public void log(String info) {
                    Logs.i(TAG, "js log: " + info);
                }

                @Override
                public void info(String info) {
                    Logs.i(TAG, "js info: " + info);
                }

                @Override
                public void warn(String info) {
                    Logs.w(TAG, "js warn: " + info);
                }

                @Override
                public void error(String info) {
                    Logs.w(TAG, "js error: " + info);
                }
            });
            qjs = ctx;
            qjsGlobal = ctx.getGlobalObject();
            registerQuickJsBridge();
            ctx.evaluate(QUICKJS_BOOTSTRAP, "lx-bootstrap");
            ctx.evaluate(HOST_POLYFILLS, "lx-polyfills");
            ctx.evaluate(HOST_JS, "lx-host");
            qjsReady = true;
            Logs.i(TAG, "QuickJS LX engine ready");
        } catch (Throwable t) {
            try {
                if (qjs != null) {
                    qjs.destroy();
                }
            } catch (Throwable ignored) {
            }
            qjs = null;
            qjsGlobal = null;
            qjsReady = false;
            Logs.e(TAG, "init QuickJS failed", t);
            throw t;
        }
    }

    /** 同步等待 QuickJS 初始化（供 Rust JNI 后台线程调用）。 */
    private void ensureQuickJs(int waitMs) throws Exception {
        if (qjsReady && qjs != null) {
            return;
        }
        synchronized (initLock) {
            if (qjsReady && qjs != null) {
                return;
            }
            Future<?> f = jsExecutor.submit(new Runnable() {
                @Override
                public void run() {
                    initQuickJsOnThread();
                }
            });
            try {
                f.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable c = e.getCause() == null ? e : e.getCause();
                throw new Exception(c.getMessage() == null ? c.toString() : c.getMessage());
            } catch (java.util.concurrent.TimeoutException e) {
                f.cancel(true);
                throw new Exception("init timeout");
            }
        }
    }

    /** 空闲时预热：提前创建 QuickJS 上下文与 LX 宿主，首次点歌无需等待初始化。 */
    public void prewarm() {
        if (qjsReady && qjs != null) {
            return;
        }
        postJs(new Runnable() {
            @Override
            public void run() {
                try {
                    initQuickJsOnThread();
                } catch (Throwable t) {
                    Logs.w(TAG, "prewarm QuickJS failed", t);
                }
            }
        });
    }

    private void postJs(final Runnable r) {
        if (jsExecutor.isShutdown()) {
            return;
        }
        jsExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    r.run();
                } catch (Throwable t) {
                    Logs.w(TAG, "quickjs task failed", t);
                }
            }
        });
    }

    private void registerQuickJsBridge() {
        JSObject nativeObj = qjs.createNewJSObject();
        nativeObj.setProperty("onHostReady", args -> null);
        nativeObj.setProperty("cacheCompiledScript", args -> null);
        nativeObj.setProperty("logTiming", args -> {
            String msg = jsArg(args, 0);
            if (msg.length() > 0) {
                Logs.i(TAG, msg);
            }
            return null;
        });
        nativeObj.setProperty("onResolveResult", args -> {
            finishResolve(jsArg(args, 0), jsArg(args, 1));
            return null;
        });
        nativeObj.setProperty("cancelHttp", args -> {
            String reqId = jsArg(args, 0);
            if (reqId.length() > 0) {
                HttpControl ctrl = activeHttp.get(reqId);
                if (ctrl != null) {
                    ctrl.cancel();
                }
            }
            return null;
        });
        nativeObj.setProperty("httpRequest", args -> {
            startHttpRequest(jsArg(args, 0), jsArg(args, 1));
            return null;
        });
        nativeObj.setProperty("cryptoMd5B64", args -> {
            try {
                byte[] bytes = b64Decode(jsArg(args, 0));
                return bytesToHex(MessageDigest.getInstance("MD5").digest(bytes));
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        });
        nativeObj.setProperty("cryptoRandomBytesB64", args -> {
            try {
                return LxScriptEngine.cryptoRandomBytesB64(jsInt(args, 0));
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        });
        nativeObj.setProperty("cryptoAesEncryptB64", args -> {
            try {
                return LxScriptEngine.cryptoAesEncryptB64(
                        jsArg(args, 0), jsArg(args, 1), jsArg(args, 2), jsArg(args, 3));
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        });
        nativeObj.setProperty("cryptoRsaEncryptB64", args -> {
            try {
                return LxScriptEngine.cryptoRsaEncryptB64(jsArg(args, 0), jsArg(args, 1));
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        });
        nativeObj.setProperty("zlibInflateB64", args -> {
            try {
                return LxScriptEngine.zlibInflateB64(jsArg(args, 0));
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        });
        nativeObj.setProperty("zlibDeflateB64", args -> {
            try {
                return LxScriptEngine.zlibDeflateB64(jsArg(args, 0));
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        });
        nativeObj.setProperty("setTimer", args -> {
            scheduleTimer(jsInt(args, 0), jsLong(args, 1));
            return null;
        });
        nativeObj.setProperty("clearTimer", args -> {
            cancelTimer(jsInt(args, 0));
            return null;
        });
        qjsGlobal.setProperty("_xzNative", nativeObj);
    }

    private static String jsArg(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) {
            return "";
        }
        Object v = args[idx];
        if (v instanceof Double) {
            double d = (Double) v;
            if (d == Math.rint(d) && !Double.isInfinite(d)) {
                return String.valueOf((long) d);
            }
        }
        return String.valueOf(v);
    }

    private static int jsInt(Object[] args, int idx) {
        try {
            return (int) Double.parseDouble(jsArg(args, idx));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static long jsLong(Object[] args, int idx) {
        try {
            return (long) Double.parseDouble(jsArg(args, idx));
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private void scheduleTimer(final int id, long ms) {
        cancelTimer(id);
        long delay = Math.max(0L, Math.min(ms, 60000L));
        ScheduledFuture<?> future = timerPool.schedule(new Runnable() {
            @Override
            public void run() {
                timers.remove(id);
                postJs(new Runnable() {
                    @Override
                    public void run() {
                        QuickJSContext ctx = qjs;
                        if (ctx == null) {
                            return;
                        }
                        try {
                            ctx.evaluate("window.__xzTimerFire&&window.__xzTimerFire(" + id + ")", "lx-timer");
                        } catch (Throwable t) {
                            Logs.w(TAG, "js timer failed", t);
                        }
                    }
                });
            }
        }, delay, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> old = timers.put(id, future);
        if (old != null) {
            old.cancel(false);
        }
    }

    private void cancelTimer(int id) {
        ScheduledFuture<?> f = timers.remove(id);
        if (f != null) {
            f.cancel(false);
        }
    }

    /** 启动一次 JS 发起的 HTTP 请求；完成后 post 回 QuickJS 线程回调 __xzHttpDone。 */
    private void startHttpRequest(final String reqId, final String reqJson) {
        String resolveKey = "";
        try {
            resolveKey = new JSONObject(reqJson).optString("resolveKey", "");
        } catch (Throwable ignored) {
        }
        final HttpControl ctrl = new HttpControl(resolveKey);
        activeHttp.put(reqId, ctrl);
        netPool.execute(() -> {
            String resp;
            try {
                resp = executeHttp(reqId, reqJson, ctrl);
            } finally {
                activeHttp.remove(reqId);
            }
            if (ctrl.cancelled) {
                return;
            }
            final String call = "window.__xzHttpDone&&window.__xzHttpDone(JSON.parse("
                    + JSONObject.quote(resp) + "));";
            postJs(new Runnable() {
                @Override
                public void run() {
                    QuickJSContext ctx = qjs;
                    if (ctx == null) {
                        return;
                    }
                    try {
                        ctx.evaluate(call, "lx-http");
                    } catch (Throwable t) {
                        Logs.w(TAG, "js http callback failed", t);
                    }
                }
            });
        });
    }

    private static byte[] readFileBytes(File f) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length(), MAX_SCRIPT_BYTES));
        byte[] buf = new byte[8192];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > MAX_SCRIPT_BYTES) {
                    throw new IllegalStateException("脚本大小超过上限");
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    /**
     * QuickJS 没有 WebView 浏览器垫片，这里补齐 LX 脚本常用全局对象。
     * QuickJS 原生支持 Promise / async / ?. / ??，不再需要 Babel 转译。
     */
    private static final String QUICKJS_BOOTSTRAP = "(function(){\n"
            + "  var g = globalThis;\n"
            + "  g.window = g; g.self = g; g.global = g;\n"
            + "  var __b64c = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';\n"
            + "  if (typeof g.btoa !== 'function') {\n"
            + "    g.btoa = function(str) {\n"
            + "      var s = String(str), out = '';\n"
            + "      for (var i = 0; i < s.length; i += 3) {\n"
            + "        var a = s.charCodeAt(i) & 255;\n"
            + "        var hb = i + 1 < s.length, hc = i + 2 < s.length;\n"
            + "        var b = hb ? (s.charCodeAt(i + 1) & 255) : 0;\n"
            + "        var c = hc ? (s.charCodeAt(i + 2) & 255) : 0;\n"
            + "        var n = (a << 16) | (b << 8) | c;\n"
            + "        out += __b64c[(n >> 18) & 63] + __b64c[(n >> 12) & 63]\n"
            + "             + (hb ? __b64c[(n >> 6) & 63] : '=') + (hc ? __b64c[n & 63] : '=');\n"
            + "      }\n"
            + "      return out;\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof g.atob !== 'function') {\n"
            + "    g.atob = function(str) {\n"
            + "      var s = String(str).replace(/[^A-Za-z0-9+/=]/g, ''), out = '';\n"
            + "      for (var i = 0; i < s.length; i += 4) {\n"
            + "        var a = __b64c.indexOf(s.charAt(i)), b = __b64c.indexOf(s.charAt(i + 1));\n"
            + "        var cc = s.charAt(i + 2), cd = s.charAt(i + 3);\n"
            + "        var c = cc === '=' ? -1 : __b64c.indexOf(cc);\n"
            + "        var d = cd === '=' ? -1 : __b64c.indexOf(cd);\n"
            + "        var n = (a << 18) | (b << 12) | ((c < 0 ? 0 : c) << 6) | (d < 0 ? 0 : d);\n"
            + "        out += String.fromCharCode((n >> 16) & 255);\n"
            + "        if (c >= 0) out += String.fromCharCode((n >> 8) & 255);\n"
            + "        if (d >= 0) out += String.fromCharCode(n & 255);\n"
            + "      }\n"
            + "      return out;\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof g.TextEncoder === 'undefined') {\n"
            + "    g.TextEncoder = function() {};\n"
            + "    g.TextEncoder.prototype.encode = function(str) {\n"
            + "      var enc = encodeURIComponent(String(str)), out = [];\n"
            + "      for (var i = 0; i < enc.length; i++) {\n"
            + "        if (enc.charAt(i) === '%') { out.push(parseInt(enc.substr(i + 1, 2), 16)); i += 2; }\n"
            + "        else out.push(enc.charCodeAt(i));\n"
            + "      }\n"
            + "      return new Uint8Array(out);\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof g.TextDecoder === 'undefined') {\n"
            + "    g.TextDecoder = function() {};\n"
            + "    g.TextDecoder.prototype.decode = function(u) {\n"
            + "      var s = '';\n"
            + "      for (var i = 0; i < u.length; i++) {\n"
            + "        var b = u[i] & 255;\n"
            + "        s += '%' + (b < 16 ? '0' : '') + b.toString(16);\n"
            + "      }\n"
            + "      try { return decodeURIComponent(s); } catch (_) { return ''; }\n"
            + "    };\n"
            + "  }\n"
            + "  var __xzTimers = Object.create(null), __xzTimerSeq = 0;\n"
            + "  g.setTimeout = function(fn, ms) {\n"
            + "    var id = ++__xzTimerSeq; __xzTimers[id] = fn;\n"
            + "    try { _xzNative.setTimer(id, Number(ms) || 0); } catch (_) {}\n"
            + "    return id;\n"
            + "  };\n"
            + "  g.clearTimeout = function(id) {\n"
            + "    delete __xzTimers[id];\n"
            + "    try { _xzNative.clearTimer(Number(id) || 0); } catch (_) {}\n"
            + "  };\n"
            + "  g.__xzTimerFire = function(id) {\n"
            + "    var fn = __xzTimers[id]; delete __xzTimers[id];\n"
            + "    if (typeof fn === 'function') fn();\n"
            + "  };\n"
            + "})();\n";

    private String executeHttp(String reqId, String reqJson, HttpControl ctrl) {
        try {
            if (ctrl != null && ctrl.cancelled) {
                return httpErrorJson(reqId, "请求已取消");
            }
            JSONObject req = new JSONObject(reqJson);
            String curUrl = req.optString("url", "").trim();
            if (!curUrl.startsWith("http://") && !curUrl.startsWith("https://")) {
                return httpErrorJson(reqId, "不支持的请求地址: " + curUrl);
            }
            String method = req.optString("method", "GET").toUpperCase(Locale.ROOT);
            int timeoutMs = Math.max(1500, Math.min(req.optInt("timeout", 12000), 30000));
            boolean wantBinary = req.optBoolean("binary", false);
            JSONObject reqHeaders = req.optJSONObject("headers");

            boolean smallRangeReq = false;
            if (reqHeaders != null) {
                Iterator<String> rk = reqHeaders.keys();
                while (rk.hasNext()) {
                    String k = rk.next();
                    if ("range".equalsIgnoreCase(k)) {
                        smallRangeReq = isSmallProbeRange(reqHeaders.optString(k, ""));
                        break;
                    }
                }
            }

            byte[] bodyBytes = null;
            String defaultContentType = null;
            if (req.optBoolean("bodyIsBase64", false)) {
                String b64 = req.optString("body", "");
                if (!b64.isEmpty()) {
                    bodyBytes = b64Decode(b64);
                }
            } else if (!req.isNull("form")) {
                Object formObj = req.opt("form");
                if (formObj instanceof JSONObject) {
                    bodyBytes = encodeForm((JSONObject) formObj).getBytes(StandardCharsets.UTF_8);
                } else {
                    bodyBytes = String.valueOf(formObj).getBytes(StandardCharsets.UTF_8);
                }
                defaultContentType = "application/x-www-form-urlencoded; charset=UTF-8";
            } else if (!req.isNull("body")) {
                Object bObj = req.opt("body");
                if (bObj instanceof JSONObject || bObj instanceof JSONArray) {
                    bodyBytes = bObj.toString().getBytes(StandardCharsets.UTF_8);
                    defaultContentType = "application/json; charset=UTF-8";
                } else {
                    bodyBytes = String.valueOf(bObj).getBytes(StandardCharsets.UTF_8);
                }
            }

            Map<String, String> sessionCookies = new LinkedHashMap<>();
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (ctrl != null && ctrl.cancelled) {
                    return httpErrorJson(reqId, "请求已取消");
                }
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(curUrl).openConnection();
                    if (conn instanceof HttpsURLConnection && Build.VERSION.SDK_INT < 28) {
                        // Android 7/8 系统根证书库缺少 ISRG Root X1 / ZeroSSL，第三方音乐源 HTTPS 常报 Trust anchor not found
                        SSLSocketFactory sf = getLegacySslSocketFactory();
                        if (sf != null) {
                            ((HttpsURLConnection) conn).setSSLSocketFactory(sf);
                        }
                    }
                    if (ctrl != null) {
                        ctrl.conn = conn;
                        if (ctrl.cancelled) {
                            return httpErrorJson(reqId, "请求已取消");
                        }
                    }
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(Math.min(timeoutMs, 6000));
                    conn.setReadTimeout(timeoutMs);
                    conn.setRequestMethod(method);
                    conn.setUseCaches(false);

                    boolean hasUa = false;
                    boolean hasCt = false;
                    String callerCookie = "";
                    if (reqHeaders != null) {
                        Iterator<String> keys = reqHeaders.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            String low = k.toLowerCase(Locale.ROOT);
                            if ("content-length".equals(low) || "host".equals(low)) {
                                continue;
                            }
                            if ("accept-encoding".equals(low)) {
                                // 仅保留 gzip/identity，避免服务端下发 br/zstd 无法解压
                                conn.setRequestProperty(k, "gzip, identity");
                                continue;
                            }
                            String val = reqHeaders.optString(k, "");
                            if ("cookie".equals(low)) {
                                callerCookie = val;
                                continue;
                            }
                            if ("user-agent".equals(low)) {
                                hasUa = true;
                            }
                            if ("content-type".equals(low)) {
                                hasCt = true;
                            }
                            if (!val.isEmpty()) {
                                conn.setRequestProperty(k, val);
                            }
                        }
                    }
                    String mergedCookie = mergeCookieHeader(callerCookie, sessionCookies);
                    if (!mergedCookie.isEmpty()) {
                        conn.setRequestProperty("Cookie", mergedCookie);
                    }
                    if (!hasUa) {
                        conn.setRequestProperty("User-Agent", DEFAULT_UA);
                    }
                    if (!hasCt && defaultContentType != null && bodyBytes != null) {
                        conn.setRequestProperty("Content-Type", defaultContentType);
                    }
                    conn.setRequestProperty("Accept-Encoding", "gzip, identity");

                    if (!"GET".equals(method) && !"HEAD".equals(method)) {
                        if (bodyBytes != null) {
                            conn.setDoOutput(true);
                            conn.setFixedLengthStreamingMode(bodyBytes.length);
                            try (OutputStream os = conn.getOutputStream()) {
                                os.write(bodyBytes);
                            }
                        } else if ("POST".equals(method) || "PUT".equals(method)) {
                            conn.setDoOutput(true);
                            conn.setFixedLengthStreamingMode(0);
                        }
                    }

                    int status = conn.getResponseCode();
                    String statusMsg = conn.getResponseMessage();
                    Map<String, List<String>> hdrMap = conn.getHeaderFields();
                    collectSetCookies(hdrMap, sessionCookies);

                    String location = conn.getHeaderField("Location");
                    if ((status == 301 || status == 302 || status == 303 || status == 307 || status == 308)
                            && location != null && !location.trim().isEmpty()) {
                        String nextUrl = computeRedirectUrl(curUrl, location.trim());
                        if (status == 303 || ((status == 301 || status == 302)
                                && ("POST".equals(method) || "PUT".equals(method)))) {
                            method = "GET";
                            bodyBytes = null;
                        }
                        curUrl = nextUrl;
                        continue;
                    }

                    JSONObject respHeaders = new JSONObject();
                    if (hdrMap != null) {
                        for (Map.Entry<String, List<String>> entry : hdrMap.entrySet()) {
                            if (entry.getKey() == null) {
                                continue;
                            }
                            respHeaders.put(
                                    entry.getKey().toLowerCase(Locale.ROOT),
                                    joinHeaderValues(entry.getValue()));
                        }
                    }

                    String ctype = respHeaders.optString("content-type", "").toLowerCase(Locale.ROOT);
                    int bodyCap = (smallRangeReq || ctype.startsWith("audio/") || ctype.startsWith("video/"))
                            ? MAX_PROBE_BODY_BYTES : MAX_HTTP_BODY_BYTES;

                    InputStream rawStream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    byte[] rawBytes = new byte[0];
                    if (rawStream != null) {
                        rawBytes = readLimited(rawStream, bodyCap);
                        if (rawBytes.length >= 2 && rawBytes[0] == 0x1f && rawBytes[1] == (byte) 0x8b) {
                            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(rawBytes))) {
                                rawBytes = readLimited(gz, bodyCap);
                            } catch (Throwable gzErr) {
                                Logs.w(TAG, "gzip decode fallback: " + gzErr.getMessage());
                            }
                        }
                    }

                    JSONObject out = new JSONObject();
                    out.put("reqId", reqId);
                    out.put("err", JSONObject.NULL);
                    out.put("statusCode", status);
                    out.put("statusMessage", statusMsg == null ? "" : statusMsg);
                    out.put("url", curUrl);
                    out.put("headers", respHeaders);
                    if (wantBinary) {
                        out.put("binary", true);
                        out.put("rawBodyBase64", b64Encode(rawBytes));
                        out.put("rawBody", "");
                    } else {
                        out.put("rawBody", new String(rawBytes, StandardCharsets.UTF_8));
                    }
                    return out.toString();
                } finally {
                    if (ctrl != null) {
                        ctrl.conn = null;
                    }
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            }
            return httpErrorJson(reqId, "重定向次数过多");
        } catch (Throwable t) {
            return httpErrorJson(reqId, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static boolean isSmallProbeRange(String rangeHeader) {
        if (rangeHeader == null) {
            return false;
        }
        String r = rangeHeader.trim().toLowerCase(Locale.ROOT);
        if (!r.startsWith("bytes=0-")) {
            return false;
        }
        String end = r.substring(8).trim();
        int comma = end.indexOf(',');
        if (comma >= 0) {
            end = end.substring(0, comma).trim();
        }
        if (end.isEmpty()) {
            return false;
        }
        try {
            return Long.parseLong(end) <= 1024L;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static void collectSetCookies(Map<String, List<String>> hdrMap, Map<String, String> jar) {
        if (hdrMap == null || jar == null) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : hdrMap.entrySet()) {
            if (entry.getKey() == null || !"set-cookie".equalsIgnoreCase(entry.getKey())) {
                continue;
            }
            List<String> vals = entry.getValue();
            if (vals == null) {
                continue;
            }
            for (String raw : vals) {
                if (raw == null) {
                    continue;
                }
                int semi = raw.indexOf(';');
                String nv = (semi >= 0 ? raw.substring(0, semi) : raw).trim();
                int eq = nv.indexOf('=');
                if (eq > 0) {
                    jar.put(nv.substring(0, eq).trim(), nv.substring(eq + 1).trim());
                }
            }
        }
    }

    private static String mergeCookieHeader(String callerCookie, Map<String, String> jar) {
        boolean hasCaller = callerCookie != null && !callerCookie.trim().isEmpty();
        if (jar == null || jar.isEmpty()) {
            return hasCaller ? callerCookie.trim() : "";
        }
        StringBuilder sb = new StringBuilder();
        if (hasCaller) {
            sb.append(callerCookie.trim());
        }
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    static Map<String, String> parseScriptMeta(String code) {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("name", "");
        meta.put("description", "");
        meta.put("version", "");
        meta.put("author", "");
        meta.put("homepage", "");
        if (code == null || code.isEmpty()) {
            return meta;
        }
        String head = code.length() > 4096 ? code.substring(0, 4096) : code;
        Matcher m = Pattern.compile("(?m)^[\\s/*]*@(name|description|version|author|homepage)\\b[\\s:：]*(.*)$").matcher(head);
        while (m.find()) {
            String tag = m.group(1);
            String val = m.group(2) == null ? "" : m.group(2).replace("*/", "").trim();
            if (!val.isEmpty() && meta.get(tag).isEmpty()) {
                meta.put(tag, val);
            }
        }
        return meta;
    }

    static String cryptoMd5Hex(String input) throws Exception {
        byte[] bytes = (input == null ? "" : input).getBytes(StandardCharsets.UTF_8);
        return bytesToHex(MessageDigest.getInstance("MD5").digest(bytes));
    }

    static String cryptoRandomBytesB64(int size) {
        int n = Math.max(0, Math.min(size, 4096));
        byte[] out = new byte[n];
        if (n > 0) {
            RNG.nextBytes(out);
        }
        return b64Encode(out);
    }

    static String cryptoAesEncryptB64(String dataB64, String mode, String keyB64, String ivB64) throws Exception {
        byte[] data = b64Decode(dataB64 == null ? "" : dataB64);
        byte[] key = b64Decode(keyB64 == null ? "" : keyB64);
        byte[] iv = b64Decode(ivB64 == null ? "" : ivB64);
        String m = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
        if (m.contains("ecb")) {
            String padding = m.contains("nopadding") ? "AES/ECB/NoPadding" : "AES/ECB/PKCS5Padding";
            Cipher cipher = Cipher.getInstance(padding);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec);
            return b64Encode(cipher.doFinal(data));
        }
        String padding = m.contains("nopadding") ? "AES/CBC/NoPadding" : "AES/CBC/PKCS5Padding";
        byte[] finalIv = new byte[16];
        System.arraycopy(iv, 0, finalIv, 0, Math.min(iv.length, 16));
        Cipher cipher = Cipher.getInstance(padding);
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, new IvParameterSpec(finalIv));
        return b64Encode(cipher.doFinal(data));
    }

    static String cryptoRsaEncryptB64(String dataB64, String pemKey) throws Exception {
        if (pemKey == null) {
            throw new IllegalArgumentException("Invalid RSA public key");
        }
        String cleaned = pemKey
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] keyBytes = b64Decode(cleaned);
        PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
        int modBytes = 128;
        if (pub instanceof RSAPublicKey) {
            int computed = (((RSAPublicKey) pub).getModulus().bitLength() + 7) / 8;
            if (computed > 0) {
                modBytes = computed;
            }
        }
        byte[] data = b64Decode(dataB64 == null ? "" : dataB64);
        byte[] block;
        if (data.length < modBytes) {
            block = new byte[modBytes];
            System.arraycopy(data, 0, block, modBytes - data.length, data.length);
        } else {
            block = data;
        }
        Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, pub);
        return b64Encode(cipher.doFinal(block));
    }

    static String zlibInflateB64(String dataB64) throws Exception {
        byte[] in = b64Decode(dataB64 == null ? "" : dataB64);
        Inflater inflater = new Inflater();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            inflater.setInput(in);
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int count = inflater.inflate(buf);
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                } else {
                    if (out.size() + count > MAX_ZLIB_BYTES) {
                        throw new IllegalStateException("zlib inflate exceeds limit");
                    }
                    out.write(buf, 0, count);
                }
            }
        } finally {
            inflater.end();
        }
        return b64Encode(out.toByteArray());
    }

    static String zlibDeflateB64(String dataB64) throws Exception {
        byte[] in = b64Decode(dataB64 == null ? "" : dataB64);
        Deflater deflater = new Deflater();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            deflater.setInput(in);
            deflater.finish();
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count <= 0) {
                    break;
                }
                if (out.size() + count > MAX_ZLIB_BYTES) {
                    throw new IllegalStateException("zlib deflate exceeds limit");
                }
                out.write(buf, 0, count);
            }
        } finally {
            deflater.end();
        }
        return b64Encode(out.toByteArray());
    }

    static String bytesToHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }

    static String b64Encode(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(((data.length + 2) / 3) * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xFF;
            int b1 = (i + 1 < data.length) ? (data[i + 1] & 0xFF) : 0;
            int b2 = (i + 2 < data.length) ? (data[i + 2] & 0xFF) : 0;
            sb.append(B64_ALPHA[b0 >>> 2]);
            sb.append(B64_ALPHA[((b0 & 0x03) << 4) | (b1 >>> 4)]);
            sb.append(i + 1 < data.length ? B64_ALPHA[((b1 & 0x0F) << 2) | (b2 >>> 6)] : '=');
            sb.append(i + 2 < data.length ? B64_ALPHA[b2 & 0x3F] : '=');
        }
        return sb.toString();
    }

    static byte[] b64Decode(String s) {
        if (s == null || s.isEmpty()) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((s.length() * 3) / 4);
        int buf = 0;
        int bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') {
                break;
            }
            if (c > 255) {
                continue;
            }
            int v = B64_REV[c];
            if (v < 0) {
                continue;
            }
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >>> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try (InputStream stream = in) {
            int n;
            while ((n = stream.read(buf)) > 0) {
                int left = maxBytes - out.size();
                if (left <= 0) {
                    break;
                }
                out.write(buf, 0, Math.min(n, left));
            }
        }
        return out.toByteArray();
    }

    private static String encodeForm(JSONObject obj) throws Exception {
        StringBuilder sb = new StringBuilder();
        Iterator<String> keys = obj.keys();
        boolean first = true;
        while (keys.hasNext()) {
            String k = keys.next();
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(URLEncoder.encode(k, "UTF-8"));
            sb.append('=');
            sb.append(URLEncoder.encode(obj.optString(k, ""), "UTF-8"));
        }
        return sb.toString();
    }

    private static String httpErrorJson(String reqId, String err) {
        try {
            return new JSONObject()
                    .put("reqId", reqId)
                    .put("err", err == null ? "http error" : err)
                    .toString();
        } catch (Throwable t) {
            return "{\"reqId\":\"" + reqId + "\",\"err\":\"http error\"}";
        }
    }

    /** QuickJS 运行时 API 垫片（为缺失的 ES2018+ 方法提供兜底，正常路径下无需 Babel）。 */
    static final String HOST_POLYFILLS = "(function(){\n"
            + "  if (typeof window.globalThis === 'undefined') { window.globalThis = window; }\n"
            + "  if (typeof Object.hasOwn !== 'function') {\n"
            + "    Object.hasOwn = function(o, k) { return Object.prototype.hasOwnProperty.call(o, k); };\n"
            + "  }\n"
            + "  if (typeof Object.fromEntries !== 'function') {\n"
            + "    Object.fromEntries = function(entries) {\n"
            + "      var o = {}; for (var i = 0; i < entries.length; i++) { o[entries[i][0]] = entries[i][1]; } return o;\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof Array.prototype.flat !== 'function') {\n"
            + "    Array.prototype.flat = function(depth) {\n"
            + "      var d = depth === undefined ? 1 : Number(depth);\n"
            + "      var out = [];\n"
            + "      (function walk(arr, level) {\n"
            + "        for (var i = 0; i < arr.length; i++) {\n"
            + "          if (level > 0 && Array.isArray(arr[i])) walk(arr[i], level - 1); else out.push(arr[i]);\n"
            + "        }\n"
            + "      })(this, d);\n"
            + "      return out;\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof Array.prototype.flatMap !== 'function') {\n"
            + "    Array.prototype.flatMap = function(fn, thisArg) {\n"
            + "      var out = [];\n"
            + "      for (var i = 0; i < this.length; i++) {\n"
            + "        var r = fn.call(thisArg, this[i], i, this);\n"
            + "        if (Array.isArray(r)) { for (var j = 0; j < r.length; j++) out.push(r[j]); } else out.push(r);\n"
            + "      }\n"
            + "      return out;\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof Array.prototype.at !== 'function') {\n"
            + "    Array.prototype.at = function(n) { n = Math.trunc(n) || 0; if (n < 0) n += this.length; return n < 0 || n >= this.length ? undefined : this[n]; };\n"
            + "  }\n"
            + "  if (typeof String.prototype.at !== 'function') {\n"
            + "    String.prototype.at = function(n) { n = Math.trunc(n) || 0; if (n < 0) n += this.length; return n < 0 || n >= this.length ? undefined : this.charAt(n); };\n"
            + "  }\n"
            + "  if (typeof String.prototype.replaceAll !== 'function') {\n"
            + "    String.prototype.replaceAll = function(search, replacement) {\n"
            + "      if (search instanceof RegExp) {\n"
            + "        if (!search.flags || search.flags.indexOf('g') < 0) throw new TypeError('replaceAll must be called with a global RegExp');\n"
            + "        return this.replace(search, replacement);\n"
            + "      }\n"
            + "      return this.split(String(search)).join(String(replacement));\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof Promise.prototype.finally !== 'function') {\n"
            + "    Promise.prototype.finally = function(onFinally) {\n"
            + "      var P = this.constructor || Promise;\n"
            + "      return this.then(\n"
            + "        function(v) { return P.resolve(onFinally()).then(function(){ return v; }); },\n"
            + "        function(e) { return P.resolve(onFinally()).then(function(){ throw e; }); }\n"
            + "      );\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof Promise.allSettled !== 'function') {\n"
            + "    Promise.allSettled = function(list) {\n"
            + "      var arr = Array.prototype.slice.call(list || []);\n"
            + "      return Promise.all(arr.map(function(p) {\n"
            + "        return Promise.resolve(p).then(\n"
            + "          function(v) { return { status: 'fulfilled', value: v }; },\n"
            + "          function(r) { return { status: 'rejected', reason: r }; }\n"
            + "        );\n"
            + "      }));\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof Promise.any !== 'function') {\n"
            + "    Promise.any = function(iter) {\n"
            + "      var arr = Array.prototype.slice.call(iter || []);\n"
            + "      if (!arr.length) return Promise.reject(new Error('All promises were rejected'));\n"
            + "      return new Promise(function(resolve, reject) {\n"
            + "        var errs = new Array(arr.length), left = arr.length;\n"
            + "        arr.forEach(function(p, idx) {\n"
            + "          Promise.resolve(p).then(resolve, function(e) {\n"
            + "            errs[idx] = e;\n"
            + "            if (--left === 0) {\n"
            + "              var msg = errs.map(function(x){ return x && x.message ? x.message : String(x); }).join('; ');\n"
            + "              reject(new Error(msg || 'All promises were rejected'));\n"
            + "            }\n"
            + "          });\n"
            + "        });\n"
            + "      });\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof window.structuredClone !== 'function') {\n"
            + "    window.structuredClone = function(v) { return JSON.parse(JSON.stringify(v)); };\n"
            + "  }\n"
            + "  if (typeof window.queueMicrotask !== 'function') {\n"
            + "    window.queueMicrotask = function(fn) { Promise.resolve().then(fn); };\n"
            + "  }\n"
            + "})();\n";

    /** 注入到 QuickJS 中的最小洛雪自定义源运行宿主与 Promise/globalThis/Buffer 兼容层。 */
    static final String HOST_JS = "(function(){\n"
            + "  var g = (typeof globalThis !== 'undefined') ? globalThis : window;\n"
            + "  if (typeof globalThis === 'undefined') { window.globalThis = g; }\n"
            + "  if (typeof Object.fromEntries !== 'function') {\n"
            + "    Object.fromEntries = function(entries) {\n"
            + "      var o = {};\n"
            + "      for (var i = 0; i < entries.length; i++) { o[entries[i][0]] = entries[i][1]; }\n"
            + "      return o;\n"
            + "    };\n"
            + "  }\n"
            + "  if (typeof Promise.any !== 'function') {\n"
            + "    Promise.any = function(iter) {\n"
            + "      var arr = Array.prototype.slice.call(iter || []);\n"
            + "      if (!arr.length) return Promise.reject(new Error('All promises were rejected'));\n"
            + "      return new Promise(function(resolve, reject) {\n"
            + "        var errs = new Array(arr.length), left = arr.length;\n"
            + "        arr.forEach(function(p, idx) {\n"
            + "          Promise.resolve(p).then(resolve, function(e) {\n"
            + "            errs[idx] = e;\n"
            + "            if (--left === 0) {\n"
            + "              var msg = errs.map(function(x){ return x && x.message ? x.message : String(x); }).join('; ');\n"
            + "              reject(new Error(msg || 'All promises were rejected'));\n"
            + "            }\n"
            + "          });\n"
            + "        });\n"
            + "      });\n"
            + "    };\n"
            + "  }\n"
            + "  function utf8ToBytes(str) {\n"
            + "    if (typeof TextEncoder !== 'undefined') return new TextEncoder().encode(str);\n"
            + "    var esc = unescape(encodeURIComponent(str));\n"
            + "    var u = new Uint8Array(esc.length);\n"
            + "    for (var i = 0; i < esc.length; i++) u[i] = esc.charCodeAt(i);\n"
            + "    return u;\n"
            + "  }\n"
            + "  function bytesToUtf8(u) {\n"
            + "    if (typeof TextDecoder !== 'undefined') return new TextDecoder('utf-8').decode(u);\n"
            + "    var s = '';\n"
            + "    for (var i = 0; i < u.length; i++) s += String.fromCharCode(u[i]);\n"
            + "    return decodeURIComponent(escape(s));\n"
            + "  }\n"
            + "  function b64ToBytes(b64) {\n"
            + "    var bin = atob(b64), u = new Uint8Array(bin.length);\n"
            + "    for (var i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);\n"
            + "    return u;\n"
            + "  }\n"
            + "  function bytesToB64(u) {\n"
            + "    var s = '';\n"
            + "    for (var i = 0; i < u.length; i++) s += String.fromCharCode(u[i]);\n"
            + "    return btoa(s);\n"
            + "  }\n"
            + "  function hexToBytes(hex) {\n"
            + "    var h = String(hex).replace(/[^0-9a-fA-F]/g, '');\n"
            + "    var u = new Uint8Array(h.length >> 1);\n"
            + "    for (var i = 0; i < u.length; i++) u[i] = parseInt(h.substr(i * 2, 2), 16);\n"
            + "    return u;\n"
            + "  }\n"
            + "  function bytesToHex(u) {\n"
            + "    var out = '';\n"
            + "    for (var i = 0; i < u.length; i++) {\n"
            + "      var x = u[i].toString(16);\n"
            + "      out += x.length < 2 ? '0' + x : x;\n"
            + "    }\n"
            + "    return out;\n"
            + "  }\n"
            + "  function latin1ToBytes(s) {\n"
            + "    var u = new Uint8Array(s.length);\n"
            + "    for (var i = 0; i < s.length; i++) u[i] = s.charCodeAt(i) & 0xff;\n"
            + "    return u;\n"
            + "  }\n"
            + "  function bytesToLatin1(u) {\n"
            + "    var s = '';\n"
            + "    for (var i = 0; i < u.length; i++) s += String.fromCharCode(u[i]);\n"
            + "    return s;\n"
            + "  }\n"
            + "  function toU8(v) {\n"
            + "    if (v instanceof Uint8Array) return v;\n"
            + "    if (Array.isArray(v)) return new Uint8Array(v);\n"
            + "    if (v && v.buffer instanceof ArrayBuffer) return new Uint8Array(v.buffer, v.byteOffset || 0, v.byteLength || v.length || 0);\n"
            + "    return utf8ToBytes(String(v || ''));\n"
            + "  }\n"
            + "  function unwrapNativeRes(res) {\n"
            + "    var s = String(res || '');\n"
            + "    if (s.charAt(0) === '!') throw new Error(s.slice(1) || 'native utils error');\n"
            + "    return s;\n"
            + "  }\n"
            + "  var lxUtils = {\n"
            + "    crypto: {\n"
            + "      md5: function(str) {\n"
            + "        var u = (str instanceof Uint8Array || Array.isArray(str)) ? toU8(str) : utf8ToBytes(String(str == null ? '' : str));\n"
            + "        return unwrapNativeRes(_xzNative.cryptoMd5B64(bytesToB64(u)));\n"
            + "      },\n"
            + "      randomBytes: function(size) {\n"
            + "        return b64ToBytes(unwrapNativeRes(_xzNative.cryptoRandomBytesB64(size | 0)));\n"
            + "      },\n"
            + "      aesEncrypt: function(buffer, mode, key, iv) {\n"
            + "        var outB64 = unwrapNativeRes(_xzNative.cryptoAesEncryptB64(\n"
            + "          bytesToB64(toU8(buffer)),\n"
            + "          String(mode || 'aes-128-cbc'),\n"
            + "          bytesToB64(toU8(key)),\n"
            + "          iv == null ? '' : bytesToB64(toU8(iv))));\n"
            + "        return b64ToBytes(outB64);\n"
            + "      },\n"
            + "      rsaEncrypt: function(buffer, key) {\n"
            + "        return b64ToBytes(unwrapNativeRes(_xzNative.cryptoRsaEncryptB64(bytesToB64(toU8(buffer)), String(key || ''))));\n"
            + "      }\n"
            + "    },\n"
            + "    buffer: {\n"
            + "      from: function(input, enc) {\n"
            + "        if (input instanceof Uint8Array) return input;\n"
            + "        if (Array.isArray(input)) return new Uint8Array(input);\n"
            + "        var e = String(enc || 'utf8').toLowerCase();\n"
            + "        var s = String(input || '');\n"
            + "        if (e === 'base64') return b64ToBytes(s);\n"
            + "        if (e === 'hex') return hexToBytes(s);\n"
            + "        if (e === 'binary' || e === 'latin1') return latin1ToBytes(s);\n"
            + "        return utf8ToBytes(s);\n"
            + "      },\n"
            + "      bufToString: function(buf, enc) {\n"
            + "        var u = toU8(buf);\n"
            + "        var e = String(enc || 'utf8').toLowerCase();\n"
            + "        if (e === 'base64') return bytesToB64(u);\n"
            + "        if (e === 'hex') return bytesToHex(u);\n"
            + "        if (e === 'binary' || e === 'latin1') return bytesToLatin1(u);\n"
            + "        return bytesToUtf8(u);\n"
            + "      }\n"
            + "    },\n"
            + "    zlib: {\n"
            + "      inflate: function(buf) {\n"
            + "        return new Promise(function(resolve, reject) {\n"
            + "          try { resolve(b64ToBytes(unwrapNativeRes(_xzNative.zlibInflateB64(bytesToB64(toU8(buf)))))); }\n"
            + "          catch (e) { reject(e); }\n"
            + "        });\n"
            + "      },\n"
            + "      deflate: function(data) {\n"
            + "        return new Promise(function(resolve, reject) {\n"
            + "          try { resolve(b64ToBytes(unwrapNativeRes(_xzNative.zlibDeflateB64(bytesToB64(toU8(data)))))); }\n"
            + "          catch (e) { reject(e); }\n"
            + "        });\n"
            + "      }\n"
            + "    }\n"
            + "  };\n"
            + "  var EVENT_NAMES = { inited: 'inited', request: 'request', updateAlert: 'updateAlert' };\n"
            + "  var reqSeq = 0;\n"
            + "  var pendingHttp = Object.create(null);\n"
            + "  var activeResolveKey = '';\n"
            + "  function lxRequest(url, opts, cb) {\n"
            + "    if (typeof opts === 'function') { cb = opts; opts = {}; }\n"
            + "    opts = opts || {};\n"
            + "    var id = String(++reqSeq);\n"
            + "    var cancelled = false;\n"
            + "    pendingHttp[id] = { cb: cb, origUrl: String(url || ''), cancelled: function(){ return cancelled; } };\n"
            + "    var payload = {\n"
            + "      resolveKey: activeResolveKey || '',\n"
            + "      url: String(url || ''),\n"
            + "      method: String(opts.method || 'GET').toUpperCase(),\n"
            + "      headers: opts.headers || {},\n"
            + "      binary: opts.binary === true,\n"
            + "      timeout: typeof opts.timeout === 'number' ? opts.timeout : 12000\n"
            + "    };\n"
            + "    if (opts.form !== undefined) payload.form = opts.form;\n"
            + "    if (opts.formData !== undefined && payload.form === undefined) payload.form = opts.formData;\n"
            + "    if (opts.body !== undefined) {\n"
            + "      if (opts.body instanceof Uint8Array) {\n"
            + "        payload.body = bytesToB64(opts.body);\n"
            + "        payload.bodyIsBase64 = true;\n"
            + "      } else {\n"
            + "        payload.body = opts.body;\n"
            + "      }\n"
            + "    }\n"
            + "    try { _xzNative.httpRequest(id, JSON.stringify(payload)); } catch (e) {\n"
            + "      delete pendingHttp[id];\n"
            + "      if (cb) setTimeout(function(){ cb(e, null, null); }, 0);\n"
            + "    }\n"
            + "    return function cancel() {\n"
            + "      cancelled = true;\n"
            + "      delete pendingHttp[id];\n"
            + "      try { if (_xzNative.cancelHttp) _xzNative.cancelHttp(id); } catch (_) {}\n"
            + "    };\n"
            + "  }\n"
            + "  window.__xzHttpDone = function(msg) {\n"
            + "    var entry = pendingHttp[msg.reqId];\n"
            + "    delete pendingHttp[msg.reqId];\n"
            + "    if (!entry || entry.cancelled() || typeof entry.cb !== 'function') return;\n"
            + "    if (msg.err) { entry.cb(new Error(msg.err), null, null); return; }\n"
            + "    var raw = typeof msg.rawBody === 'string' ? msg.rawBody : '';\n"
            + "    var parsed = raw;\n"
            + "    if (msg.binary) {\n"
            + "      raw = parsed = b64ToBytes(msg.rawBodyBase64 || '');\n"
            + "    } else {\n"
            + "      var tr = raw.trim();\n"
            + "      if (tr.charAt(0) === '{' || tr.charAt(0) === '[') {\n"
            + "        try { parsed = JSON.parse(tr); } catch (_) {}\n"
            + "      }\n"
            + "    }\n"
            + "    var resp = {\n"
            + "      statusCode: msg.statusCode,\n"
            + "      statusMessage: msg.statusMessage || '',\n"
            + "      headers: msg.headers || {},\n"
            + "      url: msg.url || entry.origUrl,\n"
            + "      raw: raw,\n"
            + "      body: parsed\n"
            + "    };\n"
            + "    entry.cb(null, resp, parsed);\n"
            + "  };\n"
            + "  var scriptCache = Object.create(null);\n"
            + "  var activeState = null;\n"
            + "  function notifyWaiters(st) {\n"
            + "    if (!st || !st.waiters || !st.waiters.length) return;\n"
            + "    var ws = st.waiters;\n"
            + "    st.waiters = [];\n"
            + "    for (var i = 0; i < ws.length; i++) { try { ws[i](); } catch (_) {} }\n"
            + "  }\n"
            + "  function handleSendEvent(st, ev, data) {\n"
            + "    if (!st) return Promise.resolve();\n"
            + "    if (ev === 'inited') {\n"
            + "      st.inited = true;\n"
            + "      st.initedData = data || null;\n"
            + "      notifyWaiters(st);\n"
            + "    } else if (ev === 'updateAlert') {\n"
            + "      if (data && typeof data === 'object') {\n"
            + "        st.updateAlert = { log: String(data.log || ''), updateUrl: String(data.updateUrl || '') };\n"
            + "      }\n"
            + "      notifyWaiters(st);\n"
            + "    }\n"
            + "    return Promise.resolve();\n"
            + "  }\n"
            + "  function makeSharedLx() {\n"
            + "    return {\n"
            + "      EVENT_NAMES: EVENT_NAMES,\n"
            + "      version: '2.0.0',\n"
            + "      env: 'desktop',\n"
            + "      currentScriptInfo: { name: 'zhiaudio', description: '', version: '1.0.0', author: '', homepage: '', rawScript: '' },\n"
            + "      utils: lxUtils,\n"
            + "      request: lxRequest,\n"
            + "      on: function(ev, fn) { if (activeState && ev === 'request' && typeof fn === 'function') { activeState.handler = fn; notifyWaiters(activeState); } return Promise.resolve(); },\n"
            + "      send: function(ev, data) { return handleSendEvent(activeState, ev, data); }\n"
            + "    };\n"
            + "  }\n"
            + "  var sharedLx = makeSharedLx();\n"
            + "  g.lx = window.lx = sharedLx;\n"
            + "  function getOrLoadScript(key, ver, rawCode, meta) {\n"
            + "    var cur = scriptCache[key];\n"
            + "    if (cur && cur.version === ver && cur.state.handler) return cur.state;\n"
            + "    var __t0 = Date.now();\n"
            + "    var compiled = new Function('lx', rawCode);\n"
            + "    try { _xzNative.logTiming('lx script ' + key + ' compiled ' + (Date.now() - __t0) + 'ms (QuickJS)'); } catch (_) {}\n"
            + "    meta = meta || {};\n"
            + "    var state = { handler: null, inited: false, initedData: null, updateAlert: null, waiters: [] };\n"
            + "    var localLx = {\n"
            + "      EVENT_NAMES: EVENT_NAMES,\n"
            + "      version: '2.0.0',\n"
            + "      env: 'desktop',\n"
            + "      currentScriptInfo: {\n"
            + "        name: meta.name || key,\n"
            + "        description: meta.description || '',\n"
            + "        version: meta.version || ver,\n"
            + "        author: meta.author || '',\n"
            + "        homepage: meta.homepage || '',\n"
            + "        rawScript: rawCode\n"
            + "      },\n"
            + "      utils: lxUtils,\n"
            + "      request: lxRequest,\n"
            + "      on: function(ev, fn) { if (ev === 'request' && typeof fn === 'function') { state.handler = fn; notifyWaiters(state); } return Promise.resolve(); },\n"
            + "      send: function(ev, data) { return handleSendEvent(state, ev, data); }\n"
            + "    };\n"
            + "    activeState = state;\n"
            + "    g.lx = window.lx = localLx;\n"
            + "    try {\n"
            + "      compiled(localLx);\n"
            + "    } finally {\n"
            + "      g.lx = window.lx = sharedLx;\n"
            + "    }\n"
            + "    scriptCache[key] = { version: ver, state: state };\n"
            + "    return state;\n"
            + "  }\n"
            + "  function waitHandlerReady(st, maxWaitMs) {\n"
            + "    if (typeof st.handler === 'function' || st.updateAlert) return Promise.resolve();\n"
            + "    return new Promise(function(resolve) {\n"
            + "      var done = false;\n"
            + "      function finish() { if (done) return; done = true; clearTimeout(wt); resolve(); }\n"
            + "      var wt = setTimeout(finish, maxWaitMs);\n"
            + "      st.waiters.push(finish);\n"
            + "    });\n"
            + "  }\n"
            + "  function buildMusicInfo(src, tr, quality) {\n"
            + "    var qList = ['128k', '320k', 'flac', 'flac24bit'];\n"
            + "    var qHashes = (tr.qualityHashes && typeof tr.qualityHashes === 'object') ? tr.qualityHashes : {};\n"
            + "    var types = [], _types = {};\n"
            + "    for (var qi = 0; qi < qList.length; qi++) {\n"
            + "      var qt = qList[qi];\n"
            + "      var qObj = { size: '' };\n"
            + "      if (qHashes[qt]) qObj.hash = String(qHashes[qt]);\n"
            + "      types.push({ type: qt, size: '' });\n"
            + "      _types[qt] = qObj;\n"
            + "    }\n"
            + "    var songmid = String(tr.songmid || tr.songId || tr.id || '');\n"
            + "    var songId = String(tr.songId || tr.songmid || tr.id || '');\n"
            + "    var hash = String(tr.hash || tr.id || '');\n"
            + "    var copyrightId = String(tr.copyrightId || tr.id || '');\n"
            + "    var strMediaMid = String(tr.strMediaMid || songmid || '');\n"
            + "    var miId = (src === 'mg' && songId) ? songId : String(tr.id || songmid || hash || '');\n"
            + "    var albumName = String(tr.album || '');\n"
            + "    var albumId = String(tr.albumId || '');\n"
            + "    var albumMid = String(tr.albumMid || '');\n"
            + "    var name = String(tr.name || '');\n"
            + "    var singer = String(tr.artist || tr.singer || '');\n"
            + "    return {\n"
            + "      id: miId,\n"
            + "      songmid: songmid,\n"
            + "      songId: songId,\n"
            + "      hash: hash,\n"
            + "      copyrightId: copyrightId,\n"
            + "      strMediaMid: strMediaMid,\n"
            + "      mid: songmid,\n"
            + "      name: name,\n"
            + "      title: name,\n"
            + "      singer: singer,\n"
            + "      artist: singer,\n"
            + "      source: src,\n"
            + "      albumName: albumName,\n"
            + "      albumId: albumId,\n"
            + "      albumMid: albumMid,\n"
            + "      interval: tr.interval || null,\n"
            + "      types: types,\n"
            + "      _types: _types,\n"
            + "      meta: {\n"
            + "        songId: songmid,\n"
            + "        id: songId,\n"
            + "        hash: hash,\n"
            + "        copyrightId: copyrightId,\n"
            + "        strMediaMid: strMediaMid,\n"
            + "        albumName: albumName,\n"
            + "        albumId: albumId,\n"
            + "        albumMid: albumMid,\n"
            + "        picUrl: '',\n"
            + "        qualitys: types,\n"
            + "        _qualitys: _types\n"
            + "      }\n"
            + "    };\n"
            + "  }\n"
            + "  function formatScriptErr(st, rawMsg) {\n"
            + "    var msg = String(rawMsg || 'JS 脚本执行失败');\n"
            + "    if (st && st.updateAlert && st.updateAlert.log) {\n"
            + "      var notice = st.updateAlert.log.replace(/\\s+/g, ' ').slice(0, 120);\n"
            + "      if (notice && msg.indexOf(notice) < 0) {\n"
            + "        msg += '（脚本提示需更新：' + notice + '）';\n"
            + "      }\n"
            + "    }\n"
            + "    return msg;\n"
            + "  }\n"
            + "  window.__xzHost = {\n"
            + "    resolve: function(p) {\n"
            + "      var finished = false;\n"
            + "      var timer = null;\n"
            + "      function reply(obj) {\n"
            + "        if (finished) return;\n"
            + "        finished = true;\n"
            + "        if (timer) clearTimeout(timer);\n"
            + "        try { _xzNative.onResolveResult(p.reqKey, JSON.stringify(obj)); } catch (_) {}\n"
            + "      }\n"
            + "      var __resolveStart = Date.now();\n"
            + "      try {\n"
            + "        var st = getOrLoadScript(p.scriptKey, p.version, p.code || '', p.meta);\n"
            + "        // 计时从脚本编译/转译完成后开始，避免旧设备上首次 Babel 转译吃掉请求超时\n"
            + "        timer = setTimeout(function() {\n"
            + "          reply({ ok: false, msg: 'JS 脚本请求超时' });\n"
            + "        }, Math.max(1500, (p.timeoutMs || 15000) - 300));\n"
            + "        waitHandlerReady(st, 3000).then(function() {\n"
            + "          if (!st || typeof st.handler !== 'function') {\n"
            + "            reply({ ok: false, msg: formatScriptErr(st, '该 JS 脚本未通过 lx.on(request) 注册请求处理函数') });\n"
            + "            return;\n"
            + "          }\n"
            + "          var tr = JSON.parse(p.trackJson || '{}');\n"
            + "          var src = String(p.source || tr.source || 'tx');\n"
            + "          var q = p.quality || '320k';\n"
            + "          var mi = buildMusicInfo(src, tr, q);\n"
            + "          activeResolveKey = String(p.reqKey || '');\n"
            + "          var ret;\n"
            + "          try {\n"
            + "            ret = st.handler({ action: 'musicUrl', source: src, info: { type: q, musicInfo: mi } });\n"
            + "          } finally {\n"
            + "            activeResolveKey = '';\n"
            + "          }\n"
            + "          Promise.resolve(ret).then(function(res) {\n"
            + "            var u = (typeof res === 'string') ? res : (res && typeof res.url === 'string' ? res.url : '');\n"
            + "            u = String(u || '').trim();\n"
            + "            if (u.indexOf('http://') === 0 || u.indexOf('https://') === 0) {\n"
            + "              try { _xzNative.logTiming('lx resolve ' + p.scriptKey + ' total=' + (Date.now() - __resolveStart) + 'ms'); } catch (_) {}\n"
            + "              reply({ ok: true, url: u });\n"
            + "            } else {\n"
            + "              reply({ ok: false, msg: formatScriptErr(st, 'JS 音源脚本未返回有效音频直链') });\n"
            + "            }\n"
            + "          }, function(err) {\n"
            + "            var m = (err && err.message) ? err.message : String(err || 'JS 脚本执行失败');\n"
            + "            if (!st.inited && !st.updateAlert) {\n"
            + "              setTimeout(function() { reply({ ok: false, msg: formatScriptErr(st, m) }); }, 250);\n"
            + "            } else {\n"
            + "              reply({ ok: false, msg: formatScriptErr(st, m) });\n"
            + "            }\n"
            + "          });\n"
            + "        });\n"
            + "      } catch (e) {\n"
            + "        reply({ ok: false, msg: (e && e.message) ? e.message : String(e || 'JS 脚本异常') });\n"
            + "      }\n"
            + "    }\n"
            + "  };\n"
            + "  try { _xzNative.onHostReady(); } catch (_) {}\n"
            + "})();\n";
}
