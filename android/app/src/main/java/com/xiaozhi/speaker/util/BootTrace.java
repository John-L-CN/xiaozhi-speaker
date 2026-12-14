package com.xiaozhi.speaker.util;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 启动面包屑：把启动流程的每一步追加写到磁盘，用来定位「打开就闪退、拿不到日志」的问题。
 *
 * <p>为什么需要它：如果进程是被 native abort 或系统 LMK 直接杀掉的，Java 侧不会留下任何
 * 异常栈，用户也来不及打开 Web 后台导出日志。这里每一步都 <b>立即落盘并 fsync</b>，
 * 于是崩溃后文件里最后一行就是「死在哪一步」。
 *
 * <p>文件位置（两处都写，任一可取）：
 * <ul>
 *   <li>{@code Android/data/com.xiaozhi.speaker/files/diag/boot.log} —— 文件管理器可直接看到</li>
 *   <li>{@code /data/data/com.xiaozhi.speaker/files/diag/boot.log} —— 内部</li>
 * </ul>
 *
 * <p>下次启动时 {@link #previousIncomplete(Context)} 会读回上一轮未完成启动的记录，
 * 供首页弹窗展示。
 */
public final class BootTrace {

    private static final String FILE = "boot.log";
    private static final String OK = "BOOT_OK";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static volatile boolean began = false;
    private static volatile String prevTail = "";

    private BootTrace() {
    }

    private static File dir(Context c) {
        try {
            File ext = c.getExternalFilesDir(null);
            if (ext != null) {
                return new File(ext, "diag");
            }
        } catch (Throwable ignored) {
        }
        return new File(c.getFilesDir(), "diag");
    }

    private static File file(Context c) {
        return new File(dir(c), FILE);
    }

    /** 本轮启动开始：先把上一轮的记录读出来（未完成才有内容），再开新文件。 */
    public static synchronized void begin(Context c) {
        if (began) {
            return;
        }
        began = true;
        try {
            File f = file(c);
            if (f.isFile()) {
                String old = readAll(f);
                if (old.length() > 0 && !old.contains(OK)) {
                    prevTail = tail(old, 900);
                }
            }
            f.getParentFile().mkdirs();
            // 上一次的记录先导出到「下载」目录，用户用文件管理器就能直接看到
            if (prevTail.length() > 0) {
                exportToDownloads(c, prevTail);
            }
            write(f, "== boot " + TS.format(new Date()) + " ==\n");
            copyToInternal(c, readAll(f));
        } catch (Throwable ignored) {
        }
    }

    /** 记录一步（立即落盘 + fsync）。 */
    public static void mark(Context c, String step) {
        if (c == null || step == null) {
            return;
        }
        try {
            File f = file(c);
            f.getParentFile().mkdirs();
            append(f, TS.format(new Date()) + "  " + step + "\n");
            copyToInternal(c, readAll(f));
        } catch (Throwable ignored) {
        }
    }

    /** 启动完成：写标记，下次启动就不会被当成「上次没起来」。 */
    public static void ok(Context c) {
        mark(c, OK);
    }

    /** 上一轮未完成启动的最后若干行；空串表示上一轮正常起来了。 */
    public static String previousIncomplete(Context c) {
        if (prevTail.length() > 0) {
            return prevTail;
        }
        try {
            File f = file(c);
            if (f.isFile()) {
                String s = readAll(f);
                if (s.length() > 0 && !s.contains(OK)) {
                    return tail(s, 900);
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 清掉记录（用户确认过之后用）。 */
    public static void clear(Context c) {
        prevTail = "";
        try {
            File f = file(c);
            if (f.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 当前启动记录全文（放进 Web 后台状态里，导出日志时一并带上）。 */
    public static String dump(Context c) {
        try {
            return readAll(file(c));
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 把上次崩溃前的记录写到公共「下载」目录：Android/data 在 Android 11+ 被系统限制访问，
     * 下载目录是少数不需要 root 就能拿到文件的地方。
     */
    private static void exportToDownloads(Context c, String content) {
        String name = "xiaozhi-上次启动.txt";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                v.put(MediaStore.Downloads.IS_PENDING, 1);
                ContentResolver cr = c.getContentResolver();
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) {
                    return;
                }
                java.io.OutputStream os = cr.openOutputStream(uri);
                if (os != null) {
                    try {
                        os.write(content.getBytes(UTF8));
                        os.flush();
                    } finally {
                        os.close();
                    }
                }
                v.clear();
                v.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(uri, v, null, null);
                return;
            }
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dir != null) {
                dir.mkdirs();
                write(new File(dir, name), content);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void copyToInternal(Context c, String content) {
        try {
            File dst = new File(new File(c.getFilesDir(), "diag"), FILE);
            dst.getParentFile().mkdirs();
            write(dst, content);
        } catch (Throwable ignored) {
        }
    }

    private static void write(File f, String s) throws IOException {
        FileOutputStream out = new FileOutputStream(f, false);
        try {
            out.write(s.getBytes(UTF8));
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
    }

    private static void append(File f, String s) throws IOException {
        FileOutputStream out = new FileOutputStream(f, true);
        try {
            out.write(s.getBytes(UTF8));
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
    }

    private static String readAll(File f) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long len = raf.length();
            int n = (int) Math.min(len, 16384);
            byte[] buf = new byte[n];
            raf.seek(Math.max(0, len - n));
            raf.readFully(buf);
            return new String(buf, UTF8);
        } catch (Throwable t) {
            return "";
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String tail(String s, int max) {
        String t = s.trim();
        return t.length() <= max ? t : t.substring(t.length() - max);
    }
}
