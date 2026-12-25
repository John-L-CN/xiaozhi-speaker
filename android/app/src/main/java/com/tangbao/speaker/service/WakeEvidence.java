package com.tangbao.speaker.service;

import java.util.Arrays;

/** 只对模型候选做复核，不裁剪送给解码器的弱音节。每帧 16 kHz / 20 ms。 */
final class WakeEvidence {
    private final float[] levels = new float[70];
    private int next, size;

    void clear() { next = size = 0; }

    void push(short[] pcm, int len) {
        double sum = 0, power = 0;
        for (int i = 0; i < len; i++) {
            double v = pcm[i];
            sum += v;
            power += v * v;
        }
        double mean = sum / len;
        double variance = Math.max(1, power / len - mean * mean);
        levels[next] = (float) (10 * Math.log10(variance / 1073741824.0));
        next = (next + 1) % levels.length;
        if (size < levels.length) size++;
    }

    boolean supportsHit(boolean sensitive) {
        if (size < 10) return false;
        float[] sorted = Arrays.copyOf(levels, size);
        Arrays.sort(sorted);
        float floor = sorted[size / 5];
        float threshold = Math.max(-78f, floor + (sensitive ? 2f : 3.5f));
        int active = 0;
        for (float db : sorted) if (db >= threshold) active++;
        return active >= (sensitive ? 5 : 7);
    }
}
