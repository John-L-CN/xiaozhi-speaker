package com.tangbao.speaker.web;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import static org.junit.Assert.*;

/**
 * Web 后台基础设施 JVM 单元测试：嵌入式 HTTP 服务器、PIN 会话鉴权、配置校验与脱敏。
 */
public class WebServerTest {

    private HttpServer server;

    @After
    public void tearDown() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    @Test
    public void httpServerHandlesMethodsQueryAndLimits() throws Exception {
        server = new HttpServer(new HttpServer.Handler() {
            @Override
            public HttpServer.Response handle(HttpServer.Request req) {
                if ("/echo".equals(req.path)) {
                    return HttpServer.Response.json(200,
                            "{\"method\":" + JSONObject.quote(req.method)
                                    + ",\"q\":" + JSONObject.quote(req.queryParam("q", ""))
                                    + ",\"body\":" + JSONObject.quote(req.bodyText()) + "}");
                }
                return HttpServer.Response.json(404, "{\"ok\":false}");
            }
        });
        int port = server.start(0, 0);
        assertTrue(port > 0);

        Resp r1 = call("POST", "http://127.0.0.1:" + port + "/echo?q=%E4%B8%AD%E6%96%87",
                "{\"hello\":\"世界\"}", null, null);
        assertEquals(200, r1.code);
        JSONObject j1 = new JSONObject(r1.body);
        assertEquals("POST", j1.getString("method"));
        assertEquals("中文", j1.getString("q"));
        assertTrue(j1.getString("body").contains("世界"));

        Resp r2 = call("GET", "http://127.0.0.1:" + port + "/missing", null, null, null);
        assertEquals(404, r2.code);

        Resp rPatch = call("PATCH", "http://127.0.0.1:" + port + "/echo?q=patch", "{\"a\":1}", null, null);
        assertEquals(200, rPatch.code);
        assertEquals("PATCH", new JSONObject(rPatch.body).getString("method"));

        Resp rDel = call("DELETE", "http://127.0.0.1:" + port + "/echo?id=9", null, null, null);
        assertEquals(200, rDel.code);
        assertEquals("DELETE", new JSONObject(rDel.body).getString("method"));

        Resp rOpt = call("OPTIONS", "http://127.0.0.1:" + port + "/echo", null, null, null);
        assertEquals(204, rOpt.code);

        Resp rBig = callRawOversized("http://127.0.0.1:" + port + "/echo",
                HttpServer.DEFAULT_MAX_BODY + 16);
        assertEquals(413, rBig.code);
    }

    @Test
    public void authEnforcesPinCookieAndInvalidatesOnChange() throws Exception {
        final WebAuth auth = new WebAuth();
        assertFalse(auth.isAuthRequired());
        auth.setPin("2468");
        assertTrue(auth.isAuthRequired());

        server = new HttpServer(new HttpServer.Handler() {
            @Override
            public HttpServer.Response handle(HttpServer.Request req) throws Exception {
                if (!auth.isPublicPath(req.path) && !auth.isAuthorized(req)) {
                    return HttpServer.Response.json(401, "{\"ok\":false}");
                }
                if ("/api/auth/login".equals(req.path)) {
                    JSONObject b = new JSONObject(req.bodyText());
                    WebAuth.LoginResult r = auth.login(b.optString("pin", ""));
                    if (r.locked) {
                        return HttpServer.Response.json(429, "{\"ok\":false}");
                    }
                    if (!r.ok) {
                        return HttpServer.Response.json(401, "{\"ok\":false}");
                    }
                    return HttpServer.Response.json(200, "{\"ok\":true}")
                            .addCookie(auth.buildSetCookie(r.token));
                }
                if ("/api/auth/logout".equals(req.path)) {
                    auth.logout(req);
                    return HttpServer.Response.json(200, "{\"ok\":true}")
                            .addCookie(auth.buildClearCookie());
                }
                if ("/api/config".equals(req.path)) {
                    return HttpServer.Response.json(200, "{\"ok\":true}");
                }
                return HttpServer.Response.text(200, "text/html", "<html>ok</html>");
            }
        });
        int port = server.start(0, 0);
        String base = "http://127.0.0.1:" + port;

        // 静态页面始终放行
        assertEquals(200, call("GET", base + "/", null, null, null).code);
        // 未登录访问受保护 API -> 401
        assertEquals(401, call("GET", base + "/api/config", null, null, null).code);
        // 支持 X-Admin-Pin 请求头直接调用
        assertEquals(200, call("GET", base + "/api/config", null, null, "2468").code);
        // 错误密码
        assertEquals(401, call("POST", base + "/api/auth/login", "{\"pin\":\"0000\"}", null, null).code);

        // 正确登录拿 Cookie
        Resp login = call("POST", base + "/api/auth/login", "{\"pin\":\"2468\"}", null, null);
        assertEquals(200, login.code);
        assertNotNull(login.cookie);
        String cookiePair = login.cookie.split(";")[0];

        assertEquals(200, call("GET", base + "/api/config", null, cookiePair, null).code);

        // 修改密码立即吊销旧 Cookie
        auth.setPin("9999");
        assertEquals(401, call("GET", base + "/api/config", null, cookiePair, null).code);

        // 新密码登录后再登出
        Resp login2 = call("POST", base + "/api/auth/login", "{\"pin\":\"9999\"}", null, null);
        String cookiePair2 = login2.cookie.split(";")[0];
        assertEquals(200, call("GET", base + "/api/config", null, cookiePair2, null).code);
        assertEquals(200, call("POST", base + "/api/auth/logout", "{}", cookiePair2, null).code);
        assertEquals(401, call("GET", base + "/api/config", null, cookiePair2, null).code);

        // 连续 5 次输错触发限流锁定
        for (int i = 0; i < 5; i++) {
            assertEquals(401, call("POST", base + "/api/auth/login", "{\"pin\":\"bad\"}", null, null).code);
        }
        assertEquals(429, call("POST", base + "/api/auth/login", "{\"pin\":\"9999\"}", null, null).code);
    }

    @Test
    public void configHelperSanitizesMasksAndProtectsFilenames() throws Exception {
        JSONObject cur = new JSONObject("{\"weather\":{\"city\":\"北京\",\"lat\":39.9,\"lon\":116.4},"
                + "\"web\":{\"enabled\":true,\"port\":8080,\"pin\":\"1234\",\"showHint\":true}}");
        JSONObject patch = new JSONObject("{"
                + "\"wake\":{\"sensitivity\":1.5,\"cooldownMs\":10},"
                + "\"dialog\":{\"bargeIn\":\"unknown\",\"followupMs\":99999,\"bargeRatio\":0.2},"
                + "\"weather\":{\"city\":\"上海\"},"
                + "\"web\":{\"port\":9999,\"pin\":\"hack\"}"
                + "}");

        JSONObject clean = WebConfigHelper.sanitizePatch(patch, cur);
        assertFalse(clean.has("web"));
        assertEquals(1.0, clean.getJSONObject("wake").getDouble("sensitivity"), 1e-6);
        assertEquals(0.52, clean.getJSONObject("wake").getDouble("threshold"), 1e-6);
        assertEquals(200, clean.getJSONObject("wake").getInt("cooldownMs"));
        assertEquals("keyword", clean.getJSONObject("dialog").getString("bargeIn"));
        assertEquals(12000, clean.getJSONObject("dialog").getInt("followupMs"));
        assertEquals(1.15, clean.getJSONObject("dialog").getDouble("bargeRatio"), 1e-6);
        assertEquals(0.0, clean.getJSONObject("weather").getDouble("lat"), 1e-6);
        assertEquals(0.0, clean.getJSONObject("weather").getDouble("lon"), 1e-6);

        JSONObject masked = WebConfigHelper.maskConfigForRead(cur);
        assertEquals("", masked.getJSONObject("web").getString("pin"));
        assertTrue(masked.getJSONObject("web").getBoolean("hasPin"));

        String safe = WebConfigHelper.safeUploadFileName("../../etc/passwd");
        assertFalse(safe.contains("/"));
        assertFalse(safe.contains(".."));
        assertTrue(safe.endsWith(".jpg"));
        assertEquals("家庭合影.png", WebConfigHelper.safeUploadFileName("/tmp/家庭合影.png"));
    }

    @Test
    public void weatherCityChangeDiscardsOnlyUneditedIpCoordinates() throws Exception {
        JSONObject old = new JSONObject().put("weather", new JSONObject()
                .put("city", "杭州").put("lat", 30.27).put("lon", 120.15));
        JSONObject form = new JSONObject(old.toString());
        form.getJSONObject("weather").put("city", "义乌市");
        JSONObject city = WebConfigHelper.sanitizePatch(form, old).getJSONObject("weather");
        assertEquals(0, city.getDouble("lat"), 0);
        assertEquals(0, city.getDouble("lon"), 0);
        form.getJSONObject("weather").put("lat", 29.31).put("lon", 120.07);
        JSONObject manual = WebConfigHelper.sanitizePatch(form, old).getJSONObject("weather");
        assertEquals(29.31, manual.getDouble("lat"), 0);
        assertEquals(120.07, manual.getDouble("lon"), 0);
        assertEquals(30.27, WebConfigHelper.sanitizePatch(old, old)
                .getJSONObject("weather").getDouble("lat"), 0);
    }

    @Test
    public void wakeLevelPatchDerivesAllEngineFields() throws Exception {
        JSONObject cur = new JSONObject("{}");
        JSONObject patch = new JSONObject("{\"wake\":{\"level\":\"sensitive\",\"kwsThreshold\":0.5},"
                + "\"dialog\":{\"bargeIn\":\"auto\"}}");
        JSONObject clean = WebConfigHelper.sanitizePatch(patch, cur);
        JSONObject wake = clean.getJSONObject("wake");
        assertEquals("sensitive", wake.getString("level"));
        assertEquals(0.85, wake.getDouble("sensitivity"), 1e-6);
        assertEquals(0.553, wake.getDouble("threshold"), 1e-3);
        assertEquals(0.12, wake.getDouble("kwsThreshold"), 1e-3);
        assertEquals(2.5, wake.getDouble("kwsScore"), 1e-6);
        assertEquals("auto", clean.getJSONObject("dialog").getString("bargeIn"));

        // 未知档位被丢弃，不留下非法值
        JSONObject bad = new JSONObject("{\"wake\":{\"level\":\"loudest\"}}");
        JSONObject c2 = WebConfigHelper.sanitizePatch(bad, cur);
        assertFalse(c2.getJSONObject("wake").has("level"));
    }

    private static final class Resp {
        final int code;
        final String body;
        final String cookie;

        Resp(int code, String body, String cookie) {
            this.code = code;
            this.body = body;
            this.cookie = cookie;
        }
    }

    private static Resp call(String method, String urlStr, String body, String cookie, String pinHeader)
            throws Exception {
        if ("PATCH".equals(method)) {
            return callRawPatch(urlStr, body);
        }
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        if (cookie != null) {
            c.setRequestProperty("Cookie", cookie);
        }
        if (pinHeader != null) {
            c.setRequestProperty("X-Admin-Pin", pinHeader);
        }
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = "";
        if (is != null) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            text = new String(bos.toByteArray(), "UTF-8");
            is.close();
        }
        return new Resp(code, text, c.getHeaderField("Set-Cookie"));
    }

    /** Java HttpURLConnection 默认拒绝 PATCH 方法，测试用裸 Socket 发 PATCH 请求验证服务端路由。 */
    private static Resp callRawPatch(String urlStr, String body) throws Exception {
        URL u = new URL(urlStr);
        byte[] payload = (body == null ? "" : body).getBytes("UTF-8");
        java.net.Socket s = new java.net.Socket(u.getHost(), u.getPort());
        try {
            s.setSoTimeout(3000);
            OutputStream os = s.getOutputStream();
            String path = u.getPath() + (u.getQuery() == null ? "" : "?" + u.getQuery());
            String req = "PATCH " + path + " HTTP/1.1\r\n"
                    + "Host: " + u.getHost() + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + payload.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            os.write(req.getBytes("ISO-8859-1"));
            os.write(payload);
            os.flush();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            InputStream is = s.getInputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            String raw = new String(bos.toByteArray(), "UTF-8");
            int sep = raw.indexOf("\r\n\r\n");
            String head = sep > 0 ? raw.substring(0, sep) : raw;
            String respBody = sep > 0 ? raw.substring(sep + 4) : "";
            int status = Integer.parseInt(head.split("\r\n")[0].split(" ")[1]);
            return new Resp(status, respBody, null);
        } finally {
            s.close();
        }
    }

    /** 发送声明了超大 Content-Length 的请求，验证服务器立即返回 413 而不读入超限请求体。 */
    private static Resp callRawOversized(String urlStr, int declaredLen) throws Exception {
        URL u = new URL(urlStr);
        java.net.Socket s = new java.net.Socket(u.getHost(), u.getPort());
        try {
            s.setSoTimeout(3000);
            OutputStream os = s.getOutputStream();
            String path = u.getPath();
            String req = "POST " + path + " HTTP/1.1\r\n"
                    + "Host: " + u.getHost() + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + declaredLen + "\r\n"
                    + "Connection: close\r\n\r\n";
            os.write(req.getBytes("ISO-8859-1"));
            os.flush();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            InputStream is = s.getInputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            String raw = new String(bos.toByteArray(), "UTF-8");
            int sep = raw.indexOf("\r\n\r\n");
            String head = sep > 0 ? raw.substring(0, sep) : raw;
            String respBody = sep > 0 ? raw.substring(sep + 4) : "";
            int status = Integer.parseInt(head.split("\r\n")[0].split(" ")[1]);
            return new Resp(status, respBody, null);
        } finally {
            s.close();
        }
    }
}
