package com.xiaozhi.speaker.service;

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
