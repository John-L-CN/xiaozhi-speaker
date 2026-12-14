package com.xiaozhi.speaker.util;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 进程内日志中心：环形缓冲（Web 后台实时查看与导出）+ 异步滚动落盘 + 崩溃兜底。
 *
 * <p>与 {@code android.util.Log} 保持同名的 d/i/w/e/v 签名，业务代码只需换 import：
 * logcat 输出照旧，另外多存一份进内存环（最近 {@link #MAX_ENTRIES} 条）与
 * {@code files/logs/app.log}（512 KB 滚动），这样设备装在墙上、不方便插线抓
 * {@code adb logcat} 时，仍能在 Web 后台一键导出日志排障。
 *
 * <p>{@code android.util.Log} 在纯 JVM 单测里是 stub（调用即抛 {@code Stub!}），
 * 所以所有平台调用都包在 try/catch 里，缓冲与导出逻辑可以脱离 Android 单测。
 */
public final class Logs {

    /** 日志级别，数值与 {@code android.util.Log} 对齐（VERBOSE..ERROR）。 */
    public static final int V = 2;
    public static final int D = 3;
    public static final int I = 4;
    public static final int W = 5;
    public static final int E = 6;

    /** 内存环上限：够覆盖一次完整对话 + 服务生命周期，又不至于吃内存。 */
    public static final int MAX_ENTRIES = 3000;
    /** 单条消息截断：避免把整段 JSON / 字幕塞爆缓冲。 */
    private static final int MAX_MSG = 4000;
    private static final int MAX_TAG = 40;
    /** 落盘文件 512 KB 滚动一次，只留一份历史（app.log.1）。 */
    private static final long MAX_FILE_BYTES = 512L * 1024L;
    private static final int PENDING_LIMIT = 1200;
    private static final String FILE_NAME = "app.log";

    private static final Object LOCK = new Object();
    /** 文件写入串行化：后台落盘线程与崩溃时的同步 flush 可能并发。 */
    private static final Object WRITE_LOCK = new Object();
    private static final Deque<Entry> ENTRIES = new ArrayDeque<Entry>();
    private static final Deque<String> PENDING = new ArrayDeque<String>();
    private static final AtomicInteger DROPPED = new AtomicInteger();

    private static final ThreadLocal<SimpleDateFormat> STAMP = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        }
    };

    private static long nextSeq = 1L;
    private static long startWallMs;
    private static File logFile;
    private static ExecutorService writer;
    private static boolean drainScheduled;
    private static volatile boolean crashHooked;

    private Logs() {
    }

    // ------------------------------------------------------------------ 初始化

    /**
     * 安装日志中心：创建日志目录、启动落盘线程、挂未捕获异常钩子。可重复调用。
     */
    public static void init(Context c) {
        if (c == null) {
            return;
        }
        boolean fresh = false;
        synchronized (LOCK) {
            if (startWallMs == 0L) {
                startWallMs = System.currentTimeMillis();
            }
            if (logFile == null) {
                File dir = new File(c.getApplicationContext().getFilesDir(), "logs");
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                logFile = new File(dir, FILE_NAME);
                fresh = true;
            }
            if (writer == null) {
                writer = Executors.newSingleThreadExecutor(new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "xz-log-writer");
                        t.setDaemon(true);
                        return t;
                    }
                });
            }
        }
        installCrashHandler();
        if (fresh) {
            i("XZLog", "日志中心就绪：内存 " + MAX_ENTRIES + " 条，落盘 " + logFile.getAbsolutePath());
        }
    }

    private static void installCrashHandler() {
        if (crashHooked) {
            return;
        }
        synchronized (Logs.class) {
            if (crashHooked) {
                return;
            }
            crashHooked = true;
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    log(E, "XZCrash", "未捕获异常，线程=" + (t == null ? "?" : t.getName()), e);
                    flush();
                    if (prev != null) {
                        prev.uncaughtException(t, e);
                    }
                }
            });
        }
    }

    // ------------------------------------------------------------------ 记录

    public static void v(String tag, String msg) {
        log(V, tag, msg, null);
    }

    public static void d(String tag, String msg) {
        log(D, tag, msg, null);
    }

    public static void i(String tag, String msg) {
        log(I, tag, msg, null);
    }

    public static void w(String tag, String msg) {
        log(W, tag, msg, null);
    }

    public static void w(String tag, String msg, Throwable t) {
        log(W, tag, msg, t);
    }

    public static void e(String tag, String msg) {
        log(E, tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable t) {
        log(E, tag, msg, t);
    }

    /** 追加任意级别日志；平台 logcat 失败（JVM 单测 stub）时静默降级。 */
    public static void log(int level, String tag, String msg, Throwable t) {
        String safeTag = tag == null || tag.length() == 0 ? "XZ" : tag;
        String safeMsg = msg == null ? "" : msg;
        String stack = t == null ? "" : stackTraceOf(t);

        Entry e = new Entry(nextSeq++, System.currentTimeMillis(), level,
                safeTag.length() > MAX_TAG ? safeTag.substring(0, MAX_TAG) : safeTag,
                safeMsg.length() > MAX_MSG ? safeMsg.substring(0, MAX_MSG) + "…" : safeMsg,
                Thread.currentThread().getName(), stack);

        boolean needFile;
        synchronized (LOCK) {
            ENTRIES.addLast(e);
            while (ENTRIES.size() > MAX_ENTRIES) {
                ENTRIES.removeFirst();
            }
            needFile = logFile != null && level >= I;
            if (needFile) {
                if (PENDING.size() >= PENDING_LIMIT) {
                    DROPPED.incrementAndGet();
                } else {
                    PENDING.addLast(fileRecordOf(e));
                }
            }
        }

        platformLog(level, e.tag, safeMsg, t);
        if (needFile) {
            scheduleDrain();
        }
    }

    private static void platformLog(int level, String tag, String msg, Throwable t) {
        try {
            switch (level) {
                case V:
                    Log.v(tag, msg);
                    break;
                case D:
                    Log.d(tag, msg);
                    break;
                case W:
                    Log.w(tag, msg, t);
                    break;
                case E:
                    Log.e(tag, msg, t);
                    break;
                default:
                    Log.i(tag, msg);
                    break;
            }
        } catch (Throwable ignored) {
            // JVM 单测 / 无 logcat 权限：缓冲与落盘仍然有效
        }
    }

    /** 完整堆栈（含 cause 链），纯 Java 实现，不依赖 {@code Log.getStackTraceString}。 */
    public static String stackTraceOf(Throwable t) {
        if (t == null) {
            return "";
        }
        StringWriter sw = new StringWriter(256);
        PrintWriter pw = new PrintWriter(sw);
        try {
            t.printStackTrace(pw);
            pw.flush();
        } catch (Throwable ignored) {
            return t.toString();
        }
        return sw.toString();
    }

    // ------------------------------------------------------------------ 读

    public static long seq() {
        synchronized (LOCK) {
            return nextSeq - 1L;
        }
    }

    public static int size() {
        synchronized (LOCK) {
            return ENTRIES.size();
        }
    }

    /** 进程已运行时长（毫秒）；init 之前返回 0。 */
    public static long uptimeMs() {
        synchronized (LOCK) {
            return startWallMs == 0L ? 0L : System.currentTimeMillis() - startWallMs;
        }
    }

    public static int droppedCount() {
        return DROPPED.get();
    }

    /** 一次性快照：按 seq 升序返回全部条目（导出用）。 */
    public static List<Entry> snapshot() {
        synchronized (LOCK) {
            return new ArrayList<Entry>(ENTRIES);
        }
    }

    /**
     * 增量查询。
     *
     * @param sinceSeq 只返回 seq 大于它的条目，0 表示从头
     * @param limit    最多返回多少条（取最新的 limit 条），&lt;=0 表示不限
     * @param minLevel 最小级别（{@link #V}..{@link #E}）
     * @param tag      TAG 包含匹配（忽略大小写，空表示不过滤）
     * @param text     消息包含匹配（忽略大小写，含堆栈，空表示不过滤）
     */
    public static List<Entry> tail(long sinceSeq, int limit, int minLevel, String tag, String text) {
        String t = tag == null ? "" : tag.trim().toLowerCase(Locale.US);
        String q = text == null ? "" : text.trim().toLowerCase(Locale.US);
        int lvl = minLevel < V ? V : (minLevel > E ? E : minLevel);
        List<Entry> matched = new ArrayList<Entry>();
        synchronized (LOCK) {
            for (Entry e : ENTRIES) {
                if (e.seq <= sinceSeq) {
                    continue;
                }
                if (e.level < lvl) {
                    continue;
                }
                if (t.length() > 0 && !e.tag.toLowerCase(Locale.US).contains(t)) {
                    continue;
                }
                if (q.length() > 0) {
                    boolean hit = e.msg.toLowerCase(Locale.US).contains(q)
                            || (e.stack != null && e.stack.toLowerCase(Locale.US).contains(q));
                    if (!hit) {
                        continue;
                    }
                }
                matched.add(e);
            }
        }
        if (limit > 0 && matched.size() > limit) {
            return new ArrayList<Entry>(matched.subList(matched.size() - limit, matched.size()));
        }
        return matched;
    }

    /** 导出用纯文本（与 logcat `threadtime` 风格接近）。 */
    public static String dumpText(long sinceSeq, int minLevel) {
        List<Entry> list = tail(sinceSeq, 0, minLevel, "", "");
        StringBuilder sb = new StringBuilder(list.size() * 96 + 64);
        for (Entry e : list) {
            sb.append(lineOf(e)).append('\n');
            if (e.stack != null && e.stack.length() > 0) {
                sb.append(indent(e.stack));
            }
        }
        return sb.toString();
    }

    /** 单条落盘文本（含异常堆栈），不含末尾换行符。 */
    public static String fileRecordOf(Entry e) {
        String base = lineOf(e);
        if (e.stack == null || e.stack.length() == 0) {
            return base;
        }
        String trimmed = e.stack;
        while (trimmed.endsWith("\n") || trimmed.endsWith("\r")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.length() == 0) {
            return base;
        }
        String indented = indent(trimmed);
        if (indented.endsWith("\n")) {
            indented = indented.substring(0, indented.length() - 1);
        }
        return base + "\n" + indented;
    }

    public static String lineOf(Entry e) {
        String lvl;
        switch (e.level) {
            case V:
                lvl = "V";
                break;
            case D:
                lvl = "D";
                break;
            case W:
                lvl = "W";
                break;
            case E:
                lvl = "E";
                break;
            default:
                lvl = "I";
                break;
        }
        return stampOf(e.ts) + " " + lvl + "/" + e.tag + "(" + e.thread + ") " + e.msg;
    }

    public static String levelChar(int level) {
        switch (level) {
            case V:
                return "V";
            case D:
                return "D";
            case W:
                return "W";
            case E:
                return "E";
            case I:
                return "I";
            default:
                return "?";
        }
    }

    public static String stampOf(long ts) {
        return STAMP.get().format(new Date(ts));
    }

    private static String indent(String block) {
        StringBuilder sb = new StringBuilder(block.length());
        for (String line : block.split("\n", -1)) {
            sb.append("    ").append(line).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 落盘

    public static File logFileOrNull() {
        synchronized (LOCK) {
            return logFile;
        }
    }

    public static long logFileBytes() {
        File f = logFileOrNull();
        return f != null && f.exists() ? f.length() : 0L;
    }

    /** 读取落盘日志尾部（跨进程重启的历史），不存在时返回空串。 */
    public static String fileTail(int maxLines) {
        File f = logFileOrNull();
        if (f == null || !f.exists() || maxLines <= 0) {
            return "";
        }
        Deque<String> keep = new ArrayDeque<String>();
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                keep.addLast(line);
                while (keep.size() > maxLines) {
                    keep.removeFirst();
                }
            }
        } catch (Throwable t) {
            return "读取日志文件失败：" + t;
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Throwable ignored) {
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String line : keep) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    public static byte[] fileBytes() {
        File f = logFileOrNull();
        if (f == null || !f.exists()) {
            return new byte[0];
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 4L * 1024L * 1024L)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            if (off == buf.length) {
                return buf;
            }
            byte[] out = new byte[off];
            System.arraycopy(buf, 0, out, 0, off);
            return out;
        } catch (Throwable t) {
            return new byte[0];
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void scheduleDrain() {
        ExecutorService ex;
        synchronized (LOCK) {
            if (drainScheduled || writer == null) {
                return;
            }
            drainScheduled = true;
            ex = writer;
        }
        try {
            ex.execute(new Runnable() {
                @Override
                public void run() {
                    drainNow();
                }
            });
        } catch (Throwable ignored) {
            synchronized (LOCK) {
                drainScheduled = false;
            }
        }
    }

    /** 同步把待写队列刷进文件；崩溃钩子与单测用。 */
    public static void flush() {
        drainNow();
    }

    private static void drainNow() {
        List<String> batch = new ArrayList<String>();
        synchronized (LOCK) {
            while (!PENDING.isEmpty() && batch.size() < 400) {
                batch.add(PENDING.removeFirst());
            }
            drainScheduled = false;
        }
        if (!batch.isEmpty()) {
            appendToFile(batch);
        }
    }

    private static void appendToFile(List<String> lines) {
        File f;
        synchronized (LOCK) {
            f = logFile;
        }
        if (f == null) {
            return;
        }
        StringBuilder sb = new StringBuilder(lines.size() * 96);
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        synchronized (WRITE_LOCK) {
            OutputStream out = null;
            try {
                if (f.length() > MAX_FILE_BYTES) {
                    File old = new File(f.getParentFile(), FILE_NAME + ".1");
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                    //noinspection ResultOfMethodCallIgnored
                    f.renameTo(old);
                }
                out = new FileOutputStream(f, true);
                out.write(sb.toString().getBytes("UTF-8"));
                out.flush();
            } catch (Throwable ignored) {
                // 存储满 / 无权限：内存环仍然可用
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 清空

    /** 清空内存环与落盘文件（不删 .1 历史）。返回清掉的条数。 */
    public static int clear() {
        int n;
        File f;
        synchronized (LOCK) {
            n = ENTRIES.size();
            ENTRIES.clear();
            PENDING.clear();
            DROPPED.set(0);
            f = logFile;
        }
        if (f != null) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        return n;
    }

    /** 一条日志记录（不可变）。 */
    public static final class Entry {
        public final long seq;
        public final long ts;
        public final int level;
        public final String tag;
        public final String msg;
        public final String thread;
        public final String stack;

        Entry(long seq, long ts, int level, String tag, String msg, String thread, String stack) {
            this.seq = seq;
            this.ts = ts;
            this.level = level;
            this.tag = tag;
            this.msg = msg;
            this.thread = thread;
            this.stack = stack == null ? "" : stack;
        }

        public String levelChar() {
            return Logs.levelChar(level);
        }

        @Override
        public String toString() {
            return Logs.lineOf(this);
        }
    }
}
