package com.xiaozhi.speaker.util;

import org.junit.Before;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 日志中心 JVM 单测：环形缓冲、级别/关键字过滤、堆栈记录与清空。
 *
 * <p>{@code android.util.Log} 在单测里是 stub（调用即抛），这里同时验证记录路径
 * 不会因为平台不可用而崩掉。
 */
public class LogsTest {

    @Before
    public void setUp() {
        Logs.clear();
    }

    @Test
    public void recordsInOrderWithTagAndMessage() {
        Logs.i("XZTest", "第一条");
        Logs.w("XZTest", "第二条");
        Logs.e("XZTest", "第三条");

        List<Logs.Entry> all = Logs.tail(0L, 0, Logs.V, "", "");
        assertEquals(3, all.size());
        assertEquals("第一条", all.get(0).msg);
        assertEquals("第二条", all.get(1).msg);
        assertEquals("第三条", all.get(2).msg);
        assertEquals("XZTest", all.get(0).tag);
        assertEquals(Logs.E, all.get(2).level);
        assertTrue("seq 必须递增", all.get(1).seq > all.get(0).seq);
        assertFalse(all.get(0).stack.length() > 0);
    }

    @Test
    public void sinceSeqReturnsOnlyNewEntries() {
        Logs.i("XZTest", "旧");
        long mark = Logs.seq();
        Logs.i("XZTest", "新");

        List<Logs.Entry> newer = Logs.tail(mark, 0, Logs.V, "", "");
        assertEquals(1, newer.size());
        assertEquals("新", newer.get(0).msg);
        assertEquals(2, Logs.size());
    }

    @Test
    public void levelAndTextFiltersApply() {
        Logs.d("XZService", "调试细节");
        Logs.i("XZService", "普通信息");
        Logs.w("XZAudio", "解码失败");
        Logs.e("XZAudio", "崩溃");

        assertEquals(3, Logs.tail(0L, 0, Logs.I, "", "").size());
        assertEquals(2, Logs.tail(0L, 0, Logs.W, "", "").size());
        assertEquals(1, Logs.tail(0L, 0, Logs.E, "", "").size());

        List<Logs.Entry> byTag = Logs.tail(0L, 0, Logs.V, "xzaudio", "");
        assertEquals(2, byTag.size());

        List<Logs.Entry> byText = Logs.tail(0L, 0, Logs.V, "", "解码");
        assertEquals(1, byText.size());
        assertEquals("解码失败", byText.get(0).msg);
    }

    @Test
    public void limitKeepsNewestEntries() {
        for (int i = 0; i < 10; i++) {
            Logs.i("XZTest", "line-" + i);
        }
        List<Logs.Entry> last3 = Logs.tail(0L, 3, Logs.V, "", "");
        assertEquals(3, last3.size());
        assertEquals("line-7", last3.get(0).msg);
        assertEquals("line-9", last3.get(2).msg);
    }

    @Test
    public void throwableStackTraceIsCaptured() {
        Logs.e("XZTest", "出错了", new IllegalStateException("boom"));
        List<Logs.Entry> list = Logs.tail(0L, 0, Logs.E, "", "");
        assertEquals(1, list.size());
        String stack = list.get(0).stack;
        assertTrue(stack.contains("IllegalStateException"));
        assertTrue(stack.contains("boom"));
        assertTrue(stack.contains("LogsTest"));
    }

    @Test
    public void fileRecordOfIncludesStackAndOmitsTrailingNewline() {
        Logs.i("XZTest", "plain");
        Logs.e("XZCrash", "fatal", new IllegalStateException("boom"));
        List<Logs.Entry> list = Logs.tail(0L, 0, Logs.I, "", "");
        assertEquals(2, list.size());

        String plainRec = Logs.fileRecordOf(list.get(0));
        assertEquals(Logs.lineOf(list.get(0)), plainRec);
        assertFalse(plainRec.endsWith("\n"));

        String crashRec = Logs.fileRecordOf(list.get(1));
        assertTrue(crashRec.startsWith(Logs.lineOf(list.get(1)) + "\n"));
        assertTrue(crashRec.contains("IllegalStateException"));
        assertTrue(crashRec.contains("boom"));
        assertTrue(crashRec.contains("LogsTest"));
        assertFalse(crashRec.endsWith("\n"));
    }

    @Test
    public void dumpTextUsesLogcatLikeFormat() {
        Logs.i("XZTest", "hello");
        String text = Logs.dumpText(0L, Logs.I);
        assertTrue(text.contains("I/XZTest"));
        assertTrue(text.contains("hello"));
        assertNotNull(Logs.stampOf(System.currentTimeMillis()));
    }

    @Test
    public void clearEmptiesBuffer() {
        Logs.i("XZTest", "a");
        Logs.i("XZTest", "b");
        assertTrue(Logs.size() > 0);
        int cleared = Logs.clear();
        assertTrue(cleared >= 2);
        assertEquals(0, Logs.size());
        assertEquals(0, Logs.tail(0L, 0, Logs.V, "", "").size());
    }

    @Test
    public void platformLogStubDoesNotBreakRecording() {
        // JVM 里 android.util.Log 是 stub，调用会抛 RuntimeException；记录仍要成功
        Logs.d("XZTest", "stub-safe");
        List<Logs.Entry> list = Logs.tail(0L, 0, Logs.V, "", "stub-safe");
        assertEquals(1, list.size());
    }
}
