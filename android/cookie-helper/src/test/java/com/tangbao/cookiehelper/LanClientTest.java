package com.tangbao.cookiehelper;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.*;

/** 用裸 ServerSocket 模拟音箱后台，验证探测身份识别、PIN 头透传与两类凭据推送。 */
public class LanClientTest {

    private ServerSocket server;
    private ExecutorService pool;

    @After
    public void tearDown() throws Exception {
        if (server != null) server.close();
        if (pool != null) pool.shutdownNow();
    }

    @Test
    public void probesAndPushesCredentialsWithPin() throws Exception {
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
                            @Override
                            public void run() {
                                handleConn(s);
                            }
                        });
                    } catch (Exception e) {
                        break;
                    }
                }
            }
        });

        String host = "127.0.0.1";
        LanClient.ProbeResult pr = LanClient.probe(host, port, 2000);
        assertTrue(pr.found);
        assertTrue(pr.authRequired);
        assertEquals("LGT31", pr.model);

        // 错误 PIN -> 401 且失败
        LanClient.PushResult bad = LanClient.pushDoubao(host, port, "wrong", "sessionid=a", 2000);
        assertFalse(bad.ok);
        assertEquals("httpCode=" + bad.httpCode + " msg=" + bad.message, 401, bad.httpCode);

        // 正确 PIN -> 成功并带账号提示
        LanClient.PushResult ok = LanClient.pushDoubao(host, port, "2468", "sessionid=a; ttwid=b", 2000);
        assertTrue("pushDoubao failed: " + ok.message, ok.ok);
        assertTrue(ok.message, ok.message.contains("tester"));

        LanClient.PushResult ds = LanClient.pushDeepSeek(host, port, "2468", "tok-xyz", true, 2000);
        assertTrue("pushDeepSeek failed: " + ds.message, ds.ok);
    }

    private static void handleConn(Socket s) {
        try {
            InputStream is = s.getInputStream();
            ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
            int b;
            while ((b = is.read()) >= 0) {
                headBuf.write(b);
                if (b == '\n') {
                    byte[] arr = headBuf.toByteArray();
                    int n = arr.length;
                    if (n >= 4 && arr[n - 1] == '\n' && arr[n - 2] == '\r'
                            && arr[n - 3] == '\n' && arr[n - 4] == '\r') {
                        break;
                    }
                }
            }
            String head = new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
            String firstLine = head.split("\r\n")[0];
            String path = firstLine.split(" ")[1];
            String pin = headerValue(head, "X-Admin-Pin");
            int contentLen = 0;
            String cl = headerValue(head, "Content-Length");
            if (!cl.isEmpty()) contentLen = Integer.parseInt(cl);
            byte[] body = new byte[contentLen];
            int off = 0;
            while (off < contentLen) {
                int r = is.read(body, off, contentLen - off);
                if (r < 0) break;
                off += r;
            }

            int code = 200;
            String json;
            if (path.equals("/api/auth/status")) {
                json = "{\"ok\":true,\"device\":\"tangbao-speaker\",\"model\":\"LGT31\",\"authRequired\":true}";
            } else if (path.equals("/api/doubao/tts/cookie")) {
                if (!"2468".equals(pin)) {
                    code = 401;
                    json = "{\"ok\":false,\"msg\":\"未登录或密码错误\"}";
                } else {
                    new JSONObject(new String(body, StandardCharsets.UTF_8)).getString("cookie");
                    json = "{\"ok\":true,\"accountHint\":\"tester\"}";
                }
            } else if (path.equals("/api/deepseek/token")) {
                if (!"2468".equals(pin)) {
                    code = 401;
                    json = "{\"ok\":false,\"msg\":\"未登录或密码错误\"}";
                } else {
                    new JSONObject(new String(body, StandardCharsets.UTF_8)).getString("token");
                    json = "{\"ok\":true,\"providerApplied\":true}";
                }
            } else {
                code = 404;
                json = "{\"ok\":false}";
            }
            byte[] respBody = json.getBytes(StandardCharsets.UTF_8);
            OutputStream os = s.getOutputStream();
            os.write(("HTTP/1.0 " + code + " OK\r\nContent-Type: application/json;charset=utf-8\r\nContent-Length: "
                    + respBody.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            os.write(respBody);
            os.flush();
            // 优雅半关闭，避免未读字节触发 TCP RST 把响应冲掉
            s.shutdownOutput();
            while (is.read() >= 0) {
                // 排空客户端可能剩余的字节直到 EOF
            }
            s.close();
        } catch (Exception ignored) {
            try { s.close(); } catch (Exception ignored2) {}
        }
    }

    private static String headerValue(String head, String name) {
        for (String line : head.split("\r\n")) {
            int idx = line.indexOf(':');
            if (idx > 0 && line.substring(0, idx).equalsIgnoreCase(name)) {
                return line.substring(idx + 1).trim();
            }
        }
        return "";
    }
}
