package com.tangbao.speaker.service;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

/** {@link MusicPlayer} 播放模式归一化与非重复洗牌随机队列单元测试。 */
public class MusicPlayerModeTest {

    @Test
    public void normalizesPlayModes() {
        assertEquals(MusicPlayer.MODE_SINGLE, MusicPlayer.normalizePlayMode("single"));
        assertEquals(MusicPlayer.MODE_SINGLE, MusicPlayer.normalizePlayMode("单曲循环"));
        assertEquals(MusicPlayer.MODE_SINGLE, MusicPlayer.normalizePlayMode("loop_single"));
        assertEquals(MusicPlayer.MODE_SHUFFLE, MusicPlayer.normalizePlayMode("shuffle"));
        assertEquals(MusicPlayer.MODE_SHUFFLE, MusicPlayer.normalizePlayMode("随机播放"));
        assertEquals(MusicPlayer.MODE_ORDER, MusicPlayer.normalizePlayMode("order"));
        assertEquals(MusicPlayer.MODE_ORDER, MusicPlayer.normalizePlayMode("顺序播放"));
        assertEquals(MusicPlayer.MODE_ORDER, MusicPlayer.normalizePlayMode("unknown"));
        assertEquals(MusicPlayer.MODE_ORDER, MusicPlayer.normalizePlayMode(null));
    }

    @Test
    public void completionFollowsQueueKindAndRequestedMode() {
        // 单曲/搜索结果：默认播放一遍；只有显式单曲循环才重播
        assertEquals(MusicPlayer.COMPLETE_STOP,
                MusicPlayer.completionAction(MusicPlayer.KIND_SINGLE, MusicPlayer.MODE_ORDER, 0, 5));
        assertEquals(MusicPlayer.COMPLETE_STOP,
                MusicPlayer.completionAction(MusicPlayer.KIND_SINGLE, MusicPlayer.MODE_SHUFFLE, 0, 5));
        assertEquals(MusicPlayer.COMPLETE_REPLAY,
                MusicPlayer.completionAction(MusicPlayer.KIND_SINGLE, MusicPlayer.MODE_SINGLE, 0, 1));

        // 歌单：顺序/随机按队列继续循环，单曲循环保持
        assertEquals(MusicPlayer.COMPLETE_NEXT,
                MusicPlayer.completionAction(MusicPlayer.KIND_PLAYLIST, MusicPlayer.MODE_ORDER, 3, 4));
        assertEquals(MusicPlayer.COMPLETE_NEXT,
                MusicPlayer.completionAction(MusicPlayer.KIND_PLAYLIST, MusicPlayer.MODE_SHUFFLE, 3, 4));
        assertEquals(MusicPlayer.COMPLETE_REPLAY,
                MusicPlayer.completionAction(MusicPlayer.KIND_PLAYLIST, MusicPlayer.MODE_SINGLE, 3, 4));

        // 绘本：按章节顺序播完整个专辑就停，最后一章绝不回绕
        assertEquals(MusicPlayer.COMPLETE_NEXT,
                MusicPlayer.completionAction(MusicPlayer.KIND_BOOK, MusicPlayer.MODE_ORDER, 0, 3));
        assertEquals(MusicPlayer.COMPLETE_STOP,
                MusicPlayer.completionAction(MusicPlayer.KIND_BOOK, MusicPlayer.MODE_ORDER, 2, 3));
        assertEquals(MusicPlayer.COMPLETE_STOP,
                MusicPlayer.completionAction(MusicPlayer.KIND_BOOK, MusicPlayer.MODE_SINGLE, 2, 3));

        assertEquals(MusicPlayer.KIND_BOOK, MusicPlayer.queueKindFor("", "listenbook"));
        assertEquals(MusicPlayer.KIND_PLAYLIST, MusicPlayer.queueKindFor("助眠歌单", "kw"));
        assertEquals(MusicPlayer.KIND_SINGLE, MusicPlayer.queueKindFor("", "kw"));
    }

    @Test
    public void bookFailureNeverFallsBackToMusicSearch() {
        assertEquals(false, MusicPlayer.allowsMusicSearchFallback(MusicPlayer.KIND_BOOK));
        assertEquals(true, MusicPlayer.allowsMusicSearchFallback(MusicPlayer.KIND_SINGLE));
        assertEquals(true, MusicPlayer.allowsMusicSearchFallback(MusicPlayer.KIND_PLAYLIST));
    }

    @Test
    public void shufflePlaysAllTracksWithoutRepeatingUntilCycleCompletes() {
        List<Integer> bag = new ArrayList<Integer>();
        List<Integer> history = new ArrayList<Integer>();
        Random rng = new Random(42L);
        int cur = 0;
        Set<Integer> visited = new HashSet<Integer>();
        visited.add(cur);

        for (int step = 0; step < 4; step++) {
            int next = MusicPlayer.nextShuffleIndex(bag, history, 5, cur, rng);
            assertNotEquals(cur, next);
            visited.add(next);
            cur = next;
        }
        assertEquals("5 首歌曲的一轮洗牌应覆盖全部 5 首不重复", 5, visited.size());

        // 回退上一首应按 history 准确倒回
        int back1 = MusicPlayer.prevShuffleIndex(history, 5, cur);
        assertEquals(4, history.size() + 1);
        assertNotEquals(cur, back1);
    }
}
