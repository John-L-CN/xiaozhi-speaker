package com.tangbao.speaker.service;

import android.content.Context;
import com.tangbao.speaker.util.Logs;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 端侧 ASR 模型的下载 / 校验 / 删除。
 *
 * <p>模型放在 {@code files/asr/<modelName>/} 下，四个文件：
 * encoder / decoder / joiner（ONNX，int8）+ tokens.txt。
 *
 * <p>下载策略：先写到 {@code <file>.part}，校验长度后再 rename 成正式文件名；
 * 断点续传走 HTTP Range（114 卡到一半退出，下次接着下）。
 *
 * <p>线程：{@link #download(Callback)} 自己起后台线程，回调都在该线程上，UI 侧自行 post。
 */
public final class AsrModelManager {

    private static final String TAG = "XZAsrModel";

    /** 本地目录名（files/asr/ 下面那一层）。 */
    public static final String MODEL_NAME = "icefall-asr-zipformer-wenetspeech-small";

    /** APK 内置模型目录（构建时由 scripts/fetch-models.sh 拉好；缺了就走下载）。 */
    public static final String ASSET_DIR = "models/asr";

    /** 上游仓库（k2-fsa 官方组织的离线中文 zipformer transducer，int8 量化约 41 MB）。 */
    public static final String REPO = "k2-fsa/icefall-asr-zipformer-wenetspeech-small";

    /** 下载根地址（留成常量，方便以后换镜像/自建源）。 */
    /** 下载源：官方优先，国内网络不通时自动换 hf-mirror（同路径结构）。 */
    public static final String[] BASES = {
            "https://huggingface.co/",
            "https://hf-mirror.com/",
    };
    public static final String BASE = BASES[0];

    public static final String FILE_ENCODER = "encoder.int8.onnx";
    public static final String FILE_DECODER = "decoder.onnx";
    public static final String FILE_JOINER = "joiner.int8.onnx";
    public static final String FILE_TOKENS = "tokens.txt";

    /** {远端路径, 本地文件名, 期望字节数}。 */
    private static final String[][] FILES = {
            {"exp/encoder-epoch-12-avg-2.int8.onnx", FILE_ENCODER, "27698322"},
            {"exp/decoder-epoch-12-avg-2.onnx", FILE_DECODER, "12408860"},
            {"exp/joiner-epoch-12-avg-2.int8.onnx", FILE_JOINER, "2858478"},
            {"data/lang_char/tokens.txt", FILE_TOKENS, "48697"},
    };

    /** 进度/结果回调（下载线程上回调）。 */
    public interface Callback {
        /** @param file 当前文件名（UI 可以显示「正在下载 xxx」） */
        void onProgress(long done, long total, String file);

        /** @param error null = 成功 */
        void onDone(boolean ok, String error);

        void onCancelled();
    }

    private static volatile AsrModelManager instance;

    public static AsrModelManager get(Context c) {
        AsrModelManager m = instance;
        if (m == null) {
            synchronized (AsrModelManager.class) {
                m = instance;
                if (m == null) {
                    m = new AsrModelManager(c == null ? null : c.getApplicationContext());
                    instance = m;
                }
            }
        }
        if (m.app == null && c != null) {
            m.app = c.getApplicationContext();
        }
        return m;
    }

    private volatile Context app;
    private final AtomicBoolean downloading = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private volatile HttpURLConnection current;

    private AsrModelManager(Context app) {
        this.app = app;
    }

    // ---------------------------------------------------------------- 查询

    /** 模型目录（不存在时也会返回路径，不创建）。 */
    public File dir() {
        Context c = app;
        if (c == null) {
            return new File("/dev/null/asr/" + MODEL_NAME);
        }
        return new File(new File(c.getFilesDir(), "asr"), MODEL_NAME);
    }

    /** 四个文件都在且长度与期望一致才算装好。 */
    public boolean isInstalled() {
        File d = dir();
        for (int i = 0; i < FILES.length; i++) {
            File f = new File(d, FILES[i][1]);
            if (!f.isFile()) {
                return false;
            }
            long want = expected(i);
            if (want > 0 && f.length() != want) {
                return false;
            }
            if (f.length() <= 0) {
                return false;
            }
        }
        return true;
    }

    /** 已占空间（字节，只算四个正式文件 + .part 残留）。 */
    public long installedBytes() {
        File d = dir();
        if (!d.isDirectory()) {
            return 0;
        }
        long sum = 0;
        File[] fs = d.listFiles();
        if (fs != null) {
            for (int i = 0; i < fs.length; i++) {
                if (fs[i].isFile()) {
                    sum += fs[i].length();
                }
            }
        }
        return sum;
    }

    /** 装好之后的总大小（字节）。 */
    public long totalBytes() {
        long sum = 0;
        for (int i = 0; i < FILES.length; i++) {
            sum += Math.max(0, expected(i));
        }
        return sum;
    }

    public boolean isDownloading() {
        return downloading.get();
    }

    /** 人话尺寸：12.3 MB。 */
    public static String sizeText(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(java.util.Locale.US, "%.0f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(java.util.Locale.US, "%.1f MB", mb);
        }
        return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0);
    }

    /** APK 里有没有内置模型（构建期拉的；没有就返回 false → 走下载）。 */
    public boolean assetsAvailable() {
        Context c = app;
        if (c == null) {
            return false;
        }
        try {
            String[] names = c.getAssets().list(ASSET_DIR);
            return names != null && names.length > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 从 APK 内置资源安装模型（不联网，秒级）。
     *
     * <p>装完 {@link LocalAsr} 需要重新加载：调用方随后调
     * {@link LocalAsr#invalidate(boolean)}。
     *
     * @return true = 已装好（含本来就装好的情况）；false = 内置资源缺失/拷贝失败
     */
    public boolean installFromAssets() {
        Context c = app;
        if (c == null) {
            return false;
        }
        if (isInstalled()) {
            return true;
        }
        File d = dir();
        if (!d.isDirectory() && !d.mkdirs()) {
            Logs.w(TAG, "无法创建模型目录：" + d);
            return false;
        }
        try {
            for (int i = 0; i < FILES.length; i++) {
                String name = FILES[i][1];
                File out = new File(d, name);
                long want = expected(i);
                if (out.isFile() && (want <= 0 || out.length() == want)) {
                    continue;
                }
                if (!copyAsset(c, ASSET_DIR + "/" + name, out)) {
                    Logs.w(TAG, "内置模型缺少 " + name);
                    return false;
                }
                if (want > 0 && out.length() != want) {
                    Logs.w(TAG, "内置模型大小不符： " + name + " " + out.length() + " != " + want);
                    return false;
                }
            }
            Logs.i(TAG, "端侧模型已从 APK 内置资源安装：" + d);
            return isInstalled();
        } catch (Throwable t) {
            Logs.w(TAG, "install from assets failed", t);
            return false;
        }
    }

    private static boolean copyAsset(Context c, String asset, File out) throws IOException {
        InputStream in = null;
        FileOutputStream os = null;
        File tmp = new File(out.getParentFile(), out.getName() + ".part");
        try {
            in = c.getAssets().open(asset);
        } catch (IOException e) {
            // 内置资源没有这个文件
            return false;
        }
        try {
            os = new FileOutputStream(tmp);
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
        deleteQuiet(out);
        if (!tmp.renameTo(out)) {
            throw new IOException("重命名失败：" + tmp.getName());
        }
        return true;
    }

    // ---------------------------------------------------------------- 下载

    /** 开始下载（后台线程；重复调用无副作用）。 */
    public void download(final Callback cb) {
        if (!downloading.compareAndSet(false, true)) {
            if (cb != null) {
                cb.onDone(false, "正在下载中");
            }
            return;
        }
        cancelRequested.set(false);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String err = null;
                boolean cancelled = false;
                try {
                    runDownload(cb);
                } catch (CancelledSignal s) {
                    cancelled = true;
                } catch (Throwable e) {
                    err = describe(e);
                    Logs.w(TAG, "download failed", e);
                } finally {
                    downloading.set(false);
                    current = null;
                }
                if (cb == null) {
                    return;
                }
                if (cancelled) {
                    cb.onCancelled();
                } else {
                    cb.onDone(err == null, err);
                }
            }
        }, "xz-asr-dl");
        t.setDaemon(true);
        t.start();
    }

    /** 请求取消（下载线程在下一个 8 KB 处退出，已下的 .part 保留可续传）。 */
    public void cancel() {
        cancelRequested.set(true);
        HttpURLConnection c = current;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
                // 已断开
            }
        }
    }

    /** 删除模型目录（含 .part 残留）。下载中会先取消。 */
    public void deleteAll() {
        if (downloading.get()) {
            cancel();
        }
        File d = dir();
        deleteRecursive(d);
        LocalAsr.get().invalidate(false);
    }

    private void runDownload(Callback cb) throws IOException {
        File d = dir();
        if (!d.isDirectory() && !d.mkdirs()) {
            throw new IOException("无法创建模型目录：" + d);
        }
        long total = totalBytes();
        long done = 0;
        for (int i = 0; i < FILES.length; i++) {
            checkCancelled();
            String remote = FILES[i][0];
            String local = FILES[i][1];
            long want = expected(i);
            File out = new File(d, local);
            if (out.isFile() && (want <= 0 || out.length() == want)) {
                done += Math.max(0, out.length());
                emit(cb, done, total, local);
                continue;
            }
            File part = new File(d, local + ".part");
            long have = part.isFile() ? part.length() : 0;
            if (want > 0 && have > want) {
                // .part 比目标还大：说明是上一版模型的残留，重来
                deleteQuiet(part);
                have = 0;
            }
            long got = fetch(remote, part, have, want, done, total, local, cb);
            done += got;
            if (want > 0 && part.length() != want) {
                throw new IOException(local + " 大小不符（" + part.length() + " != " + want + "）");
            }
            deleteQuiet(out);
            if (!part.renameTo(out)) {
                throw new IOException("重命名失败：" + part.getName());
            }
            emit(cb, done, total, local);
        }
        Logs.i(TAG, "model installed: " + d + " (" + sizeText(installedBytes()) + ")");
    }

    /** 下单个文件（支持续传），返回本次新增字节数。 */
    private long fetch(String remote, File part, long have, long want, long baseDone, long total,
                       String name, Callback cb) throws IOException {
        IOException last = null;
        for (String base : BASES) {
            String url = base + REPO + "/resolve/main/" + remote;
            try {
                return fetchFrom(url, part, have, want, baseDone, total, name, remote, cb);
            } catch (IOException e) {
                last = e;
                // 换镜像重试（已写入的 .part 用 Range 续传，不会白下）
                if (part.length() > 0) {
                    have = part.length();
                }
            }
        }
        throw last != null ? last : new IOException("下载失败");
    }

    private long fetchFrom(String url, File part, long have, long want, long baseDone, long total,
                          String name, String remote, Callback cb) throws IOException {
        HttpURLConnection c = open(url, have);
        try {
            int code = c.getResponseCode();
            if (code == 416 && have > 0) {
                // 服务端认为已经下完了（Range 越界）：下一轮按长度校验收尾
                return 0;
            }
            if (code != 200 && code != 206) {
                throw new IOException("HTTP " + code + " · " + remote);
            }
            boolean append = code == 206 && have > 0;
            long start = append ? have : 0;
            long contentLen = contentLength(c, code, start);
            if (want <= 0 && contentLen > 0) {
                want = contentLen;
            }
            InputStream in = c.getInputStream();
            FileOutputStream out = new FileOutputStream(part, append);
            long written = 0;
            long lastEmit = 0;
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    checkCancelled();
                    out.write(buf, 0, n);
                    written += n;
                    long done = baseDone + start + written;
                    // 每 128 KB 或每 1% 报一次，别把 UI 线程淹掉
                    if (done - lastEmit >= 128 * 1024) {
                        lastEmit = done;
                        emit(cb, done, total, name);
                    }
                }
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                    // ignore
                }
                try {
                    in.close();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            return start + written;
        } finally {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
                // ignore
            }
            current = null;
        }
    }

    private HttpURLConnection open(String url, long have) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "tangbao-speaker/1.2 (android; local-asr)");
        c.setRequestProperty("Accept", "*/*");
        if (have > 0) {
            c.setRequestProperty("Range", "bytes=" + have + "-");
        }
        current = c;
        return c;
    }

    private static long contentLength(HttpURLConnection c, int code, long start) {
        long len = c.getContentLength();
        if (len <= 0) {
            return 0;
        }
        // 206 的 Content-Length 是「剩余部分」，补上已下载的部分才是完整长度
        return code == 206 ? start + len : len;
    }

    private void checkCancelled() throws CancelledSignal {
        if (cancelRequested.get()) {
            throw new CancelledSignal();
        }
    }

    private static void emit(Callback cb, long done, long total, String file) {
        if (cb == null) {
            return;
        }
        try {
            cb.onProgress(Math.min(done, total <= 0 ? done : total), total, file);
        } catch (Throwable t) {
            Logs.w(TAG, "progress callback crashed", t);
        }
    }

    private static long expected(int i) {
        try {
            return Long.parseLong(FILES[i][2]);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String describe(Throwable e) {
        if (e instanceof IOException) {
            String m = e.getMessage();
            return m == null || m.length() == 0 ? "网络错误" : m;
        }
        return "下载失败：" + e.getClass().getSimpleName();
    }

    private static void deleteQuiet(File f) {
        try {
            if (f != null && f.exists() && !f.delete()) {
                Logs.w(TAG, "delete failed: " + f);
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null) {
            return;
        }
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (int i = 0; i < kids.length; i++) {
                    deleteRecursive(kids[i]);
                }
            }
        }
        deleteQuiet(f);
    }

    /** 取消信号（内部用，避免到处传 flag；unchecked，省得每个方法都声明）。 */
    private static final class CancelledSignal extends RuntimeException {
        CancelledSignal() {
            super("cancelled");
        }
    }
}
