package com.tangbao.cookiehelper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 与音箱内置 HTTP 后台通信的轻量客户端（纯 Java HttpURLConnection，可在 JVM 单测中直接跑）。
 */
public final class LanClient {

    public static final String DEVICE_MARKER = "tangbao-speaker";
    private static final int MAX_READ = 64 * 1024;

    private LanClient() {
    }

    public static final class ProbeResult {
        public final boolean found;
        public final boolean authRequired;
        public final String model;
        public final int httpCode;

        ProbeResult(boolean found, boolean authRequired, String model, int httpCode) {
            this.found = found;
            this.authRequired = authRequired;
            this.model = model == null ? "" : model;
            this.httpCode = httpCode;
        }
    }

    public static final class PushResult {
        public final boolean ok;
        public final int httpCode;
        public final String message;

        PushResult(boolean ok, int httpCode, String message) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.message = message == null ? "" : message;
        }
    }

    public static ProbeResult probe(String host, int port, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = open("GET", "http://" + host + ":" + port + "/api/auth/status", null, 0);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs + 300);
            int code = c.getResponseCode();
            String body = readBody(c, code);
            if (code == 200) {
                JSONObject o = parseJsonSafe(body);
                String marker = o.optString("device", "");
                // 新版音箱显式带 device=tangbao-speaker；兼容尚未升级、只有 authRequired 字段的旧音箱
                boolean isTangbao = DEVICE_MARKER.equals(marker)
                        || (!o.has("device") && o.has("authRequired") && o.has("authenticated"));
                if (isTangbao) {
                    return new ProbeResult(true, o.optBoolean("authRequired", false),
                            o.optString("model", ""), code);
                }
            }
            return new ProbeResult(false, false, "", code);
        } catch (Throwable t) {
            return new ProbeResult(false, false, "", -1);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public static PushResult pushDoubao(String host, int port, String pin, String cookie, int timeoutMs) {
        try {
            String body = new JSONObject().put("cookie", cookie).toString();
            return post(host, port, pin, "/api/doubao/tts/cookie", body, timeoutMs);
        } catch (Throwable t) {
            return new PushResult(false, -1, "构造请求失败");
        }
    }

    public static PushResult pushDeepSeek(String host, int port, String pin, String token,
                                         boolean applyProvider, int timeoutMs) {
        try {
            String body = new JSONObject()
                    .put("token", token)
                    .put("applyProvider", applyProvider)
                    .toString();
            return post(host, port, pin, "/api/deepseek/token", body, timeoutMs);
        } catch (Throwable t) {
            return new PushResult(false, -1, "构造请求失败");
        }
    }

    private static PushResult post(String host, int port, String pin, String path, String jsonBody, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = open("POST", "http://" + host + ":" + port + path, pin, 1);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs + 5000);
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(bytes.length);
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.close();
            int code = c.getResponseCode();
            String text = readBody(c, code);
            JSONObject o = parseJsonSafe(text);
            if (code >= 200 && code < 300 && o.optBoolean("ok", true)) {
                String hint = o.optString("accountHint", "");
                return new PushResult(true, code, hint.isEmpty() ? "已写入" : "已写入（" + hint + "）");
            }
            String msg = o.optString("msg", "");
            if (code == 401) {
                msg = msg.isEmpty() ? "音箱后台密码错误或未填写" : ("密码问题：" + msg);
            } else if (msg.isEmpty()) {
                msg = "HTTP " + code;
            }
            return new PushResult(false, code, msg);
        } catch (Throwable t) {
            String m = t.getMessage();
            return new PushResult(false, -1, "连接失败" + (m == null ? "" : "：" + m));
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static HttpURLConnection open(String method, String urlStr, String pin, int retries)
            throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod(method);
        c.setUseCaches(false);
        c.setRequestProperty("Accept", "application/json");
        if (pin != null && !pin.trim().isEmpty()) {
            c.setRequestProperty("X-Admin-Pin", pin.trim());
        }
        if ("POST".equals(method)) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        }
        return c;
    }

    private static JSONObject parseJsonSafe(String text) {
        try {
            return new JSONObject(text == null ? "" : text.trim());
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    private static String readBody(HttpURLConnection c, int code) {
        InputStream is = null;
        try {
            if (code >= 400) {
                is = c.getErrorStream();
            } else {
                is = c.getInputStream();
            }
        } catch (Throwable ignored) {
        }
        if (is == null) {
            try {
                is = c.getInputStream();
            } catch (Throwable ignored) {
                return "";
            }
        }
        if (is == null) return "";
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = is.read(buf)) > 0 && bos.size() < MAX_READ) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
        }
    }
}
