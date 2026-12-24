package com.tangbao.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.*;

/** 验证遥控器 API 客户端的音乐搜索→原样播放、二进制语音上传、文字模拟与 PIN 错误处理。 */
public class LanSpeakerApiTest {

    private ServerSocket server;
    private ExecutorService pool;
    private final ConcurrentLinkedQueue<String> received = new ConcurrentLinkedQueue<String>();

    @After
    public void tearDown() throws Exception {
        if (server != null) server.close();
        if (pool != null) pool.shutdownNow();
    }

    @Test
    public void musicTrackRoundTripsVerbatimAndVoiceSendsRawPcm() throws Exception {
        server = new ServerSocket(0);
        pool = Executors.newCachedThreadPool();
        final int port = server.getLocalPort();
        pool.execute(new Runnable() {
            @Override
            public void run() {
                while (!server.isClosed()) {
                    try {
                        final Socket s = server.accept();
                        pool.execute(new Runnable() {
                            @Override public void run() { handle(s); }
                        });
                    } catch (Exception e) {
                        break;
                    }
                }
            }
        });

        LanSpeakerApi api = new LanSpeakerApi("127.0.0.1", port, "1234");

        JSONObject search = api.musicSearch("晴天", "tx");
        JSONArray tracks = search.getJSONArray("tracks");
        assertEquals(1, tracks.length());
        JSONObject track = tracks.getJSONObject(0);
        assertEquals("晴天", track.getString("name"));

        api.musicPlayTrack(track, "single");
        api.sendVoicePcm(new byte[]{1, 2, 3, 4});
        api.simulateText("你好音箱");

        boolean sawPlay = false, sawPcm = false, sawText = false;
        for (String line : received) {
            if (line.startsWith("/api/music/play ")) {
                JSONObject body = new JSONObject(line.substring(line.indexOf(' ') + 1));
                assertEquals("single", body.getString("playMode"));
                JSONObject t = body.getJSONObject("track");
                assertEquals(track.getString("id"), t.getString("id"));
                assertEquals(track.getString("name"), t.getString("name"));
                assertEquals("tx", t.getString("source"));
                sawPlay = true;
            } else if (line.startsWith("/api/voice/audio len=")) {
                assertTrue(line.endsWith("len=4"));
                sawPcm = true;
            } else if (line.startsWith("/api/voice/simulate ")) {
                JSONObject b = new JSONObject(line.substring(line.indexOf(' ') + 1));
                assertEquals("你好音箱", b.getString("text"));
                sawText = true;
            }
        }
        assertTrue(sawPlay && sawPcm && sawText);
    }

    @Test
    public void wrongPinSurfaces401Exception() throws Exception {
        server = new ServerSocket(0);
        pool = Executors.newCachedThreadPool();
        final int port = server.getLocalPort();
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Socket s = server.accept();
                    handle(s);
                } catch (Exception ignored) {}
            }
        });
        LanSpeakerApi api = new LanSpeakerApi("127.0.0.1", port, "wrong");
        try {
            api.getConfig();
            fail("Expected 401 ApiException");
        } catch (LanSpeakerApi.ApiException e) {
            assertEquals(401, e.httpCode);
        }
    }

    private void handle(Socket s) {
        try {
            InputStream is = s.getInputStream();
            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            int b;
            while ((b = is.read()) >= 0) {
                hb.write(b);
                if (b == '\n') {
                    byte[] arr = hb.toByteArray();
                    int n = arr.length;
                    if (n >= 4 && arr[n - 1] == '\n' && arr[n - 2] == '\r' && arr[n - 3] == '\n' && arr[n - 4] == '\r') break;
                }
            }
            String head = new String(hb.toByteArray(), StandardCharsets.ISO_8859_1);
            String line = head.split("\r\n")[0];
            String path = line.split(" ")[1];
            String pin = "";
            int len = 0;
            for (String h : head.split("\r\n")) {
                int c = h.indexOf(':');
                if (c < 0) continue;
                if (h.substring(0, c).equalsIgnoreCase("X-Admin-Pin")) pin = h.substring(c + 1).trim();
                if (h.substring(0, c).equalsIgnoreCase("Content-Length")) len = Integer.parseInt(h.substring(c + 1).trim());
            }
            byte[] body = new byte[len];
            int off = 0;
            while (off < len) {
                int r = is.read(body, off, len - off);
                if (r < 0) break;
                off += r;
            }

            String resp;
            int code = 200;
            if (!"1234".equals(pin)) {
                code = 401;
                resp = "{\"ok\":false,\"msg\":\"未登录或密码错误\"}";
            } else if (path.startsWith("/api/music/search")) {
                resp = "{\"ok\":true,\"tracks\":[{\"id\":\"s1\",\"name\":\"晴天\",\"artist\":\"周杰伦\",\"source\":\"tx\"}]}";
            } else if (path.equals("/api/voice/audio")) {
                received.add(path + " len=" + len);
                resp = "{\"ok\":true}";
            } else {
                received.add(path + " " + new String(body, StandardCharsets.UTF_8));
                resp = "{\"ok\":true}";
            }
            byte[] rb = resp.getBytes(StandardCharsets.UTF_8);
            OutputStream os = s.getOutputStream();
            os.write(("HTTP/1.0 " + code + " OK\r\nContent-Type: application/json\r\nContent-Length: " + rb.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            os.write(rb);
            os.flush();
            s.shutdownOutput();
            while (is.read() >= 0) { /* drain */ }
            s.close();
        } catch (Exception ignored) {
            try { s.close(); } catch (Exception ignored2) {}
        }
    }
}
