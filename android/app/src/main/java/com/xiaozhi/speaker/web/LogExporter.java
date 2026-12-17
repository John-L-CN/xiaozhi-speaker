package com.xiaozhi.speaker.web;

import com.xiaozhi.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 运行日志导出：把设备侧所有可用的诊断信息拼成一份可直接贴给开发者的文本报告，
 * 或打成一个 zip 诊断包（report.txt + 状态/配置/事件 JSON + app.log + 线程 + logcat）。
 *
 * <p>纯 Java 实现（不依赖 Android API），方便在 JVM 单测里验证格式与打包结果。
 */
public final class LogExporter {

    private static final String DIVIDER = "────────────────────────────────────────────────────────────";

    private LogExporter() {
    }

    /**
     * 生成文本报告。
     *
     * @param includeEntries true 时把内存环日志写进报告；zip 包里为 false（日志单独成文件）
     */
    public static String buildReport(JSONObject meta, JSONObject status, JSONObject config,
                                     JSONArray events, List<Logs.Entry> entries,
                                     boolean includeEntries, String threads, String logcat) {
        StringBuilder sb = new StringBuilder(16 * 1024);
        sb.append("小智音箱 · 运行日志包\n");
        sb.append("==============================\n");
        sb.append("生成时间：").append(formatNow()).append('\n');
        sb.append("说明：本文件由设备内置 Web 后台导出，含设备信息、运行状态、脱敏配置、事件流与日志。\n\n");

        section(sb, "1. 设备与环境", pretty(meta));
        section(sb, "2. 运行状态快照", pretty(status));
        section(sb, "3. 配置摘要（密钥已脱敏）", pretty(config));
        section(sb, "4. 核心事件流", eventsText(events));

        if (includeEntries) {
            StringBuilder log = new StringBuilder(entries == null ? 0 : entries.size() * 96);
            if (entries != null) {
                for (Logs.Entry e : entries) {
                    log.append(Logs.lineOf(e)).append('\n');
                    if (e.stack != null && e.stack.length() > 0) {
                        for (String line : e.stack.split("\n")) {
                            log.append("    ").append(line).append('\n');
                        }
                    }
                }
            }
            if (log.length() == 0) {
                log.append("（暂无日志）\n");
            }
            section(sb, "5. 运行日志（内存环，共 " + (entries == null ? 0 : entries.size()) + " 条）", log.toString());
        } else {
            section(sb, "5. 运行日志", "完整日志见同包内的 logs/app.log（本次运行）"
                    + "与 logs/history-tail.log（本次进程之前的落盘尾部）。\n");
        }

        section(sb, "6. 线程堆栈（排查卡死 / ANR）", threads == null || threads.length() == 0
                ? "（未采集）\n" : threads);
        section(sb, "7. 设备 logcat（尽力抓取）", logcat == null || logcat.length() == 0
                ? "（未采集）\n" : logcat);
        return sb.toString();
    }

    private static void section(StringBuilder sb, String title, String body) {
        sb.append(title).append('\n').append(DIVIDER).append('\n');
        sb.append(body == null || body.length() == 0 ? "（空）" : body);
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        sb.append('\n');
    }

    private static String pretty(JSONObject o) {
        if (o == null) {
            return "（空）\n";
        }
        try {
            return o.toString(2) + "\n";
        } catch (JSONException e) {
            return o.toString() + "\n";
        }
    }

    private static String eventsText(JSONArray events) {
        if (events == null || events.length() == 0) {
            return "（暂无事件）\n";
        }
        StringBuilder sb = new StringBuilder(events.length() * 80);
        try {
            for (int i = 0; i < events.length(); i++) {
                JSONObject ev = events.optJSONObject(i);
                if (ev == null) {
                    continue;
                }
                long ts = ev.optLong("ts", 0L);
                sb.append('[').append(ts > 0 ? Logs.stampOf(ts) : "-").append("] ");
                sb.append(ev.optString("type", "?")).append(' ');
                Object data = ev.opt("data");
                sb.append(data == null ? "" : String.valueOf(data)).append('\n');
            }
        } catch (Throwable t) {
            return "事件流解析失败：" + t + "\n";
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 采集

    /** 当前进程全部线程的堆栈摘要（按线程名排序），用于定位卡死与线程泄漏。 */
    public static String captureThreads() {
        StringBuilder sb = new StringBuilder(8 * 1024);
        try {
            Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
            List<Thread> threads = new ArrayList<Thread>(all.keySet());
            Collections.sort(threads, new Comparator<Thread>() {
                @Override
                public int compare(Thread a, Thread b) {
                    return String.valueOf(a.getName()).compareTo(String.valueOf(b.getName()));
                }
            });
            sb.append("线程总数：").append(threads.size()).append('\n');
            for (Thread t : threads) {
                sb.append("\n\"").append(t.getName()).append("\" #").append(t.getId())
                        .append(' ').append(t.getState())
                        .append(t.isDaemon() ? " daemon" : "")
                        .append('\n');
                StackTraceElement[] st = all.get(t);
                if (st == null) {
                    continue;
                }
                for (StackTraceElement el : st) {
                    sb.append("    at ").append(el).append('\n');
                }
            }
        } catch (Throwable t) {
            return "采集线程堆栈失败：" + t + "\n";
        }
        return sb.toString();
    }

    /**
     * 尽力抓取设备 logcat。普通应用通常没有 READ_LOGS 权限，
     * 这里失败/为空都只是把原因写进报告，不影响其它内容。
     */
    public static String captureLogcat(int maxLines) {
        final int limit = Math.max(200, maxLines);
        Process p = null;
        Thread reader = null;
        final Deque<String> keep = new ArrayDeque<String>();
        try {
            p = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-v", "threadtime"});
            final InputStream in = p.getInputStream();
            reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    BufferedReader r = null;
                    try {
                        r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                        String line;
                        while ((line = r.readLine()) != null) {
                            synchronized (keep) {
                                keep.addLast(line);
                                while (keep.size() > limit) {
                                    keep.removeFirst();
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (r != null) {
                            try {
                                r.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }, "xz-logcat-reader");
            reader.setDaemon(true);
            reader.start();
            try {
                reader.join(6000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        } catch (Throwable t) {
            return "logcat 不可用：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : "：" + t.getMessage())
                    + "\n（设备策略通常禁止普通应用读取系统日志，Web 后台自身的运行日志不受影响。）\n";
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        int n = 0;
        synchronized (keep) {
            for (String line : keep) {
                sb.append(line).append('\n');
                n++;
            }
        }
        if (n == 0) {
            return "logcat 未返回任何内容（可能缺少 READ_LOGS 权限或设备已限制日志读取）。\n"
                    + "本报告第 5 节的运行日志不依赖 logcat，仍然完整。\n";
        }
        return "（系统 logcat 末尾 " + n + " 行；本应用 pid 见「1. 设备与环境」）\n" + sb.toString();
    }

    // ------------------------------------------------------------------ 打包

    /** 把文本与二进制条目打成 zip（UTF-8，存储文件名按传入顺序）。 */
    public static byte[] buildZip(Map<String, String> textFiles, Map<String, byte[]> rawFiles) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
        ZipOutputStream zos = new ZipOutputStream(bos);
        try {
            if (rawFiles != null) {
                for (Map.Entry<String, byte[]> e : rawFiles.entrySet()) {
                    byte[] data = e.getValue() == null ? new byte[0] : e.getValue();
                    if (data.length == 0) {
                        continue;
                    }
                    zos.putNextEntry(new ZipEntry(e.getKey()));
                    zos.write(data);
                    zos.closeEntry();
                }
            }
            if (textFiles != null) {
                for (Map.Entry<String, String> e : textFiles.entrySet()) {
                    String body = e.getValue() == null ? "" : e.getValue();
                    zos.putNextEntry(new ZipEntry(e.getKey()));
                    zos.write(body.getBytes("UTF-8"));
                    zos.closeEntry();
                }
            }
        } finally {
            zos.close();
        }
        return bos.toByteArray();
    }

    public static String fileName(String base, String ext, long now) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        return base + "-" + f.format(new Date(now)) + "." + ext;
    }

    private static String formatNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        return f.format(new Date()) + "（设备本地时间）";
    }

    /** 供 handler 组装 zip 时保持条目顺序。 */
    public static Map<String, String> orderedMap() {
        return new LinkedHashMap<String, String>();
    }

    /** 二进制条目容器（顺序保持）。 */
    public static Map<String, byte[]> newRawMap() {
        return new LinkedHashMap<String, byte[]>();
    }
}
