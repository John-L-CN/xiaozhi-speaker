package com.tangbao.speaker.web;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 轻量嵌入式 HTTP/1.1 服务端：零第三方依赖，兼容 Android API 19+ 与标准 JVM。
 *
 * <p>单次短连接处理请求（Connection: close），按 {@code Content-Length} 读取请求体并限制体积，
 * 支持自定义请求头、Query 参数、Cookie 与多条 Set-Cookie 响应头。
 */
public final class HttpServer {

    public static final int DEFAULT_MAX_BODY = 2 * 1024 * 1024;
    public static final int MAX_UPLOAD_BODY = 16 * 1024 * 1024;
    public static final int MAX_BG_UPLOAD_BODY = 64 * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 15_000;

    public interface Handler {
        Response handle(Request req) throws Exception;
    }

    public static final class Request {
        public final String method;
        public final String path;
        public final String rawQuery;
        public final Map<String, String> query;
        public final Map<String, String> headers;
        public final byte[] body;
        public final String remoteAddr;

        Request(String method, String path, String rawQuery, Map<String, String> query,
                Map<String, String> headers, byte[] body, String remoteAddr) {
            this.method = method;
            this.path = path;
            this.rawQuery = rawQuery;
            this.query = query;
            this.headers = headers;
            this.body = body;
            this.remoteAddr = remoteAddr;
        }

        public String header(String name) {
            if (name == null) {
                return "";
            }
            String v = headers.get(name.toLowerCase(Locale.US));
            return v == null ? "" : v;
        }

        public String queryParam(String key, String def) {
            String v = query.get(key);
            return v == null ? def : v;
        }

        public String cookie(String name) {
            String raw = header("cookie");
            if (raw.length() == 0 || name == null || name.length() == 0) {
                return "";
            }
            String[] parts = raw.split(";");
            for (String p : parts) {
                String t = p.trim();
                int eq = t.indexOf('=');
                if (eq > 0) {
                    String k = t.substring(0, eq).trim();
                    if (name.equals(k)) {
                        return t.substring(eq + 1).trim();
                    }
                }
            }
            return "";
        }

        public String bodyText() {
            if (body == null || body.length == 0) {
                return "";
            }
            try {
                return new String(body, "UTF-8");
            } catch (Exception e) {
                return "";
            }
        }
    }

    public static final class Response {
        public final int status;
        public final String contentType;
        public final byte[] body;
        public final Map<String, String> headers = new LinkedHashMap<String, String>();
        public final List<String> setCookies = new ArrayList<String>();

        public Response(int status, String contentType, byte[] body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body == null ? new byte[0] : body;
        }

        public Response header(String k, String v) {
            if (k != null && v != null) {
                headers.put(k, v);
            }
            return this;
        }

        public Response addCookie(String cookieValue) {
            if (cookieValue != null && cookieValue.length() > 0) {
                setCookies.add(cookieValue);
            }
            return this;
        }

        public static Response text(int status, String contentType, String text) {
            byte[] data;
            try {
                data = (text == null ? "" : text).getBytes("UTF-8");
            } catch (Exception e) {
                data = new byte[0];
            }
            return new Response(status, contentType, data);
        }

        public static Response json(int status, String jsonText) {
            return text(status, "application/json; charset=utf-8",
                    jsonText == null ? "{}" : jsonText)
                    .header("Cache-Control", "no-store");
        }

        public static Response bytes(int status, String contentType, byte[] data) {
            return new Response(status, contentType, data);
        }
    }

    private final Handler handler;
    private final Object lock = new Object();
    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private Thread acceptThread;
    private volatile int boundPort = -1;

    public HttpServer(Handler handler) {
        this.handler = handler;
    }

    /**
     * 尝试绑定 preferredPort；被占用时顺延尝试最多 maxFallback 个后续端口。
     * preferredPort == 0 时由系统分配临时端口（适合测试）。
     */
    public synchronized int start(int preferredPort, int maxFallback) throws IOException {
        if (running) {
            return boundPort;
        }
        int startPort = preferredPort < 0 ? 8080 : preferredPort;
        int tries = preferredPort == 0 ? 1 : Math.max(1, maxFallback + 1);
        ServerSocket ss = null;
        IOException lastErr = null;
        for (int i = 0; i < tries; i++) {
            int cand = startPort == 0 ? 0 : startPort + i;
            if (cand > 65535) {
                break;
            }
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress("0.0.0.0", cand), 32);
                ss = s;
                break;
            } catch (IOException e) {
                lastErr = e;
            }
        }
        if (ss == null) {
            throw lastErr != null ? lastErr : new IOException("无法绑定 Web 服务端口");
        }
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running = true;

        final AtomicInteger tid = new AtomicInteger(1);
        ThreadFactory tf = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "xz-web-w" + tid.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                2, 12, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(64), tf);
        exec.allowCoreThreadTimeOut(true);
        this.pool = exec;

        Thread ac = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "xz-web-accept");
        ac.setDaemon(true);
        this.acceptThread = ac;
        ac.start();
        return this.boundPort;
    }

    public synchronized void stop() {
        running = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        boundPort = -1;
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
        Thread ac = acceptThread;
        acceptThread = null;
        if (ac != null) {
            ac.interrupt();
        }
        ExecutorService p = pool;
        pool = null;
        if (p != null) {
            p.shutdownNow();
        }
    }

    public boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    public int boundPort() {
        return boundPort;
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket ss = serverSocket;
            if (ss == null || ss.isClosed()) {
                break;
            }
            try {
                final Socket client = ss.accept();
                ExecutorService p = pool;
                if (!running || p == null || p.isShutdown()) {
                    closeQuiet(client);
                    break;
                }
                try {
                    p.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleClient(client);
                        }
                    });
                } catch (Throwable rejected) {
                    writeSimple(client, 503, "Service Busy");
                    closeQuiet(client);
                }
            } catch (IOException e) {
                if (!running) {
                    break;
                }
            }
        }
    }

    private void handleClient(Socket s) {
        try {
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = s.getOutputStream();

            String reqLine = readLine(in, 8192);
            if (reqLine == null || reqLine.length() == 0) {
                return;
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                writeResponse(out, Response.json(400, "{\"ok\":false,\"msg\":\"请求行格式错误\"}"));
                return;
            }
            String method = parts[0].trim().toUpperCase(Locale.US);
            String target = parts[1].trim();
            String path = target;
            String rawQuery = "";
            int qIdx = target.indexOf('?');
            if (qIdx >= 0) {
                path = target.substring(0, qIdx);
                rawQuery = target.substring(qIdx + 1);
            }
            if (path.length() == 0) {
                path = "/";
            }

            Map<String, String> headers = new LinkedHashMap<String, String>();
            String line;
            int headerCount = 0;
            while ((line = readLine(in, 8192)) != null && line.length() > 0) {
                if (++headerCount > 64) {
                    writeResponse(out, Response.json(400, "{\"ok\":false,\"msg\":\"请求头过多\"}"));
                    return;
                }
                int col = line.indexOf(':');
                if (col > 0) {
                    String k = line.substring(0, col).trim().toLowerCase(Locale.US);
                    String v = line.substring(col + 1).trim();
                    headers.put(k, v);
                }
            }

            int contentLen = 0;
            String cl = headers.get("content-length");
            if (cl != null && cl.length() > 0) {
                try {
                    contentLen = Integer.parseInt(cl);
                } catch (NumberFormatException e) {
                    writeResponse(out, Response.json(400, "{\"ok\":false,\"msg\":\"Content-Length 非法\"}"));
                    return;
                }
            }
            int limit = path.startsWith("/api/background/upload") ? MAX_BG_UPLOAD_BODY
                    : ((path.startsWith("/api/album/upload") || path.startsWith("/api/music/import"))
                        ? MAX_UPLOAD_BODY : DEFAULT_MAX_BODY);
            if (contentLen < 0 || contentLen > limit) {
                writeResponse(out, Response.json(413, "{\"ok\":false,\"msg\":\"请求体过大\"}"));
                return;
            }

            byte[] body = new byte[contentLen];
            int off = 0;
            while (off < contentLen) {
                int n = in.read(body, off, contentLen - off);
                if (n < 0) {
                    writeResponse(out, Response.json(400, "{\"ok\":false,\"msg\":\"请求体不完整\"}"));
                    return;
                }
                off += n;
            }

            String remote = s.getInetAddress() == null ? "" : s.getInetAddress().getHostAddress();
            Request req = new Request(method, path, rawQuery, parseQuery(rawQuery),
                    Collections.unmodifiableMap(headers), body, remote);

            Response resp;
            if ("OPTIONS".equals(method)) {
                resp = new Response(204, "text/plain; charset=utf-8", new byte[0]);
            } else {
                try {
                    resp = handler.handle(req);
                } catch (Throwable t) {
                    resp = Response.json(500, "{\"ok\":false,\"msg\":"
                            + quoteJson(t.getMessage() == null ? "服务器内部错误" : t.getMessage()) + "}");
                }
            }
            if (resp == null) {
                resp = Response.json(404, "{\"ok\":false,\"msg\":\"未找到接口\"}");
            }
            writeResponse(out, resp);
        } catch (Throwable ignored) {
        } finally {
            closeQuiet(s);
        }
    }

    private static void writeResponse(OutputStream out, Response resp) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(resp.status).append(' ').append(reason(resp.status)).append("\r\n");
        if (resp.contentType != null && resp.contentType.length() > 0) {
            sb.append("Content-Type: ").append(resp.contentType).append("\r\n");
        }
        sb.append("Content-Length: ").append(resp.body.length).append("\r\n");
        sb.append("Connection: close\r\n");
        sb.append("X-Content-Type-Options: nosniff\r\n");
        for (Map.Entry<String, String> e : resp.headers.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        for (String c : resp.setCookies) {
            sb.append("Set-Cookie: ").append(c).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes("ISO-8859-1"));
        if (resp.body.length > 0) {
            out.write(resp.body);
        }
        out.flush();
    }

    private static void writeSimple(Socket s, int status, String text) {
        try {
            writeResponse(s.getOutputStream(), Response.text(status, "text/plain; charset=utf-8", text));
        } catch (Throwable ignored) {
        }
    }

    private static String readLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                bos.write(b);
                if (bos.size() > maxLen) {
                    throw new IOException("line too long");
                }
            }
        }
        if (b == -1 && bos.size() == 0) {
            return null;
        }
        return new String(bos.toByteArray(), "ISO-8859-1");
    }

    static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (raw == null || raw.length() == 0) {
            return map;
        }
        String[] pairs = raw.split("&");
        for (String pair : pairs) {
            if (pair.length() == 0) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                k = URLDecoder.decode(k, "UTF-8");
                v = URLDecoder.decode(v, "UTF-8");
            } catch (Exception ignored) {
            }
            map.put(k, v);
        }
        return map;
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 503: return "Service Unavailable";
            default: return code >= 500 ? "Internal Server Error" : "OK";
        }
    }

    private static String quoteJson(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static void closeQuiet(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
