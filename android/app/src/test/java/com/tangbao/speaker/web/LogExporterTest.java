package com.tangbao.speaker.web;

import com.tangbao.speaker.util.Logs;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 日志导出 JVM 单测：报告章节完整性、zip 打包与线程采集。
 */
public class LogExporterTest {

    @Before
    public void setUp() {
        Logs.clear();
    }

    private static JSONObject sampleMeta() throws Exception {
        return new JSONObject()
                .put("机型", "Tangbao-Test")
                .put("应用版本", "1.6.0 (8)")
                .put("系统", "Android 9 (API 28)")
                .put("进程 PID", 4242);
    }

    @Test
    public void reportHasAllSectionsAndLogLines() throws Exception {
        Logs.i("XZTest", "第一条日志");
        Logs.e("XZTest", "带堆栈", new IllegalStateException("boom"));
        List<Logs.Entry> entries = Logs.snapshot();

        JSONObject status = new JSONObject().put("service", new JSONObject().put("running", true));
        JSONObject config = new JSONObject().put("web", new JSONObject().put("pin", ""));
        JSONArray events = new JSONArray()
                .put(new JSONObject().put("seq", 1).put("ts", 1700000000000L)
                        .put("type", "wake").put("data", new JSONObject().put("text", "糖包糖包")));

        String report = LogExporter.buildReport(sampleMeta(), status, config, events,
                entries, true, "线程堆栈示例", "logcat 示例");

        assertTrue(report.contains("糖包音箱 · 运行日志包"));
        assertTrue(report.contains("1. 设备与环境"));
        assertTrue(report.contains("Tangbao-Test"));
        assertTrue(report.contains("2. 运行状态快照"));
        assertTrue(report.contains("\"running\": true"));
        assertTrue(report.contains("3. 配置摘要"));
        assertTrue(report.contains("4. 核心事件流"));
        assertTrue(report.contains("糖包糖包"));
        assertTrue(report.contains("5. 运行日志"));
        assertTrue(report.contains("I/XZTest"));
        assertTrue(report.contains("第一条日志"));
        assertTrue(report.contains("IllegalStateException"));
        assertTrue(report.contains("6. 线程堆栈"));
        assertTrue(report.contains("线程堆栈示例"));
        assertTrue(report.contains("7. 设备 logcat"));
    }

    @Test
    public void healthErrorIsSanitizedWithoutChangingLiveStatus() throws Exception {
        JSONObject health = new JSONObject().put("ok", true).put("lastError", "交给对话引擎：测试问题");
        JSONObject safe = LogExporter.sanitizeStatus(new JSONObject().put("health", health));
        assertTrue(safe.getJSONObject("health").getBoolean("ok"));
        assertTrue(!safe.toString().contains("测试问题"));
        assertTrue(health.getString("lastError").contains("测试问题"));
    }

    @Test
    public void exportedReportRedactsSecretsAndConversationText() throws Exception {
        Logs.i("XZTest", "cookie: sessionid=secret-cookie; sk-1234567890abcdef; 交给对话引擎：私人问题内容");
        JSONArray events = new JSONArray()
                .put(new JSONObject().put("seq", 1).put("ts", 1700000000000L)
                        .put("type", "asr_final").put("data", new JSONObject().put("text", "私人问题内容")))
                .put(new JSONObject().put("seq", 2).put("ts", 1700000000001L)
                        .put("type", "reply_final").put("data", new JSONObject().put("text", "私人回答内容")));
        JSONObject status = new JSONObject()
                .put("captions", new JSONArray().put(new JSONObject().put("text", "私人问题内容")))
                .put("partialUser", "私人问题内容")
                .put("lastError", "Bearer secret-token-xyz");
        String report = LogExporter.buildReport(sampleMeta(), status, new JSONObject(), events,
                Logs.snapshot(), true, "", "");
        assertTrue(report.contains("[REDACTED]"));
        assertTrue(report.contains("对话正文已省略"));
        assertTrue(!report.contains("secret-cookie"));
        assertTrue(!report.contains("sk-1234567890abcdef"));
        assertTrue(!report.contains("私人问题内容"));
        assertTrue(!report.contains("私人回答内容"));
        assertTrue(!report.contains("secret-token-xyz"));
        String raw = LogExporter.sanitizeLogText("sessionid=abc123; Authorization: Bearer zzzz\n交给对话引擎：隐私正文");
        assertTrue(!raw.contains("abc123") && !raw.contains("zzzz") && !raw.contains("隐私正文"));
        assertTrue(raw.contains("[REDACTED]") && raw.contains("[正文已省略]"));
    }

    @Test
    public void reportWithoutEntriesPointsToZipFile() throws Exception {
        String report = LogExporter.buildReport(sampleMeta(), new JSONObject(), new JSONObject(),
                new JSONArray(), Logs.snapshot(), false, "", "");
        assertTrue(report.contains("logs/app.log"));
        assertTrue(report.contains("（未采集）"));
    }

    @Test
    public void zipContainsTextAndRawEntries() throws Exception {
        Map<String, String> texts = LogExporter.orderedMap();
        texts.put("report.txt", "报告正文");
        texts.put("status.json", "{\"ok\":true}");
        Map<String, byte[]> raw = LogExporter.newRawMap();
        raw.put("logs/app.log", "I/XZTest hello".getBytes("UTF-8"));

        byte[] zip = LogExporter.buildZip(texts, raw);
        Map<String, String> unzipped = unzip(zip);
        assertEquals(3, unzipped.size());
        assertEquals("报告正文", unzipped.get("report.txt"));
        assertEquals("{\"ok\":true}", unzipped.get("status.json"));
        assertEquals("I/XZTest hello", unzipped.get("logs/app.log"));
    }

    @Test
    public void fileNameHasTimestampAndExtension() {
        String name = LogExporter.fileName("tangbao-log", "zip", 1700000000000L);
        assertTrue(name.startsWith("tangbao-log-"));
        assertTrue(name.endsWith(".zip"));
        assertTrue(name.length() > "tangbao-log-".length() + ".zip".length() + 8);
    }

    @Test
    public void captureThreadsListsCurrentThread() {
        String threads = LogExporter.captureThreads();
        assertTrue(threads.contains("线程总数"));
        assertTrue(threads.contains("main"));
        assertTrue(threads.contains("at "));
    }

    @Test
    public void emptyZipIsStillReadable() throws Exception {
        byte[] zip = LogExporter.buildZip(LogExporter.orderedMap(), null);
        ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip));
        try {
            assertNull(zis.getNextEntry());
        } finally {
            zis.close();
        }
    }

    private static Map<String, String> unzip(byte[] zip) throws Exception {
        Map<String, String> out = new LinkedHashMap<String, String>();
        ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip));
        try {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = zis.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                out.put(entry.getName(), new String(bos.toByteArray(), "UTF-8"));
            }
        } finally {
            zis.close();
        }
        return out;
    }
}
