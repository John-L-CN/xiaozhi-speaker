package com.xiaozhi.speaker.lyrics;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** LRC 解析与歌词候选匹配的纯 JVM 单元测试。 */
public class LyricsTest {

    @Test
    public void parsesTimestampsAndSortsStably() {
        List<LrcLine> lines = LrcParser.parse(
                "[ti:枫]\n[ar:周杰伦]\n"
                        + "[00:22.41]乌云在我们心里搁下一块阴影\n"
                        + "[00:29.5]我聆听沉寂已久的心情\n"
                        + "[01:02.100]把故事继续\n");
        assertEquals(3, lines.size());
        assertEquals(22410, lines.get(0).timeMs);
        assertEquals("乌云在我们心里搁下一块阴影", lines.get(0).text);
        assertEquals(29500, lines.get(1).timeMs);
        assertEquals(62100, lines.get(2).timeMs);
    }

    @Test
    public void supportsMultipleTagsEnhancedTagsAndOffset() {
        List<LrcLine> lines = LrcParser.parse(
                "\ufeff[offset:500]\r\n"
                        + "[00:01.00][00:03.5]Hello <00:01.20>world\r\n"
                        + "[00:01.00]第二句\r\n");
        assertEquals(2, lines.size());
        assertEquals(1500, lines.get(0).timeMs);
        assertEquals("Hello world / 第二句", lines.get(0).text);
        assertEquals(4000, lines.get(1).timeMs);
        assertEquals("Hello world", lines.get(1).text);
    }

    @Test
    public void ignoresPlainTextAndMetadataOnly() {
        assertTrue(LrcParser.parse("just some plain text\nwith lines").isEmpty());
        assertTrue(LrcParser.parse("[ti:title]\n[ar:artist]\n[by:]").isEmpty());
        assertTrue(LrcParser.parse("").isEmpty());
        assertTrue(LrcParser.parse(null).isEmpty());
    }

    @Test
    public void indexAtReturnsNearestCurrentLine() {
        List<LrcLine> lines = LrcParser.parse(
                "[00:01.00]one\n[00:03.00]two\n[00:05.50]three\n");
        assertEquals(0, LrcParser.indexAt(lines, 0));
        assertEquals(0, LrcParser.indexAt(lines, 1000));
        assertEquals(0, LrcParser.indexAt(lines, 2999));
        assertEquals(1, LrcParser.indexAt(lines, 3000));
        assertEquals(2, LrcParser.indexAt(lines, 999999));
        assertEquals(-1, LrcParser.indexAt(null, 1000));
        assertEquals(-1, LrcParser.indexAt(LrcParser.parse("no time"), 1000));
    }

    @Test
    public void matchesTitleAndArtistButRejectsCovers() {
        int exact = LyricsRepository.scoreCandidate("枫", "周杰伦", "枫", "周杰伦", 275, 275);
        assertTrue(exact > 0);
        int noArtist = LyricsRepository.scoreCandidate("枫", "", "枫", "任何人", 0, 0);
        assertTrue(noArtist > 0);

        int wrongArtist = LyricsRepository.scoreCandidate("枫", "周杰伦", "枫", "阿杰", 268, 268);
        assertTrue(wrongArtist < 0);
        int cover = LyricsRepository.scoreCandidate("枫", "周杰伦", "枫 (温柔女声版)", "钢盔二公主", 275, 276);
        assertTrue(cover < 0);
        int titleMismatch = LyricsRepository.scoreCandidate("枫", "周杰伦", "晴天", "周杰伦", 275, 269);
        assertTrue(titleMismatch < 0);
    }

    @Test
    public void normalizesVersionSuffixesAndArtistLists() {
        assertEquals("枫", LyricsRepository.normalizeTitle("枫 (Live)"));
        assertEquals("晴天", LyricsRepository.normalizeTitle("[伴奏] 晴天"));
        assertEquals("周杰伦/jaychou", LyricsRepository.normalizeArtist("周杰伦 / Jay Chou"));
        assertEquals("周杰伦/费玉清", LyricsRepository.normalizeArtist("周杰伦、费玉清"));
        assertTrue(LyricsRepository.scoreCandidate("千里之外", "周杰伦",
                "千里之外", "周杰伦/费玉清", 0, 0) > 0);
        assertFalse(LyricsRepository.normalizeTitle(").( ").length() > 0);
    }
}
