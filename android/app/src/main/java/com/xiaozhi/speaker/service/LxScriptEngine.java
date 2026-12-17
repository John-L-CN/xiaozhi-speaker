package com.xiaozhi.speaker.service;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.xiaozhi.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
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
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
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
 * 并借助 {@code lx.request(...)} / {@code lx.utils.buffer} 动态签名或并发探测子源，
 * 无法仅凭正则静态抽取地址。本类在后台维护一个轻量、隐藏的 {@link WebView}
 * JS 沙箱，注入完整的 {@code globalThis.lx} 运行时与高并发 Java HTTP 桥接。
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
    private final Handler main = new Handler(Looper.getMainLooper());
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
    private volatile WebView webView;
    private volatile boolean hostReady = false;
    private volatile CountDownLatch readyLatch = new CountDownLatch(1);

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
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return errorJson("不可在主线程同步调用 JS 音源");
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
        // 首次初始化要编译 90KB+ 的脚本并预热 WebView，9s 在低端机上不够 → 放宽到 20s
        if (!ensureReady(Math.min(clampedTimeout, 20000))) {
            return errorJson("WebView JS 引擎初始化超时，请重试");
        }

        final String reqKey = String.valueOf(resolveSeq.incrementAndGet());
        final PendingResolve pending = new PendingResolve();
        pendingResolves.put(reqKey, pending);

        try {
            String codeB64 = b64Encode(codeBytes);
            String version = script.length() + ":" + script.lastModified();
            String compiledB64 = readCompiledCache(scriptFile.trim(), version);
            String codeStr = new String(codeBytes, StandardCharsets.UTF_8);
            Map<String, String> meta = parseScriptMeta(codeStr);

            JSONObject payload = new JSONObject();
            payload.put("reqKey", reqKey);
            payload.put("scriptKey", scriptFile.trim());
            payload.put("version", version);
            payload.put("codeB64", codeB64);
            payload.put("compiledB64", compiledB64 == null ? "" : compiledB64);
            payload.put("meta", new JSONObject(meta));
            payload.put("source", source == null ? "" : source.trim().toLowerCase(Locale.ROOT));
            payload.put("trackJson", (trackJson == null || trackJson.isEmpty()) ? "{}" : trackJson);
            payload.put("quality", (quality == null || quality.isEmpty()) ? "320k" : quality);
            payload.put("timeoutMs", clampedTimeout);

            final String jsCall = "window.__xzHost&&window.__xzHost.resolve(JSON.parse("
                    + JSONObject.quote(payload.toString()) + "));";

            main.post(() -> {
                WebView wv = webView;
                if (wv == null) {
                    finishResolve(reqKey, errorJson("JS 引擎已释放"));
                    return;
                }
                try {
                    wv.onResume();
                } catch (Throwable ignored) {
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                    wv.evaluateJavascript(jsCall, null);
                } else {
                    wv.loadUrl("javascript:" + jsCall);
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

    /** 读取脚本编译缓存（旧设备 Chromium 61 用 Babel 转译 90KB+ 脚本要 20s+，按版本缓存）。 */
    private String readCompiledCache(String scriptFile, String version) {
        try {
            File f = cacheFile(scriptFile);
            if (f == null || !f.isFile() || f.length() <= 0 || f.length() > MAX_SCRIPT_BYTES * 2) {
                return "";
            }
            byte[] all = readFileBytes(f);
            int nl = -1;
            for (int i = 0; i < Math.min(all.length, 128); i++) {
                if (all[i] == '\n') {
                    nl = i;
                    break;
                }
            }
            if (nl <= 0) {
                return "";
            }
            String cachedVer = new String(all, 0, nl, StandardCharsets.UTF_8);
            if (!version.equals(cachedVer)) {
                return "";
            }
            byte[] code = Arrays.copyOfRange(all, nl + 1, all.length);
            if (code.length <= 0) {
                return "";
            }
            return b64Encode(code);
        } catch (Throwable t) {
            return "";
        }
    }

    private File cacheFile(String scriptFile) {
        if (!isSafeScriptName(scriptFile)) {
            return null;
        }
        File dir = new File(appCtx.getCacheDir(), "lx-js-compiled");
        return new File(dir, scriptFile.trim() + ".cache");
    }

    private void saveCompiledCache(String scriptFile, String version, String codeB64) {
        try {
            if (!isSafeScriptName(scriptFile) || version == null || version.length() == 0) {
                return;
            }
            byte[] code = b64Decode(codeB64 == null ? "" : codeB64);
            if (code.length <= 0 || code.length > MAX_SCRIPT_BYTES * 2) {
                return;
            }
            File out = cacheFile(scriptFile);
            if (out == null) {
                return;
            }
            File dir = out.getParentFile();
            if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
                return;
            }
            File tmp = new File(dir, out.getName() + ".tmp");
            ByteArrayOutputStream bos = new ByteArrayOutputStream(code.length + version.length() + 1);
            bos.write(version.getBytes(StandardCharsets.UTF_8));
            bos.write('\n');
            bos.write(code);
            try (FileOutputStream os = new FileOutputStream(tmp)) {
                os.write(bos.toByteArray());
                os.flush();
            }
            if (out.isFile()) {
                out.delete();
            }
            if (!tmp.renameTo(out)) {
                tmp.delete();
            }
        } catch (Throwable ignored) {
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

    private boolean ensureReady(int waitMs) {
        if (hostReady && webView != null) {
            return true;
        }
        synchronized (initLock) {
            if (hostReady && webView != null) {
                return true;
            }
            if (webView == null) {
                readyLatch = new CountDownLatch(1);
                hostReady = false;
                main.post(this::initWebViewOnMain);
            }
            try {
                boolean ok = readyLatch.await(waitMs, TimeUnit.MILLISECONDS) && hostReady;
                if (!ok && !hostReady) {
                    final WebView stale = webView;
                    webView = null;
                    readyLatch = new CountDownLatch(1);
                    if (stale != null) {
                        main.post(() -> {
                            try {
                                stale.destroy();
                            } catch (Throwable ignored) {
                            }
                        });
                    }
                }
                return ok;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void initWebViewOnMain() {
        if (webView != null) {
            return;
        }
        try {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                Logs.w(TAG, "initWebView 必须在主线程，已忽略");
                readyLatch.countDown();
                return;
            }
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    // 同进程内多 WebView 实例需要唯一数据目录（API 28+ 要求）
                    WebView.setDataDirectorySuffix("lxengine");
                } catch (Throwable ignored) {
                }
            }
            WebView wv = new WebView(appCtx);
            WebSettings s = wv.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setAllowFileAccess(false);
            s.setAllowContentAccess(false);
            s.setCacheMode(WebSettings.LOAD_NO_CACHE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            }
            wv.addJavascriptInterface(new JsBridge(), "_xzNative");
            wv.setWebChromeClient(new WebChromeClient() {
                @Override
                public boolean onConsoleMessage(ConsoleMessage cm) {
                    if (cm != null && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        Logs.w(TAG, "js error L" + cm.lineNumber() + ": " + cm.message());
                    }
                    return true;
                }
            });
            wv.setWebViewClient(new WebViewClient() {
                /**
                 * 渲染进程被系统回收（OOM 等）时会回调这里。
                 *
                 * <p><b>不覆写这个方法 = 应用被直接杀死</b>：Chromium 渲染进程死掉后，
                 * 若 onRenderProcessGone 返回 false（默认会走 super 抛异常），Android
                 * 会终止整个 App——表现就是「点歌瞬间闪退，日志里一条异常都没有」。
                 * 这里返回 true 表示已自行处理：销毁旧 WebView，下一次取流时重建。
                 */
                @Override
                public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                    Logs.w(TAG, "WebView 渲染进程被回收（crash="
                            + (detail != null && detail.didCrash()) + "），重建引擎");
                    hostReady = false;
                    synchronized (initLock) {
                        if (webView == view) {
                            webView = null;
                            readyLatch = new CountDownLatch(1);
                        }
                    }
                    try {
                        view.destroy();
                    } catch (Throwable ignored) {
                    }
                    return true; // 已处理，别把进程带走
                }

                @Override
                public void onReceivedError(WebView view, int errorCode,
                                            String description, String failingUrl) {
                    Logs.w(TAG, "WebView 加载出错 " + errorCode + " " + description);
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    if (!hostReady && view != null) {
                        String ping = "if(window.__xzHost&&window._xzNative){try{_xzNative.onHostReady();}catch(_){}}";
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                            view.evaluateJavascript(ping, null);
                        } else {
                            view.loadUrl("javascript:" + ping);
                        }
                    }
                }
            });
            wv.layout(0, 0, 1, 1);
            webView = wv;
            wv.onResume();
            wv.loadDataWithBaseURL(
                    "https://lx-local.invalid/",
                    buildHostHtml(),
                    "text/html",
                    "UTF-8",
                    null);
        } catch (Throwable t) {
            Logs.e(TAG, "init WebView failed", t);
            readyLatch.countDown();
        }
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

    /** JavaScript -> Java 通信桥（保持轻量方法名，配合 ProGuard keep）。 */
    public final class JsBridge {
        @JavascriptInterface
        public void onHostReady() {
            hostReady = true;
            readyLatch.countDown();
        }

        /** 缓存 Babel 转译后的脚本，下次进程重启直接复用，避免再等 20s+。 */
        @JavascriptInterface
        public void cacheCompiledScript(String scriptFile, String version, String codeB64) {
            saveCompiledCache(scriptFile, version, codeB64);
        }

        @JavascriptInterface
        public void logTiming(String msg) {
            if (msg != null && msg.length() > 0) {
                Logs.i(TAG, msg);
            }
        }

        @JavascriptInterface
        public void onResolveResult(String reqKey, String jsonResult) {
            finishResolve(reqKey, jsonResult);
        }

        @JavascriptInterface
        public void cancelHttp(final String reqId) {
            if (reqId == null || reqId.isEmpty()) {
                return;
            }
            HttpControl ctrl = activeHttp.get(reqId);
            if (ctrl != null) {
                ctrl.cancel();
            }
        }

        @JavascriptInterface
        public String cryptoMd5B64(String dataB64) {
            try {
                byte[] bytes = b64Decode(dataB64 == null ? "" : dataB64);
                return bytesToHex(MessageDigest.getInstance("MD5").digest(bytes));
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        }

        @JavascriptInterface
        public String cryptoRandomBytesB64(int size) {
            try {
                return LxScriptEngine.cryptoRandomBytesB64(size);
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        }

        @JavascriptInterface
        public String cryptoAesEncryptB64(String dataB64, String mode, String keyB64, String ivB64) {
            try {
                return LxScriptEngine.cryptoAesEncryptB64(dataB64, mode, keyB64, ivB64);
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        }

        @JavascriptInterface
        public String cryptoRsaEncryptB64(String dataB64, String pemKey) {
            try {
                return LxScriptEngine.cryptoRsaEncryptB64(dataB64, pemKey);
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        }

        @JavascriptInterface
        public String zlibInflateB64(String dataB64) {
            try {
                return LxScriptEngine.zlibInflateB64(dataB64);
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        }

        @JavascriptInterface
        public String zlibDeflateB64(String dataB64) {
            try {
                return LxScriptEngine.zlibDeflateB64(dataB64);
            } catch (Throwable t) {
                return "!" + t.getMessage();
            }
        }

        @JavascriptInterface
        public void httpRequest(final String reqId, final String reqJson) {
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
                main.post(() -> {
                    WebView wv = webView;
                    if (wv == null) {
                        return;
                    }
                    try {
                        wv.onResume();
                    } catch (Throwable ignored) {
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                        wv.evaluateJavascript(call, null);
                    } else {
                        wv.loadUrl("javascript:" + call);
                    }
                });
            });
        }
    }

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

    /** Babel 7 standalone（ES2017 → 任意目标语法降级），供旧版系统 WebView 编译现代 JS 音源脚本。 */
    static final String BABEL_ASSET = "lx/babel.min.js";

    /**
     * 旧系统 WebView（例如 Android 8.1 自带 Chromium 61）缺少的 ES2018+ 运行时 API 垫片。
     * 必须放在 Babel 脚本之前执行；Babel 本身与转换后的脚本都可能用到这些方法。
     */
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

    /** 拼装隐藏 WebView 的页面：垫片 → Babel → 洛雪运行宿主。 */
    private String buildHostHtml() {
        String babel = "";
        InputStream in = null;
        try {
            in = appCtx.getAssets().open(BABEL_ASSET);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(3 * 1024 * 1024);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            babel = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Logs.w(TAG, "load Babel transpiler failed", t);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return "<!DOCTYPE html><html><head><meta charset='utf-8'></head><body><script>\n"
                + HOST_POLYFILLS
                + "\n</script><script>\n"
                + babel
                + "\n</script><script>\n"
                + HOST_JS
                + "\n</script></body></html>";
    }

    /** 注入到隐藏 WebView 中的最小洛雪自定义源运行宿主与 Promise/globalThis/Buffer 兼容层。 */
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
            + "  function getOrLoadScript(key, ver, codeB64, meta, compiledB64) {\n"
            + "    var cur = scriptCache[key];\n"
            + "    if (cur && cur.version === ver && cur.state.handler) return cur.state;\n"
            + "    var rawCode = bytesToUtf8(b64ToBytes(codeB64));\n"
            + "    var code = rawCode;\n"
            + "    var compiled = null;\n"
            + "    var __t0 = Date.now();\n"
            + "    var __cacheHit = false;\n"
            + "    if (compiledB64) {\n"
            + "      try { compiled = new Function('lx', bytesToUtf8(b64ToBytes(compiledB64))); __cacheHit = true; } catch (_) { compiled = null; }\n"
            + "    }\n"
            + "    if (!compiled) {\n"
            + "      try {\n"
            + "        compiled = new Function('lx', code);\n"
            + "      } catch (firstErr) {\n"
            + "        // Android 8.1 自带 Chromium 61：?. / ?? 等 ES2020 语法会直接报 Unexpected token .，\n"
            + "        // 用随包内置的 Babel standalone 按 chrome 61 目标降级后重编译。\n"
            + "        if (window.Babel && typeof window.Babel.transform === 'function') {\n"
            + "          try {\n"
            + "            code = window.Babel.transform(code, {\n"
            + "              presets: [['env', { targets: { chrome: '61' }, modules: false }]],\n"
            + "              sourceType: 'script',\n"
            + "              comments: false,\n"
            + "              compact: false\n"
            + "            }).code;\n"
            + "            compiled = new Function('lx', code);\n"
            + "            try { _xzNative.cacheCompiledScript(key, ver, bytesToB64(utf8ToBytes(code))); } catch (_) {}\n"
            + "          } catch (babelErr) {\n"
            + "            throw new Error((babelErr && babelErr.message) ? babelErr.message : String(babelErr || firstErr.message));\n"
            + "          }\n"
            + "        } else {\n"
            + "          throw firstErr;\n"
            + "        }\n"
            + "      }\n"
            + "    }\n"
            + "    try { _xzNative.logTiming('lx script ' + key + ' ' + (__cacheHit ? 'from-cache' : 'compiled') + ' ' + (Date.now() - __t0) + 'ms'); } catch (_) {}\n"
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
            + "        var st = getOrLoadScript(p.scriptKey, p.version, p.codeB64, p.meta, p.compiledB64);\n"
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
