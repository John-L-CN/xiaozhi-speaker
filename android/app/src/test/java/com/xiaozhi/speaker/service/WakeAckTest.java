package com.xiaozhi.speaker.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class WakeAckTest {

    @Test
    public void buildPaddedPcm_addsLeadAndTailSilenceAroundSpeech() {
        short[] speech = new short[]{100, -200, 300, -400};
        short[] padded = WakeAck.buildPaddedPcm(speech, 16000,
                WakeAck.LEAD_SILENCE_MS, WakeAck.TAIL_SILENCE_MS);

        int expectedLead = 16000 * WakeAck.LEAD_SILENCE_MS / 1000;
        int expectedTail = 16000 * WakeAck.TAIL_SILENCE_MS / 1000;
        assertEquals(expectedLead + speech.length + expectedTail, padded.length);

        for (int i = 0; i < expectedLead; i++) {
            assertEquals("lead silence at " + i, 0, padded[i]);
        }
        for (int i = 0; i < speech.length; i++) {
            assertEquals("speech sample at " + i, speech[i], padded[expectedLead + i]);
        }
        for (int i = expectedLead + speech.length; i < padded.length; i++) {
            assertEquals("tail silence at " + i, 0, padded[i]);
        }
    }

    @Test
    public void buildPaddedPcm_handlesEmptyAndNullSafely() {
        assertEquals(0, WakeAck.buildPaddedPcm(null, 16000, 220, 180).length);
        assertEquals(0, WakeAck.buildPaddedPcm(new short[0], 16000, 220, 180).length);
    }

    @Test
    public void totalDurationMs_includesLeadAndTailSilence() {
        // 6240 samples @ 16kHz = 390ms speech + 220ms lead + 180ms tail = 790ms
        int total = WakeAck.totalDurationMs(6240, 16000,
                WakeAck.LEAD_SILENCE_MS, WakeAck.TAIL_SILENCE_MS);
        assertEquals(390 + WakeAck.LEAD_SILENCE_MS + WakeAck.TAIL_SILENCE_MS, total);
        // 总 PCM 字节数应远大于 AudioTrack 最小 8192 字节缓冲，避免短音频未达启动阈值
        int totalBytes = total * 16 * 2;
        assertTrue("totalBytes=" + totalBytes, totalBytes >= 24000);
    }

    @Test
    public void readyFrameCount_triggersBeforeFullTailDrain() {
        short[] padded = WakeAck.buildPaddedPcm(new short[6240], 16000,
                WakeAck.LEAD_SILENCE_MS, WakeAck.TAIL_SILENCE_MS);
        long ready = WakeAck.readyFrameCount(6240, 16000,
                WakeAck.LEAD_SILENCE_MS, WakeAck.READY_TAIL_MS, padded.length);
        long expected = (16000L * WakeAck.LEAD_SILENCE_MS / 1000L)
                + 6240L
                + (16000L * WakeAck.READY_TAIL_MS / 1000L);
        assertEquals(expected, ready);
        assertTrue("ready should be earlier than full tail", ready < padded.length);
    }

    @Test
    public void resample_preservesApproximateDuration() {
        short[] src = new short[6240];
        src[1000] = 12345;
        short[] dst = WakeAck.resample(src, 16000, 44100);
        int expected = (int) (6240L * 44100 / 16000);
        assertEquals(expected, dst.length);
    }
}
