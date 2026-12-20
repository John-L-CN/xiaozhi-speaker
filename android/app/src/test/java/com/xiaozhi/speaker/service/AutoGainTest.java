package com.xiaozhi.speaker.service;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@link AutoGain} 远场自动增益与冻结门控单元测试（纯 JVM）。 */
public class AutoGainTest {

    private static short[] sineFrame(double ampNorm) {
        short[] out = new short[320];
        for (int i = 0; i < out.length; i++) {
            double v = ampNorm * Math.sin(2.0 * Math.PI * 350.0 * i / 16000.0);
            out[i] = (short) Math.round(v * 32767.0);
        }
        return out;
    }

    private static double rmsDb(short[] buf) {
        long sq = 0;
        for (short s : buf) {
            sq += (long) s * s;
        }
        double r = Math.sqrt(sq / (double) buf.length) / 32768.0;
        return r <= 1e-6 ? -120.0 : 20.0 * Math.log10(r);
    }

    @Test
    public void boostsFarFieldQuietSpeechWithoutClipping() {
        AutoGain agc = new AutoGain();
        // 先喂静音底噪 (-65 dBFS) 让噪声底适应房间水平
        for (int i = 0; i < 20; i++) {
            agc.process(sineFrame(0.0008), 320);
        }
        assertEquals(0f, agc.currentGainDb(), 0.5f);

        // 模拟远距离轻声语音（约 -48 dBFS）
        short[] speech = sineFrame(0.0056);
        float gainDb = agc.process(speech, 320);
        assertTrue("应明显提升远场语音增益（期望 > +15 dB），实测=" + gainDb, gainDb >= 15f && gainDb <= 30f);

        // 连续几帧收敛后输出电平应接近目标 -22 dBFS
        for (int i = 0; i < 6; i++) {
            speech = sineFrame(0.0056);
            agc.process(speech, 320);
        }
        double outDb = rmsDb(speech);
        assertTrue("收敛后输出电平应位于 -28..-16 dBFS，实测=" + outDb, outDb >= -28.0 && outDb <= -16.0);
    }

    @Test
    public void protectsLoudNearFieldVoiceAndRespectsFreeze() {
        AutoGain agc = new AutoGain();
        // 近场大声 (-9 dBFS = ~0.5 peak) 不应盲目加正增益或削波
        short[] loud = sineFrame(0.5);
        float gainDb = agc.process(loud, 320);
        assertEquals(0f, gainDb, 0.01f);

        // TTS 播报期间冻结：增益值不得继续爬升或漂移
        agc.reset();
        agc.setFrozen(true);
        for (int i = 0; i < 15; i++) {
            agc.process(sineFrame(0.01), 320);
        }
        assertEquals(0f, agc.currentGainDb(), 0.01f);
    }

    @Test
    public void decaysGainAfterSpeechEnds() {
        AutoGain agc = new AutoGain();
        // 先适应 -65 dBFS 静音底噪
        for (int i = 0; i < 20; i++) {
            agc.process(sineFrame(0.0008), 320);
        }
        // 说一句轻声话拉高增益
        float boosted = agc.process(sineFrame(0.0056), 320);
        assertTrue("应提升远场增益，实测=" + boosted, boosted >= 15f);

        // 持续静音 ~1.6s（80 帧 × 20ms）：增益应平滑回落，不再永久锁死高位
        for (int i = 0; i < 80; i++) {
            agc.process(sineFrame(0.0008), 320);
        }
        assertEquals("静音后增益应回落到 0 dB", 0f, agc.currentGainDb(), 0.5f);
    }

    @Test
    public void resetGainClearsLeftoverBoostForMedia() {
        AutoGain agc = new AutoGain();
        for (int i = 0; i < 20; i++) {
            agc.process(sineFrame(0.0008), 320);
        }
        assertTrue(agc.process(sineFrame(0.0056), 320) >= 15f);
        agc.resetGain();
        assertEquals(0f, agc.currentGainDb(), 0.01f);
    }
}
