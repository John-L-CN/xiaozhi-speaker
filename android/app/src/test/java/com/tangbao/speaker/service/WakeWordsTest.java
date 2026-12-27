package com.tangbao.speaker.service;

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
        assertTrue(b.labels.contains("糖包糖包"));
        assertTrue(b.labels.contains("你好糖包"));
        assertTrue(b.labels.contains("糖包你好"));
        assertTrue(b.keywordsText.contains("@糖包糖包"));
        assertTrue(b.keywordsText.contains("@你好糖包"));
        assertTrue(b.keywordsText.contains("@糖包你好"));
        // 默认就应该带上加权与门限（默认更灵敏：:2.50 / #0.150）
        assertTrue(b.keywordsText.contains(":2.50"));
        assertTrue(b.keywordsText.contains("#0.150"));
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
        WakeWords.Built b = WakeWords.build("糖包糖包,你好糖包,糖包你好", set);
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
        WakeWords.Built b = WakeWords.build("t áng b āo @糖包", tokens == null ? null
                : WakeWords.parseTokenSet(tokens));
        assertTrue(b.keywordsText.contains("@糖包"));
        assertTrue(b.labels.contains("糖包"));
    }

    @Test
    public void unknownTokenIsRejectedAndFallsBack() {
        Set<String> fake = new java.util.HashSet<String>();
        fake.add("n");
        WakeWords.Built b = WakeWords.build("q q q @瞎写", fake);
        assertTrue(b.labels.contains("糖包糖包") && b.labels.contains("你好糖包")
                && b.labels.contains("糖包你好"));
        for (String line : b.keywordsText.split("\n")) {
            assertFalse(line.startsWith("q "));
        }
        assertFalse(b.warnings.isEmpty());
    }

    @Test
    public void invalidNonChineseWordsAreRejectedAndFallBack() {
        WakeWords.Built b = WakeWords.build("hello,小", null);
        assertEquals(3, b.labels.size());
        assertFalse(b.labels.contains("hello"));
        assertFalse(b.labels.contains("小"));
        assertTrue(b.labels.contains("糖包你好"));
        assertFalse(b.warnings.isEmpty());
    }

    @Test
    public void bareChineseWordIsNotSilentlyAccepted() {
        WakeWords.Built b = WakeWords.build("糖包糖包", null);
        assertEquals(1, b.labels.size());
        assertTrue(b.labels.contains("糖包糖包"));
    }

    @Test
    public void chineseCustomWordsConvertToPhonemeLines() {
        String tokens = readTokens();
        Set<String> set = tokens == null ? null : WakeWords.parseTokenSet(tokens);
        WakeWords.Built b = WakeWords.build("糖包糖包,小爱同学,你好小度", set);
        assertTrue(b.labels.contains("糖包糖包"));
        assertTrue("中文自定义唤醒词应生效：" + b.warnings, b.labels.contains("小爱同学"));
        assertTrue("中文自定义唤醒词应生效：" + b.warnings, b.labels.contains("你好小度"));
        assertTrue(b.keywordsText.contains("@小爱同学"));
        assertTrue(b.keywordsText.contains("@你好小度"));
        if (set != null) {
            for (String line : b.keywordsText.split("\n")) {
                if (line.trim().length() == 0) {
                    continue;
                }
                assertEquals("每行都应该通过真实 tokens 校验：" + line, null, WakeWords.validateLine(line, set));
            }
        }
    }

    @Test
    public void phonemeConversionHandlesCommonSyllables() {
        assertEquals("t áng b āo", WakePinyin.toPhonemes("糖包"));
        assertEquals("n ǐ h ǎo", WakePinyin.toPhonemes("你好"));
        assertEquals("sh ì j iè", WakePinyin.toPhonemes("世界"));
        assertEquals("ch ōng f ēng", WakePinyin.toPhonemes("冲锋"));
        assertTrue(WakePinyin.isChineseWord("小爱同学"));
        assertFalse(WakePinyin.isChineseWord("小A"));
        assertFalse(WakePinyin.isChineseWord("小"));
    }

    @Test
    public void tunedLinesCarryBoostAndThreshold() {
        WakeWords.Built b = WakeWords.build("糖包糖包", null, 0.12f, 3.0f);
        assertEquals(1, b.labels.size());
        for (String line : b.keywordsText.split("\n")) {
            if (line.trim().length() == 0) {
                continue;
            }
            assertTrue("应有加权： " + line, line.contains(":3.00"));
            assertTrue("应有门限： " + line, line.contains("#0.120"));
            assertEquals(null, WakeWords.validateLine(line, null));
        }
    }

    @Test
    public void tuneKeepsUserWrittenTuning() {
        String line = "t áng b āo t áng b āo :1.5 #0.4 @糖包糖包";
        assertEquals(line, WakeWords.tune(line, 0.1f, 3.0f));
    }

    @Test
    public void autoThresholdWritesNoHash() {
        WakeWords.Built b = WakeWords.build("糖包你好", null, 0f, 2.0f);
        assertTrue(b.keywordsText.contains(":2.00"));
        assertFalse("门限=0（自动）时不应写 #", b.keywordsText.contains("#"));
    }

    @Test
    public void kwsTuningIsClamped() {
        assertEquals(0f, WakeWords.clampKwsThreshold(0f), 1e-6);
        assertEquals(0.05f, WakeWords.clampKwsThreshold(0.01f), 1e-6);
        assertEquals(0.6f, WakeWords.clampKwsThreshold(9f), 1e-6);
        assertEquals(1.0f, WakeWords.clampKwsBoost(0.2f), 1e-6);
        assertEquals(4.0f, WakeWords.clampKwsBoost(9f), 1e-6);
        assertEquals("自动", WakeWords.kwsThresholdText(0f));
        assertEquals("15%", WakeWords.kwsThresholdText(0.15f));
    }

    @Test
    public void parseTokenSetTakesFirstField() {
        Set<String> s = WakeWords.parseTokenSet("<blk> 0\nA 3\nzh 12\n");
        assertTrue(s.contains("<blk>"));
        assertTrue(s.contains("A"));
        assertTrue(s.contains("zh"));
        assertFalse(s.contains("3"));
    }

    @Test
    public void wakeLevelMappingMatchesRustTable() {
        // 这张表与 rust/core/src/config.rs 的 wake_level_unifies_dtw_and_kws_thresholds 一一对应
        assertEquals(0.30f, WakeWords.levelSensitivity(WakeWords.LEVEL_CONSERVATIVE), 1e-6);
        assertEquals(0.62f, WakeWords.levelSensitivity(WakeWords.LEVEL_STANDARD), 1e-6);
        assertEquals(0.85f, WakeWords.levelSensitivity(WakeWords.LEVEL_SENSITIVE), 1e-6);
        assertEquals(0.20f, WakeWords.levelKwsThreshold(WakeWords.LEVEL_CONSERVATIVE), 1e-6);
        assertEquals(0.15f, WakeWords.levelKwsThreshold(WakeWords.LEVEL_STANDARD), 1e-6);
        assertEquals(0.12f, WakeWords.levelKwsThreshold(WakeWords.LEVEL_SENSITIVE), 1e-6);
        assertEquals(0.674f, WakeWords.effectiveDtwThreshold(WakeWords.LEVEL_CONSERVATIVE, 0f), 1e-3);
        assertEquals(0.604f, WakeWords.effectiveDtwThreshold(WakeWords.LEVEL_STANDARD, 0f), 1e-3);
        assertEquals(0.553f, WakeWords.effectiveDtwThreshold(WakeWords.LEVEL_SENSITIVE, 0f), 1e-3);
    }

    @Test
    public void wakeLevelOverridesLegacyKnobs() {
        assertEquals(0.12f, WakeWords.effectiveKwsThreshold("sensitive", 0.1f, 0.30f), 1e-6);
        assertEquals(2.5f, WakeWords.effectiveKwsBoost("sensitive", 3.8f), 1e-6);
        // 没有档位的旧配置原样沿用旧优先级
        assertEquals(0.30f, WakeWords.effectiveKwsThreshold("", 0.5f, 0.30f), 1e-6);
        assertEquals(0.15f, WakeWords.effectiveKwsThreshold("", 0.5f, 0f), 1e-6);
        assertEquals(3.8f, WakeWords.effectiveKwsBoost("", 3.8f), 1e-6);
        assertEquals("", WakeWords.normalizeLevel("bogus"));
        assertEquals("", WakeWords.normalizeLevel(null));
        assertEquals("standard", WakeWords.normalizeLevel(" STANDARD "));
    }

    @Test
    public void wakeLevelPatchWritesDerivedFields() {
        String p = WakeWords.patchForLevel("sensitive");
        assertTrue(p, p.contains("\"level\":\"sensitive\""));
        assertTrue(p, p.contains("\"sensitivity\":0.85"));
        assertTrue(p, p.contains("\"threshold\":0.553"));
        assertTrue(p, p.contains("\"kwsThreshold\":0.120"));
        assertTrue(p, p.contains("\"kwsScore\":2.50"));
        assertEquals(WakeWords.LEVEL_SENSITIVE, WakeWords.levelOf(0.9f));
        assertEquals(WakeWords.LEVEL_STANDARD, WakeWords.levelOf(0.62f));
        assertEquals(WakeWords.LEVEL_CONSERVATIVE, WakeWords.levelOf(0.2f));
    }

    @Test
    public void plainChineseWordUsesAutoPhonemes() {
        // 普通中文自定义词自动转一行音素
        WakeWords.Built b = WakeWords.build("糖包同学", null);
        assertEquals(1, b.labels.size());
        assertTrue(b.labels.contains("糖包同学"));
        assertEquals(1, b.keywordsText.trim().split("\n").length);
    }

    @Test
    public void explicitKwsThresholdWinsAndIsClamped() {
        assertEquals(0.30f, WakeWords.effectiveKwsThreshold("", 0.5f, 0.30f), 1e-6);
        assertEquals(0.60f, WakeWords.effectiveKwsThreshold("", 0.5f, 9f), 1e-6);
        assertEquals(0.05f, WakeWords.effectiveKwsThreshold("", 0.5f, 0.01f), 1e-6);
        // 无档位且显式门限 <= 0：按 levelOf(sensitivity) 落到三档门限
        assertEquals(0.12f, WakeWords.effectiveKwsThreshold("", 0.9f, 0f), 1e-6);
        assertEquals(0.20f, WakeWords.effectiveKwsThreshold("", 0.2f, 0f), 1e-6);
        assertEquals(0.15f, WakeWords.effectiveKwsThreshold("", 0.5f, 0f), 1e-6);
    }

    @Test
    public void labelsTextJoinsCustomAndBuiltinLabels() {
        assertEquals("豆包你好、糖包糖包", WakeWords.labelsText("豆包你好,糖包糖包"));
        assertEquals("糖包糖包、你好糖包、糖包你好", WakeWords.labelsText(""));
        assertEquals("豆包你好", WakeWords.labelsText("d òu b āo n ǐ h ǎo @豆包你好"));
        assertEquals(4, WakeWords.MAX_ACTIVE_PATHS);
        assertEquals(0.084f, WakeWords.customKwsThreshold(0.12f), 1e-6);
        assertEquals(0.105f, WakeWords.customKwsThreshold(0.15f), 1e-6);
        assertEquals(0.08f, WakeWords.customKwsThreshold(0.10f), 1e-6);
        assertEquals(0f, WakeWords.customKwsThreshold(0f), 1e-6);
        assertEquals(3.0f, WakeWords.customKwsBoost(2.5f), 1e-6);
        assertEquals(3.5f, WakeWords.customKwsBoost(3.5f), 1e-6);
        WakeWords.Built tuned = WakeWords.build("豆包你好,糖包糖包", null, 0.12f, 2.5f);
        assertTrue(tuned.keywordsText.contains("d òu b āo n ǐ h ǎo :3.00 #0.084 @豆包你好"));
        assertTrue(tuned.keywordsText.contains("t áng b āo t áng b āo :2.50 #0.120 @糖包糖包"));
    }
}
