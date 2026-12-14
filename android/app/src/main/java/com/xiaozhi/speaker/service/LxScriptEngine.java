package com.xiaozhi.speaker.service;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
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
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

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
     * 单次响应体上限。JSON 接口几百 KB 就顶天了，给到 2MB 只会让并发时堆内存翻几倍
     * （24 路并发 × 2MB 字节数组 + 同尺寸 String ≈ 上百 MB，低内存机直接被 LMK 杀掉，
     * 表现就是「点歌闪退」）。
     */
    private static final int MAX_HTTP_BODY_BYTES = 512 * 1024;
    private static final int MAX_REDIRECTS = 6;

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
     * 子源请求线程池。洛雪脚本一次取链会并发打十几个子源，24 路全放开在手机上
     * 既容易触发上游限流，也会把内存顶到 LMK 阈值；5 路足够（单次取链最慢 2~3 秒）。
     */
    private final ExecutorService netPool = Executors.newFixedThreadPool(5);
    private final AtomicInteger resolveSeq = new AtomicInteger(0);
    private final ConcurrentHashMap<String, PendingResolve> pendingResolves = new ConcurrentHashMap<>();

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
            String codeB64 = Base64.encodeToString(codeBytes, Base64.NO_WRAP);
            String version = script.length() + ":" + script.lastModified();

            JSONObject payload = new JSONObject();
            payload.put("reqKey", reqKey);
            payload.put("scriptKey", scriptFile.trim());
            payload.put("version", version);
            payload.put("codeB64", codeB64);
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
                    HOST_HTML,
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

        @JavascriptInterface
        public void onResolveResult(String reqKey, String jsonResult) {
            finishResolve(reqKey, jsonResult);
        }

        @JavascriptInterface
        public void httpRequest(final String reqId, final String reqJson) {
            netPool.execute(() -> {
                String resp = executeHttp(reqId, reqJson);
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

    private String executeHttp(String reqId, String reqJson) {
        try {
            JSONObject req = new JSONObject(reqJson);
            String curUrl = req.optString("url", "").trim();
            if (!curUrl.startsWith("http://") && !curUrl.startsWith("https://")) {
                return httpErrorJson(reqId, "不支持的请求地址: " + curUrl);
            }
            String method = req.optString("method", "GET").toUpperCase(Locale.ROOT);
            int timeoutMs = Math.max(1500, Math.min(req.optInt("timeout", 12000), 30000));
            JSONObject reqHeaders = req.optJSONObject("headers");

            byte[] bodyBytes = null;
            String defaultContentType = null;
            if (req.optBoolean("bodyIsBase64", false)) {
                String b64 = req.optString("body", "");
                if (!b64.isEmpty()) {
                    bodyBytes = Base64.decode(b64, Base64.DEFAULT);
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

            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(curUrl).openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(timeoutMs);
                    conn.setReadTimeout(timeoutMs);
                    conn.setRequestMethod(method);
                    conn.setUseCaches(false);

                    boolean hasUa = false;
                    boolean hasCt = false;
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
                            if ("user-agent".equals(low)) {
                                hasUa = true;
                            }
                            if ("content-type".equals(low)) {
                                hasCt = true;
                            }
                            String val = reqHeaders.optString(k, "");
                            if (!val.isEmpty()) {
                                conn.setRequestProperty(k, val);
                            }
                        }
                    }
                    if (!hasUa) {
                        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) LXMusic/2.0");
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
                    Map<String, List<String>> hdrMap = conn.getHeaderFields();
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

                    InputStream rawStream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    String rawBody = "";
                    if (rawStream != null) {
                        byte[] rawBytes = readLimited(rawStream, MAX_HTTP_BODY_BYTES);
                        if (rawBytes.length >= 2 && rawBytes[0] == 0x1f && rawBytes[1] == (byte) 0x8b) {
                            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(rawBytes))) {
                                rawBytes = readLimited(gz, MAX_HTTP_BODY_BYTES);
                            } catch (Throwable gzErr) {
                                Logs.w(TAG, "gzip decode fallback: " + gzErr.getMessage());
                            }
                        }
                        rawBody = new String(rawBytes, StandardCharsets.UTF_8);
                    }

                    JSONObject out = new JSONObject();
                    out.put("reqId", reqId);
                    out.put("err", JSONObject.NULL);
                    out.put("statusCode", status);
                    out.put("statusMessage", statusMsg == null ? "" : statusMsg);
                    out.put("url", curUrl);
                    out.put("headers", respHeaders);
                    out.put("rawBody", rawBody);
                    return out.toString();
                } finally {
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

    /** 注入到隐藏 WebView 中的最小洛雪自定义源运行宿主与 Promise/globalThis/Buffer 兼容层。 */
    static final String HOST_HTML = "<!DOCTYPE html><html><head><meta charset='utf-8'></head><body><script>\n"
            + "(function(){\n"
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
            + "  function toU8(v) {\n"
            + "    if (v instanceof Uint8Array) return v;\n"
            + "    if (Array.isArray(v)) return new Uint8Array(v);\n"
            + "    if (v && v.buffer instanceof ArrayBuffer) return new Uint8Array(v.buffer, v.byteOffset || 0, v.byteLength || v.length || 0);\n"
            + "    return utf8ToBytes(String(v || ''));\n"
            + "  }\n"
            + "  var lxUtils = {\n"
            + "    buffer: {\n"
            + "      from: function(input, enc) {\n"
            + "        if (input instanceof Uint8Array) return input;\n"
            + "        if (Array.isArray(input)) return new Uint8Array(input);\n"
            + "        var e = String(enc || 'utf8').toLowerCase();\n"
            + "        var s = String(input || '');\n"
            + "        if (e === 'base64') return b64ToBytes(s);\n"
            + "        if (e === 'hex') return hexToBytes(s);\n"
            + "        return utf8ToBytes(s);\n"
            + "      },\n"
            + "      bufToString: function(buf, enc) {\n"
            + "        var u = toU8(buf);\n"
            + "        var e = String(enc || 'utf8').toLowerCase();\n"
            + "        if (e === 'base64') return bytesToB64(u);\n"
            + "        if (e === 'hex') return bytesToHex(u);\n"
            + "        return bytesToUtf8(u);\n"
            + "      }\n"
            + "    }\n"
            + "  };\n"
            + "  var EVENT_NAMES = { inited: 'inited', request: 'request', updateAlert: 'updateAlert' };\n"
            + "  var reqSeq = 0;\n"
            + "  var pendingHttp = Object.create(null);\n"
            + "  function lxRequest(url, opts, cb) {\n"
            + "    if (typeof opts === 'function') { cb = opts; opts = {}; }\n"
            + "    opts = opts || {};\n"
            + "    var id = String(++reqSeq);\n"
            + "    var cancelled = false;\n"
            + "    pendingHttp[id] = { cb: cb, origUrl: String(url || ''), cancelled: function(){ return cancelled; } };\n"
            + "    var payload = {\n"
            + "      url: String(url || ''),\n"
            + "      method: String(opts.method || 'GET').toUpperCase(),\n"
            + "      headers: opts.headers || {},\n"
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
            + "    return function cancel() { cancelled = true; delete pendingHttp[id]; };\n"
            + "  }\n"
            + "  window.__xzHttpDone = function(msg) {\n"
            + "    var entry = pendingHttp[msg.reqId];\n"
            + "    delete pendingHttp[msg.reqId];\n"
            + "    if (!entry || entry.cancelled() || typeof entry.cb !== 'function') return;\n"
            + "    if (msg.err) { entry.cb(new Error(msg.err), null, null); return; }\n"
            + "    var raw = typeof msg.rawBody === 'string' ? msg.rawBody : '';\n"
            + "    var parsed = raw;\n"
            + "    var tr = raw.trim();\n"
            + "    if (tr.charAt(0) === '{' || tr.charAt(0) === '[') {\n"
            + "      try { parsed = JSON.parse(tr); } catch (_) {}\n"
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
            + "  function makeSharedLx() {\n"
            + "    return {\n"
            + "      EVENT_NAMES: EVENT_NAMES,\n"
            + "      version: '2.0.0',\n"
            + "      env: 'mobile',\n"
            + "      currentScriptInfo: { name: 'zhiaudio', description: '', version: '1.0.0', rawScript: '' },\n"
            + "      utils: lxUtils,\n"
            + "      request: lxRequest,\n"
            + "      on: function(ev, fn) { if (activeState && ev === 'request' && typeof fn === 'function') activeState.handler = fn; },\n"
            + "      send: function(ev, data) { if (activeState && ev === 'inited') { activeState.inited = true; activeState.initedData = data; } return Promise.resolve(); }\n"
            + "    };\n"
            + "  }\n"
            + "  var sharedLx = makeSharedLx();\n"
            + "  g.lx = window.lx = sharedLx;\n"
            + "  function getOrLoadScript(key, ver, codeB64) {\n"
            + "    var cur = scriptCache[key];\n"
            + "    if (cur && cur.version === ver && cur.state.handler) return cur.state;\n"
            + "    var code = bytesToUtf8(b64ToBytes(codeB64));\n"
            + "    var state = { handler: null, inited: false, initedData: null };\n"
            + "    var localLx = {\n"
            + "      EVENT_NAMES: EVENT_NAMES,\n"
            + "      version: '2.0.0',\n"
            + "      env: 'mobile',\n"
            + "      currentScriptInfo: { name: key, description: '', version: ver, rawScript: '' },\n"
            + "      utils: lxUtils,\n"
            + "      request: lxRequest,\n"
            + "      on: function(ev, fn) { if (ev === 'request' && typeof fn === 'function') state.handler = fn; },\n"
            + "      send: function(ev, data) { if (ev === 'inited') { state.inited = true; state.initedData = data; } return Promise.resolve(); }\n"
            + "    };\n"
            + "    activeState = state;\n"
            + "    g.lx = window.lx = localLx;\n"
            + "    try {\n"
            + "      var fn = new Function('lx', code);\n"
            + "      fn(localLx);\n"
            + "    } finally {\n"
            + "      g.lx = window.lx = sharedLx;\n"
            + "    }\n"
            + "    scriptCache[key] = { version: ver, state: state };\n"
            + "    return state;\n"
            + "  }\n"
            + "  window.__xzHost = {\n"
            + "    resolve: function(p) {\n"
            + "      var finished = false;\n"
            + "      function reply(obj) {\n"
            + "        if (finished) return;\n"
            + "        finished = true;\n"
            + "        clearTimeout(timer);\n"
            + "        try { _xzNative.onResolveResult(p.reqKey, JSON.stringify(obj)); } catch (_) {}\n"
            + "      }\n"
            + "      var timer = setTimeout(function() {\n"
            + "        reply({ ok: false, msg: 'JS 脚本请求超时' });\n"
            + "      }, Math.max(1500, (p.timeoutMs || 15000) - 300));\n"
            + "      try {\n"
            + "        var st = getOrLoadScript(p.scriptKey, p.version, p.codeB64);\n"
            + "        if (!st || typeof st.handler !== 'function') {\n"
            + "          reply({ ok: false, msg: '该 JS 脚本未通过 lx.on(request) 注册请求处理函数' });\n"
            + "          return;\n"
            + "        }\n"
            + "        var tr = JSON.parse(p.trackJson || '{}');\n"
            + "        var id = String(tr.id || tr.songmid || '');\n"
            + "        var mi = {\n"
            + "          id: id,\n"
            + "          songmid: id,\n"
            + "          hash: id,\n"
            + "          copyrightId: id,\n"
            + "          name: String(tr.name || ''),\n"
            + "          singer: String(tr.artist || tr.singer || ''),\n"
            + "          albumName: String(tr.album || ''),\n"
            + "          interval: tr.interval || null,\n"
            + "          meta: {\n"
            + "            songId: id,\n"
            + "            albumName: String(tr.album || ''),\n"
            + "            picUrl: '',\n"
            + "            qualitys: [{ type: p.quality || '320k' }]\n"
            + "          }\n"
            + "        };\n"
            + "        var ret = st.handler({ action: 'musicUrl', source: p.source || 'tx', info: { type: p.quality || '320k', musicInfo: mi } });\n"
            + "        Promise.resolve(ret).then(function(res) {\n"
            + "          var u = (typeof res === 'string') ? res : (res && typeof res.url === 'string' ? res.url : '');\n"
            + "          u = String(u || '').trim();\n"
            + "          if (u.indexOf('http://') === 0 || u.indexOf('https://') === 0) {\n"
            + "            reply({ ok: true, url: u });\n"
            + "          } else {\n"
            + "            reply({ ok: false, msg: 'JS 音源脚本未返回有效音频直链' });\n"
            + "          }\n"
            + "        }, function(err) {\n"
            + "          reply({ ok: false, msg: (err && err.message) ? err.message : String(err || 'JS 脚本执行失败') });\n"
            + "        });\n"
            + "      } catch (e) {\n"
            + "        reply({ ok: false, msg: (e && e.message) ? e.message : String(e || 'JS 脚本异常') });\n"
            + "      }\n"
            + "    }\n"
            + "  };\n"
            + "  try { _xzNative.onHostReady(); } catch (_) {}\n"
            + "})();\n"
            + "</script></body></html>";
}
