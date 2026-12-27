package com.tangbao.remote;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/** 纯 JDK 的 APK 下载与摘要校验（先写 .part，大小/SHA-256 通过后再改名为正式文件），可在 JVM 单测。 */
public final class RemoteDownload {

    public interface Progress {
        void onProgress(long doneBytes, long totalBytes);
    }

    private RemoteDownload() {
    }

    public static void downloadVerified(URL url, File part, File out, long expectedSize,
                                        String expectedSha256, Progress progress) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) url.openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "tangbao-remote-ota/1.0");
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IOException("下载返回 HTTP " + code);
            }
            long total = expectedSize > 0L ? expectedSize : c.getContentLengthLong();
            long written = 0L;
            InputStream in = c.getInputStream();
            FileOutputStream fos = new FileOutputStream(part);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    written += n;
                    if (expectedSize > 0L && written > expectedSize) {
                        throw new IOException("下载内容超过预期大小");
                    }
                    if (progress != null) {
                        progress.onProgress(written, total);
                    }
                }
                fos.flush();
            } finally {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            if (written == 0L || (expectedSize > 0L && written != expectedSize)) {
                throw new IOException("下载大小不一致：" + written + " / " + expectedSize);
            }
            if (expectedSha256 != null && !expectedSha256.trim().isEmpty()) {
                String actual = sha256(part);
                if (!actual.equalsIgnoreCase(expectedSha256.trim())) {
                    throw new IOException("安装包 SHA-256 校验失败");
                }
            }
            if (out.isFile() && !out.delete()) {
                throw new IOException("无法替换旧安装包文件");
            }
            if (!part.renameTo(out)) {
                throw new IOException("安装包落盘重命名失败");
            }
        } catch (IOException e) {
            if (part.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
            throw e;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    public static String sha256(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            } finally {
                in.close();
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("SHA-256 不可用", e);
        }
    }
}
