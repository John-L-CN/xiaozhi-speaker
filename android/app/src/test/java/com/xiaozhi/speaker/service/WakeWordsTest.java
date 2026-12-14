package com.xiaozhi.speaker.service;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 唤醒词 → KWS keywords.txt 的纯 JVM 单测。
 *
 * <p>真 tokens.txt 在 {@code src/main/assets/models/kws/}（构建期由
 * scripts/fetch-models.sh 拉取）；缺失时相关断言自动跳过，避免新克隆直接红。
 */
public class WakeWordsTest {

    private static String readTokens() {
        File f = new File("src/main/assets/models/kws/tokens.txt");
        if (!f.isFile()) {
            return null;
        }
        try {
            InputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[(int) f.length()];
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n <= 0) {
                        break;
                    }
                    off += n;
                }
                return new String(buf, 0, off, "UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    @Test
    public void defaultWordsBuildPresetLines() {
        WakeWords.Built b = WakeWords.build(null, null);
        assertEquals(3, b.labels.size());
        assertTrue(b.labels.contains("小智小智"));
        assertTrue(b.labels.contains("小智同学"));
        assertTrue(b.labels.contains("你好小智"));
        assertTrue(b.keywordsText.contains("@小智小智"));
        assertTrue(b.keywordsText.contains("@小智同学"));
        assertTrue(b.keywordsText.contains("@你好小智"));
        assertTrue(b.keywordsText.endsWith("\n"));
    }

    @Test
    public void presetsMatchRealTokensTxt() {
        String tokens = readTokens();
        if (tokens == null) {
            return; // 没拉模型（干净克隆）：跳过
        }
        Set<String> set = WakeWords.parseTokenSet(tokens);
        assertTrue("tokens.txt 应解析出上百个 token", set.size() > 100);
        WakeWords.Built b = WakeWords.build("小智小智,小智同学,你好小智", set);
        assertEquals(3, b.labels.size());
        for (String line : b.keywordsText.split("\n")) {
            if (line.trim().length() == 0) {
                continue;
            }
            assertEquals("每行都应该通过校验：" + line, null, WakeWords.validateLine(line, set));
        }
        // 一个已知 token 必须存在，否则说明 tokens.txt 换了
        assertTrue(set.contains("iǎo"));
    }

    @Test
    public void customPinyinLineAccepted() {
        String tokens = readTokens();
        WakeWords.Built b = WakeWords.build("x iǎo zh ì @小智", tokens == null ? null
                : WakeWords.parseTokenSet(tokens));
        assertTrue(b.keywordsText.contains("@小智"));
        assertTrue(b.labels.contains("小智"));
    }

    @Test
    public void unknownTokenIsRejectedAndFallsBack() {
        Set<String> fake = new java.util.HashSet<String>();
        fake.add("n");
        WakeWords.Built b = WakeWords.build("q q q @瞎写", fake);
        assertTrue(b.labels.contains("小智小智") && b.labels.contains("小智同学")
                && b.labels.contains("你好小智"));
        for (String line : b.keywordsText.split("\n")) {
            assertFalse(line.startsWith("q "));
        }
        assertFalse(b.warnings.isEmpty());
    }

    @Test
    public void onlyThreeBuiltInKeywordsArePresets() {
        WakeWords.Built b = WakeWords.build("你好小咩,嗨小智", null);
        assertEquals(3, b.labels.size());
        assertFalse(b.labels.contains("你好小咩"));
        assertFalse(b.labels.contains("嗨小智"));
        assertFalse(b.warnings.isEmpty());
    }

    @Test
    public void bareChineseWordIsNotSilentlyAccepted() {
        WakeWords.Built b = WakeWords.build("小智小智", null);
        assertEquals(1, b.labels.size());
        assertTrue(b.labels.contains("小智小智"));
    }

    @Test
    public void thresholdPercentMapping() {
        assertEquals(25, WakeWords.thresholdPercent(0.5f));
        assertEquals(10, WakeWords.thresholdPercent(1f));
        assertEquals(50, WakeWords.thresholdPercent(0f));
        assertEquals(0.25f, WakeWords.thresholdFloat(0.5f), 1e-6);
        // 越界 clamp
        assertEquals(10, WakeWords.thresholdPercent(2f));
        assertEquals(50, WakeWords.thresholdPercent(-1f));
    }

    @Test
    public void parseTokenSetTakesFirstField() {
        Set<String> s = WakeWords.parseTokenSet("<blk> 0\nA 3\nzh 12\n");
        assertTrue(s.contains("<blk>"));
        assertTrue(s.contains("A"));
        assertTrue(s.contains("zh"));
        assertFalse(s.contains("3"));
    }
}
