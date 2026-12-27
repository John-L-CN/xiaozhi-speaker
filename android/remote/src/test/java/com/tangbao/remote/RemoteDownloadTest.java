package com.tangbao.remote;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

import static org.junit.Assert.*;

public class RemoteDownloadTest {

    private static String hexSha(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    /** 极简一次性本地 HTTP/1.1 服务（纯 java.net/java.io，兼容 Android 单测编译类路径）。 */
    private static final class MiniHttp implements AutoCloseable {
        final ServerSocket server;
        final byte[] payload;
        final Thread worker;
        volatile boolean running = true;

        MiniHttp(final byte[] payload) throws IOException {
            this.payload = payload;
            this.server = new ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
            this.worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (running) {
                        Socket s;
                        try {
                            s = server.accept();
                        } catch (IOException e) {
                            return;
                        }
                        handleOne(s);
                    }
                }
            }, "mini-http-test");
            worker.setDaemon(true);
            worker.start();
        }

        private void handleOne(Socket s) {
            try {
                InputStream in = s.getInputStream();
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                int matched = 0;
                while (matched < 4) {
                    int b = in.read();
                    if (b < 0) break;
                    head.write(b);
                    if ((matched == 0 || matched == 2) && b == '\r') matched++;
                    else if ((matched == 1 || matched == 3) && b == '\n') matched++;
                    else matched = (b == '\r') ? 1 : 0;
                    if (head.size() > 16384) break;
                }
                String line = new String(head.toByteArray(), "ISO-8859-1").split("\r\n")[0];
                String[] parts = line.split(" ");
                String path = parts.length > 1 ? parts[1] : "/";
                byte[] body = "/apk".equals(path) ? payload : new byte[0];
                String status = "/apk".equals(path) ? "200 OK" : "404 Not Found";
                OutputStream out = s.getOutputStream();
                String hdr = "HTTP/1.1 " + status + "\r\nContent-Length: " + body.length
                        + "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes("ISO-8859-1"));
                out.write(body);
                out.flush();
            } catch (IOException ignored) {
            } finally {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        @Override
        public void close() {
            running = false;
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Test
    public void downloadsWithMatchingDigestAndRejectsWrongDigest() throws Exception {
        byte[] payload = new byte[100000];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 + 7);
        String sha = hexSha(payload);

        MiniHttp server = new MiniHttp(payload);
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "remote-ota-test-" + System.nanoTime());
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("cannot create temp dir");
        }
        try {
            String base = server.baseUrl();
            File part = new File(dir, "a.apk.part");
            File out = new File(dir, "a.apk");

            RemoteDownload.downloadVerified(new URL(base + "/apk"), part, out, payload.length, sha, null);
            assertTrue(out.isFile());
            assertFalse(part.exists());
            assertEquals(sha, RemoteDownload.sha256(out));
            assertEquals(payload.length, out.length());

            File outBad = new File(dir, "bad.apk");
            try {
                RemoteDownload.downloadVerified(new URL(base + "/apk"), part, outBad, payload.length,
                        "0000000000000000000000000000000000000000000000000000000000000000", null);
                fail("wrong sha256 must fail");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("SHA-256"));
            }
            assertFalse(outBad.exists());
            assertFalse(part.exists());

            try {
                RemoteDownload.downloadVerified(new URL(base + "/apk"), part, outBad, payload.length + 1,
                        sha, null);
                fail("wrong size must fail");
            } catch (IOException expected) {
            }
            assertFalse(part.exists());

            File missingOut = new File(dir, "missing.apk");
            try {
                RemoteDownload.downloadVerified(new URL(base + "/404"), part, missingOut, payload.length, sha, null);
                fail("404 must fail");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("404"));
            }
            assertFalse(missingOut.exists());
        } finally {
            server.close();
        }
    }

    @Test
    public void sha256OfKnownAsciiIsCorrect() throws Exception {
        File f = File.createTempFile("sha-test", ".bin");
        FileOutputStream fos = new FileOutputStream(f);
        fos.write(new byte[]{'a', 'b', 'c'});
        fos.close();
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                RemoteDownload.sha256(f));
        f.delete();
    }
}
