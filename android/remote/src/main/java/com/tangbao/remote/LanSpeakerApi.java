package com.tangbao.remote;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** 智能音箱局域网 REST API 完整客户端（遥控器专用）。 */
public final class LanSpeakerApi {

    public static final class ApiException extends Exception {
        public final int httpCode;

        public ApiException(int httpCode, String message) {
            super(message);
            this.httpCode = httpCode;
        }
    }

    private final String host;
    private final int port;
    private String pin;

    public LanSpeakerApi(String host, int port, String pin) {
        this.host = host == null ? "" : host.trim();
        this.port = port > 0 ? port : 8080;
        this.pin = pin == null ? "" : pin.trim();
    }

    public void setPin(String pin) {
        this.pin = pin == null ? "" : pin.trim();
    }

    public String baseUrl() {
        return "http://" + host + ":" + port;
    }

    public JSONObject getStatus() throws ApiException {
        return req("GET", "/api/status", null, null, 10000);
    }

    public JSONObject getVisionStatus() throws ApiException {
        return req("GET", "/api/vision/status", null, null, 10000);
    }

    public JSONObject getConfig() throws ApiException {
        JSONObject o = req("GET", "/api/config", null, null, 10000);
        JSONObject c = o.optJSONObject("config");
        return c == null ? new JSONObject() : c;
    }

    public JSONObject patchConfig(JSONObject patch) throws ApiException {
        JSONObject o = req("POST", "/api/config", patch, null, 12000);
        JSONObject c = o.optJSONObject("config");
        return c == null ? new JSONObject() : c;
    }

    public JSONObject postWebConfig(JSONObject body) throws ApiException {
        return req("POST", "/api/web/config", body, null, 12000);
    }

    public JSONObject setService(boolean on) throws ApiException {
        return req("POST", "/api/service", jsonOf("on", on), null, 12000);
    }

    public JSONObject setMicMuted(boolean muted) throws ApiException {
        return req("POST", "/api/mic", jsonOf("muted", muted), null, 10000);
    }

    public JSONObject setVolumePercent(int percent) throws ApiException {
        return req("POST", "/api/volume", jsonOf("percent", percent), null, 8000);
    }

    public JSONObject selectMusicSource(String id) throws ApiException {
        return req("POST", "/api/music/sources/select", jsonOf("id", id), null, 12000);
    }

    public JSONObject importMusic(String content) throws ApiException {
        return req("POST", "/api/music/import", jsonOf("content", content), null, 30000);
    }

    public JSONObject saveMusicSource(JSONObject source) throws ApiException {
        return req("POST", "/api/music/sources", jsonOf("source", source), null, 20000);
    }

    public JSONObject toggleMusicSource(String id) throws ApiException {
        return req("POST", "/api/music/sources/toggle", jsonOf("id", id), null, 12000);
    }

    public JSONObject moveMusicSource(String id, int delta) throws ApiException {
        return req("POST", "/api/music/sources/move", jsonOf("id", id, "delta", delta), null, 12000);
    }

    public JSONObject testMusicSource(String id) throws ApiException {
        return req("POST", "/api/music/sources/test", jsonOf("id", id), null, 25000);
    }

    public JSONObject deleteMusicSource(String id) throws ApiException {
        return req("DELETE", "/api/music/sources?id=" + urlEnc(id), null, null, 15000);
    }

    public JSONObject bookTest(String baseUrl, String token) throws ApiException {
        return req("POST", "/api/book/test", jsonOf("baseUrl", baseUrl, "token", token), null, 20000);
    }

    public JSONObject bookList(String keyword, int limit) throws ApiException {
        String path = "/api/book/list?limit=" + limit + "&keyword=" + urlEnc(keyword == null ? "" : keyword);
        return req("GET", path, null, null, 20000);
    }

    public JSONObject bookPlay(JSONObject body) throws ApiException {
        return req("POST", "/api/book/play", body == null ? new JSONObject() : body, null, 25000);
    }

    /** 用当前 PIN 换取 Web 后台会话 Cookie（xz_session），失败时返回空串以便网页手动登录。 */
    public String loginForSessionCookie() {
        HttpURLConnection c = null;
        try {
            URL u = new URL(baseUrl() + "/api/auth/login");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(4000);
            c.setReadTimeout(5000);
            c.setUseCaches(false);
            c.setDoOutput(true);
            byte[] body = jsonOf("pin", pin).toString().getBytes(StandardCharsets.UTF_8);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "application/json");
            c.setFixedLengthStreamingMode(body.length);
            OutputStream os = c.getOutputStream();
            os.write(body);
            os.close();
            int code = c.getResponseCode();
            if (code >= 200 && code < 300) {
                String cookie = c.getHeaderField("Set-Cookie");
                if (cookie != null && cookie.indexOf('=') > 0) return cookie.trim();
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return "";
    }

    private static String urlEnc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    public JSONObject music(String action) throws ApiException {
        return req("POST", "/api/music/control", jsonOf("action", action), null, 10000);
    }

    public JSONObject musicSearch(String keyword, String source) throws ApiException {
        try {
            JSONObject b = new JSONObject().put("keyword", keyword);
            if (source != null && !source.isEmpty()) b.put("source", source);
            return req("POST", "/api/music/search", b, null, 20000);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(-1, "搜歌请求失败");
        }
    }

    public JSONObject musicPlayTrack(JSONObject track, String playMode) throws ApiException {
        try {
            JSONObject b = new JSONObject().put("track", track);
            if (playMode != null && !playMode.isEmpty()) b.put("playMode", playMode);
            return req("POST", "/api/music/play", b, null, 10000);
        } catch (Exception e) {
            throw new ApiException(-1, "播放歌曲请求失败");
        }
    }

    public JSONObject musicPlayQuery(String query, String source) throws ApiException {
        try {
            JSONObject b = new JSONObject().put("query", query);
            if (source != null && !source.isEmpty()) b.put("source", source);
            return req("POST", "/api/music/play", b, null, 10000);
        } catch (Exception e) {
            throw new ApiException(-1, "点唱请求失败");
        }
    }

    public JSONObject playlistSearch(String keyword, String source) throws ApiException {
        try {
            JSONObject b = new JSONObject().put("keyword", keyword).put("limit", 8);
            if (source != null && !source.isEmpty()) b.put("source", source);
            return req("POST", "/api/music/playlists/search", b, null, 20000);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(-1, "搜歌单失败");
        }
    }

    public JSONObject playlistPlay(JSONObject pl, String playMode) throws ApiException {
        try {
            JSONObject b = new JSONObject()
                    .put("id", pl.opt("id"))
                    .put("source", pl.optString("source", ""))
                    .put("name", pl.optString("name", ""))
                    .put("playMode", playMode);
            return req("POST", "/api/music/playlists/play", b, null, 25000);
        } catch (Exception e) {
            throw new ApiException(-1, "歌单播放失败");
        }
    }

    public JSONObject simulateText(String text) throws ApiException {
        return req("POST", "/api/voice/simulate", jsonOf("text", text), null, 15000);
    }

    /** 把手机录好的 16kHz PCM16 原始字节发给音箱识别并回答。 */
    public JSONObject sendVoicePcm(byte[] pcm) throws ApiException {
        return req("POST", "/api/voice/audio", null, pcm, 20000);
    }

    public JSONObject voiceAction(String action) throws ApiException {
        return req("POST", "/api/voice/action", jsonOf("action", action), null, 10000);
    }

    public JSONObject testLlm() throws ApiException {
        return req("POST", "/api/direct/test-llm", new JSONObject(), null, 30000);
    }

    public JSONObject testTts(String text) throws ApiException {
        return req("POST", "/api/direct/test-tts", jsonOf("text", text), null, 12000);
    }

    public JSONObject doubaoStatus() throws ApiException {
        return req("GET", "/api/doubao/tts/status", null, null, 15000);
    }

    public JSONObject doubaoVoices() throws ApiException {
        return req("GET", "/api/doubao/tts/voices", null, null, 15000);
    }

    public JSONObject doubaoLogout() throws ApiException {
        return req("POST", "/api/doubao/tts/logout", new JSONObject(), null, 12000);
    }

    public JSONObject setDoubaoCookie(String cookie) throws ApiException {
        return req("POST", "/api/doubao/tts/cookie", jsonOf("cookie", cookie), null, 20000);
    }

    public JSONObject pushDeepSeekToken(String token, boolean applyProvider) throws ApiException {
        try {
            JSONObject b = new JSONObject().put("token", token).put("applyProvider", applyProvider);
            return req("POST", "/api/deepseek/token", b, null, 12000);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(-1, "Token 推送失败");
        }
    }

    public JSONObject weatherRefresh() throws ApiException {
        return req("POST", "/api/weather/refresh", new JSONObject(), null, 18000);
    }

    private static JSONObject jsonOf(String key, Object val) {
        try {
            return new JSONObject().put(key, val);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONObject jsonOf(String k1, Object v1, String k2, Object v2) {
        try {
            return new JSONObject().put(k1, v1).put(k2, v2);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private JSONObject req(String method, String path, JSONObject jsonBody, byte[] rawBody, int timeoutMs)
            throws ApiException {
        if (host.isEmpty()) throw new ApiException(-1, "尚未绑定音箱");
        HttpURLConnection c = null;
        try {
            URL u = new URL(baseUrl() + path);
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(Math.min(10000, timeoutMs));
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            if (!pin.isEmpty()) c.setRequestProperty("X-Admin-Pin", pin);
            if ("POST".equals(method)) {
                c.setDoOutput(true);
                byte[] bytes;
                if (rawBody != null) {
                    bytes = rawBody;
                    c.setRequestProperty("Content-Type", "application/octet-stream");
                } else {
                    bytes = (jsonBody == null ? "{}" : jsonBody.toString()).getBytes(StandardCharsets.UTF_8);
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                }
                c.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = c.getOutputStream();
                os.write(bytes);
                os.close();
            }
            int code = c.getResponseCode();
            String text = readBody(c, code);
            JSONObject o;
            try {
                o = new JSONObject(text == null ? "" : text.trim());
            } catch (Throwable t) {
                o = new JSONObject();
            }
            if (code >= 200 && code < 300 && o.optBoolean("ok", true)) {
                return o;
            }
            String msg = o.optString("msg", "");
            if (msg.isEmpty()) msg = o.optString("reply", "");
            if (msg.isEmpty()) {
                if (code == 401) msg = "音箱后台密码错误或未填写";
                else msg = "HTTP " + code;
            }
            throw new ApiException(code, msg);
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            String m = t.getMessage();
            throw new ApiException(-1, "连接音箱失败" + (m == null ? "" : "：" + m));
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String readBody(HttpURLConnection c, int code) {
        InputStream is = null;
        try {
            is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        } catch (Throwable ignored) {
        }
        if (is == null) {
            try { is = c.getInputStream(); } catch (Throwable ignored) { return ""; }
        }
        if (is == null) return "";
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0 && bos.size() < 1024 * 1024) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
        }
    }
}
