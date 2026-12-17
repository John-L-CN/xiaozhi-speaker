package com.xiaozhi.speaker.lyrics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * 纯 Java 的歌词获取器。
 *
 * <p>取词顺序：
 * <ol>
 *   <li>已配置的洛雪聚合 API：{@code {music.base}/lyric?source=...&songId=...}（精确匹配当前曲目，
 *       服务未实现该接口或失败会自动跳过）；</li>
 *   <li>QQ 音乐公开搜索 + 歌词接口（按歌名/歌手/时长打分，避免把翻唱或同名曲的歌词套错）；</li>
 *   <li>网易云音乐公开搜索 + 歌词接口，作为最后的兜底。</li>
 * </ol>
 *
 * <p>只依赖 {@code org.json} 与 JDK 自带 HTTP 实现，便于在 JVM 单元测试中验证匹配逻辑。
 */
public final class LyricsRepository {

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final int MAX_BODY_CHARS = 1_000_000;

    private LyricsRepository() {
    }

    /**
     * 获取一首歌的 LRC 歌词。任何网络/解析失败都返回空列表，不会抛出异常。
     *
     * @param name      歌名
     * @param artist    歌手（可为空）
     * @param source    平台标识（tx/wy/kw/kg/mg/direct）
     * @param trackId   当前音源里的歌曲 ID
     * @param interval  时长（"mm:ss" 或秒数，可空）
     * @param baseUrl   洛雪聚合 API 根地址（可空）
     * @param apiKey    X-Request-Key（可空）
     * @param timeoutMs 单次请求超时，内部限制在 2.5~6 秒
     */
    public static List<LrcLine> fetch(String name, String artist, String source, String trackId,
                                      String interval, String baseUrl, String apiKey, int timeoutMs) {
        String title = clean(name);
        String singer = clean(artist);
        if (title.length() == 0) {
            return Collections.emptyList();
        }
        int timeout = Math.max(2500, Math.min(6000, timeoutMs));
        int wantedSec = parseIntervalSec(interval);

        // 1) 配置的聚合源：当前曲目的 ID 最准确，但老服务可能没有 /lyric 接口
        String base = clean(baseUrl);
        String id = clean(trackId);
        if (base.length() > 0 && id.length() > 0) {
            List<LrcLine> fromApi = fetchFromLxApi(base, clean(apiKey), title, singer, source, id, timeout);
            if (!fromApi.isEmpty()) {
                return fromApi;
            }
        }

        // 2) QQ 音乐
        List<LrcLine> fromQq = fetchFromQq(title, singer, wantedSec, timeout);
        if (!fromQq.isEmpty()) {
            return fromQq;
        }

        // 3) 网易云兜底
        return fetchFromNetease(title, singer, wantedSec, timeout);
    }

    // ---------------------------------------------------------------- 聚合 API

    private static List<LrcLine> fetchFromLxApi(String base, String apiKey, String name, String artist,
                                                String source, String id, int timeoutMs) {
        String root = base.trim();
        while (root.endsWith("/")) {
            root = root.substring(0, root.length() - 1);
        }
        if (!isHttpUrl(root)) {
            return Collections.emptyList();
        }
        String url = root + "/lyric?source=" + enc(source)
                + "&songId=" + enc(id) + "&id=" + enc(id)
                + "&songmid=" + enc(id) + "&hash=" + enc(id)
                + "&name=" + enc(name) + "&singer=" + enc(artist);
        HttpBody resp = httpGet(url, root + "/", apiKey, timeoutMs);
        if (resp == null || resp.code != 200) {
            return Collections.emptyList();
        }
        return parseLyricPayload(resp.body);
    }

    private static List<LrcLine> parseLyricPayload(String raw) {
        String text = clean(raw);
        if (text.length() == 0) {
            return Collections.emptyList();
        }
        if (text.charAt(0) == '{' || text.charAt(0) == '[' || text.charAt(0) == '(') {
            String lyric = findLyricField(text);
            if (lyric != null && lyric.trim().length() > 0) {
                return LrcParser.parse(lyric);
            }
        }
        return LrcParser.parse(text);
    }

    private static String findLyricField(String raw) {
        JSONObject obj = parseObject(raw);
        if (obj == null) {
            return null;
        }
        String direct = optString(obj, "lyric");
        if (direct.length() > 0) {
            return direct;
        }
        String lx = optString(obj, "lxlyric");
        if (lx.length() > 0) {
            return lx;
        }
        Object lrc = obj.opt("lrc");
        if (lrc instanceof JSONObject) {
            String s = optString((JSONObject) lrc, "lyric");
            if (s.length() > 0) {
                return s;
            }
        } else if (lrc instanceof String && ((String) lrc).trim().length() > 0) {
            return (String) lrc;
        }
        Object data = obj.opt("data");
        if (data instanceof JSONObject) {
            JSONObject d = (JSONObject) data;
            String s = optString(d, "lyric");
            if (s.length() > 0) {
                return s;
            }
            Object nested = d.opt("lrc");
            if (nested instanceof JSONObject) {
                s = optString((JSONObject) nested, "lyric");
                if (s.length() > 0) {
                    return s;
                }
            }
        } else if (data instanceof String && ((String) data).trim().length() > 0) {
            String s = (String) data;
            if (s.trim().charAt(0) == '{') {
                String nested = findLyricField(s);
                if (nested != null) {
                    return nested;
                }
            }
            if (s.contains("[")) {
                return s;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- QQ 音乐

    private static List<LrcLine> fetchFromQq(String name, String artist, int wantedSec, int timeoutMs) {
        String keyword = (name + " " + artist).trim();
        String searchUrl = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?n=8&w="
                + enc(keyword) + "&format=json&cr=1&new_json=1";
        HttpBody resp = httpGet(searchUrl, "https://y.qq.com/", null, timeoutMs);
        if (resp == null || resp.code != 200) {
            return Collections.emptyList();
        }
        JSONObject root = parseObject(resp.body);
        if (root == null) {
            return Collections.emptyList();
        }
        JSONObject data = root.optJSONObject("data");
        JSONObject song = data == null ? null : data.optJSONObject("song");
        JSONArray list = song == null ? null : song.optJSONArray("list");
        if (list == null) {
            return Collections.emptyList();
        }

        String bestMid = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String mid = optString(item, "mid");
            if (mid.length() == 0) {
                mid = optString(item, "songmid");
            }
            String candName = optString(item, "name");
            if (candName.length() == 0) {
                candName = optString(item, "title");
            }
            if (mid.length() == 0 || candName.length() == 0) {
                continue;
            }
            String candArtist = joinSingers(item.optJSONArray("singer"));
            if (candArtist.length() == 0) {
                candArtist = joinSingers(item.optJSONArray("ar"));
            }
            if (candArtist.length() == 0) {
                candArtist = optString(item, "singername");
            }
            int candSec = item.optInt("interval", 0);
            int score = scoreCandidate(name, artist, candName, candArtist, wantedSec, candSec);
            if (score > bestScore) {
                bestScore = score;
                bestMid = mid;
            }
        }
        if (bestMid == null || bestScore <= 0) {
            return Collections.emptyList();
        }
        String lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid="
                + enc(bestMid) + "&format=json&nobase64=1";
        HttpBody lr = httpGet(lyricUrl, "https://y.qq.com/portal/player.html", null, timeoutMs);
        if (lr == null || lr.code != 200) {
            return Collections.emptyList();
        }
        JSONObject lo = parseObject(lr.body);
        if (lo == null) {
            return Collections.emptyList();
        }
        String lyric = optString(lo, "lyric");
        if (lyric.length() == 0) {
            lyric = optString(lo, "klyric");
        }
        return LrcParser.parse(lyric);
    }

    private static String joinSingers(JSONArray arr) {
        if (arr == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s == null) {
                continue;
            }
            String n = optString(s, "name");
            if (n.length() > 0) {
                if (sb.length() > 0) {
                    sb.append('/');
                }
                sb.append(n);
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 网易云

    private static List<LrcLine> fetchFromNetease(String name, String artist, int wantedSec, int timeoutMs) {
        String keyword = (name + " " + artist).trim();
        String searchUrl = "https://music.163.com/api/search/get/web?s=" + enc(keyword)
                + "&type=1&limit=10&offset=0";
        HttpBody resp = httpGet(searchUrl, "https://music.163.com/", null, timeoutMs);
        if (resp == null || resp.code != 200) {
            return Collections.emptyList();
        }
        JSONObject root = parseObject(resp.body);
        if (root == null) {
            return Collections.emptyList();
        }
        JSONObject result = root.optJSONObject("result");
        JSONArray songs = result == null ? null : result.optJSONArray("songs");
        if (songs == null) {
            return Collections.emptyList();
        }

        String bestId = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < songs.length(); i++) {
            JSONObject item = songs.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String id = optString(item, "id");
            String candName = optString(item, "name");
            if (id.length() == 0 || candName.length() == 0) {
                continue;
            }
            String candArtist = joinSingers(item.optJSONArray("artists"));
            if (candArtist.length() == 0) {
                candArtist = joinSingers(item.optJSONArray("ar"));
            }
            int candSec = (int) Math.round(item.optDouble("duration", 0d) / 1000d);
            int score = scoreCandidate(name, artist, candName, candArtist, wantedSec, candSec);
            if (score > bestScore) {
                bestScore = score;
                bestId = id;
            }
        }
        if (bestId == null || bestScore <= 0) {
            return Collections.emptyList();
        }
        String lyricUrl = "https://music.163.com/api/song/lyric?id=" + enc(bestId)
                + "&lv=-1&kv=-1&tv=-1";
        HttpBody lr = httpGet(lyricUrl, "https://music.163.com/", null, timeoutMs);
        if (lr == null || lr.code != 200) {
            return Collections.emptyList();
        }
        JSONObject lo = parseObject(lr.body);
        if (lo == null) {
            return Collections.emptyList();
        }
        JSONObject lrc = lo.optJSONObject("lrc");
        return LrcParser.parse(lrc == null ? "" : optString(lrc, "lyric"));
    }

    // ---------------------------------------------------------------- 匹配打分

    /**
     * 给候选项打分：歌名匹配是前提，歌手不匹配直接淘汰，时长用于在多个同名版本里择优。
     * 返回 negative 表示不采用。
     */
    static int scoreCandidate(String wantedTitle, String wantedArtist, String candidateTitle,
                              String candidateArtist, int wantedSec, int candidateSec) {
        String wt = normalizeTitle(wantedTitle);
        String ct = normalizeTitle(candidateTitle);
        if (wt.length() == 0 || ct.length() == 0) {
            return -1;
        }
        int score;
        if (wt.equals(ct)) {
            score = 10;
        } else if (wt.length() >= 2 && ct.length() >= 2
                && (wt.contains(ct) || ct.contains(wt))) {
            score = 5;
        } else {
            return -1;
        }

        String wa = normalizeArtist(wantedArtist);
        if (wa.length() == 0) {
            score += 2;
        } else if (artistMatches(wa, normalizeArtist(candidateArtist))) {
            score += 8;
        } else {
            return -1;
        }

        if (wantedSec > 0 && candidateSec > 0) {
            int diff = Math.abs(wantedSec - candidateSec);
            if (diff <= 2) {
                score += 3;
            } else if (diff <= 5) {
                score += 1;
            } else if (diff > 25) {
                score -= 3;
            }
        }
        return score;
    }

    private static boolean artistMatches(String wanted, String candidate) {
        if (wanted.length() == 0 || candidate.length() == 0) {
            return false;
        }
        if (wanted.equals(candidate) || wanted.contains(candidate) || candidate.contains(wanted)) {
            return true;
        }
        String[] wa = splitArtists(wanted);
        String[] ca = splitArtists(candidate);
        for (String a : wa) {
            if (a.length() < 2) {
                continue;
            }
            for (String b : ca) {
                if (b.length() >= 2 && (a.equals(b) || a.contains(b) || b.contains(a))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String[] splitArtists(String norm) {
        return norm.split("[,，、&;；/|]+");
    }

    /** 去掉括号内的版本说明（Live/伴奏/Cover 等），只保留用于匹配的主体歌名。 */
    static String normalizeTitle(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.toLowerCase(Locale.ROOT);
        String prev;
        do {
            prev = s;
            s = s.replaceAll("[(（\\[【].*?[)）\\]】]", " ");
        } while (!s.equals(prev));
        return keepLettersAndDigits(s);
    }

    static String normalizeArtist(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.toLowerCase(Locale.ROOT);
        // 括号里的"原唱：xxx"不是歌手本身，去掉后保留真正的歌手名
        String prev;
        do {
            prev = s;
            s = s.replaceAll("[(（\\[【].*?[)）\\]】]", " ");
        } while (!s.equals(prev));
        s = s.replaceAll("\\b(feat\\.?|ft\\.?|featuring)\\b", " ");
        String[] parts = s.split("[,，、&;；/|]+");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String n = keepLettersAndDigits(part);
            if (n.length() > 0) {
                if (sb.length() > 0) {
                    sb.append('/');
                }
                sb.append(n);
            }
        }
        return sb.toString();
    }

    private static String keepLettersAndDigits(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static int parseIntervalSec(String interval) {
        String s = clean(interval);
        if (s.length() == 0) {
            return 0;
        }
        try {
            if (s.contains(":")) {
                String[] p = s.split(":");
                if (p.length == 2) {
                    return Integer.parseInt(p[0].trim()) * 60 + Integer.parseInt(p[1].trim());
                }
                if (p.length == 3) {
                    return Integer.parseInt(p[0].trim()) * 3600
                            + Integer.parseInt(p[1].trim()) * 60 + Integer.parseInt(p[2].trim());
                }
            }
            return (int) Math.round(Double.parseDouble(s));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- HTTP / JSON 工具

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    private static String optString(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return "";
        }
        Object v = o.opt(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static JSONObject parseObject(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.length() == 0) {
            return null;
        }
        int start = t.indexOf('{');
        int end = t.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return new JSONObject(t.substring(start, end + 1));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isHttpUrl(String s) {
        String u = s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
        return (u.startsWith("http://") || u.startsWith("https://")) && u.length() > 8;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static HttpBody httpGet(String url, String referer, String apiKey, int timeoutMs) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", "application/json,text/plain,*/*");
            if (referer != null && referer.length() > 0) {
                conn.setRequestProperty("Referer", referer);
            }
            if (apiKey != null && apiKey.length() > 0) {
                conn.setRequestProperty("X-Request-Key", apiKey);
            }
            int code = conn.getResponseCode();
            in = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) {
                return new HttpBody(code, "");
            }
            if ("gzip".equalsIgnoreCase(conn.getContentEncoding())) {
                in = new GZIPInputStream(in);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BODY_CHARS) {
                    break;
                }
                bos.write(buf, 0, n);
            }
            return new HttpBody(code, new String(bos.toByteArray(), "UTF-8"));
        } catch (Throwable ignored) {
            return null;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static final class HttpBody {
        final int code;
        final String body;

        HttpBody(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }
    }
}
