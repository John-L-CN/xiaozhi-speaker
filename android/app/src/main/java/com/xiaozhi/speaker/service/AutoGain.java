package com.xiaozhi.speaker.service;

/**
 * 语音门控自适应自动增益（AGC，参考 {@code zanjie1999/workdayAlarmClockAndroid} {@code AutoGain.kt}）：
 * <ul>
 *   <li>仅在疑似人声帧（超出噪声底 {@value #SPEECH_MARGIN_DB} dB）更新目标增益，绝不在静音期放大背景噪声；</li>
 *   <li>目标电平 {@value #TARGET_DB} dBFS，最高提升 {@value #MAX_GAIN_DB} dB（约 ×31.6），带 {@value #PEAK_CEILING_DB} dBFS 峰值封顶与 tanh 软限幅；</li>
 *   <li>支持 TTS 播报期间冻结增益调整（{@link #setFrozen(boolean)}），避免破坏核心回声门比值判断。</li>
 * </ul>
 */
public final class AutoGain {

    private static final float TARGET_DB = -22f;
    private static final float MAX_GAIN_DB = 22f;
    private static final float MIN_GAIN_DB = 0f;
    private static final float RISE_STEP_DB = 1.5f;
    private static final float FALL_STEP_DB = 3.0f;
    private static final float PEAK_CEILING_DB = -3f;
    /** 噪声底向上跟随速度（约 3 dB/s）：嘈杂房间能更快收敛，减少误把背景噪当轻声语音放大。 */
    private static final float NOISE_RISE_DB = 0.06f;
    /** 疑似人声相对噪声底的余量：9 dB 抑制 6~8 dB 的室内噪声起伏触发 AGC 泵浦。 */
    private static final float SPEECH_MARGIN_DB = 9f;
    private static final float NOISE_INIT_DB = -50f;
    private static final float SOFT_KNEE = 0.85f;
    /** 连续静音超过 15 帧（~300ms）后缓慢回落增益，防止说完话底噪被永久抬高卡死 VAD。 */
    private static final int RELEASE_HOLD_FRAMES = 15;
    private static final float RELEASE_STEP_DB = 0.5f;

    private float currentGainDb = 0f;
    private float noiseFloorDb = NOISE_INIT_DB;
    private int quietFrames;
    private boolean converged;
    private volatile boolean frozen;

    /** 重置噪声底与增益（重开采集会话或开始播放媒体时调用）。 */
    public synchronized void reset() {
        currentGainDb = 0f;
        noiseFloorDb = NOISE_INIT_DB;
        quietFrames = 0;
        converged = false;
    }

    /** 仅将当前残留增益清零（保留已适应的噪声底，用于音乐播放期间避免削波）。 */
    public synchronized void resetGain() {
        currentGainDb = 0f;
        quietFrames = 0;
        converged = false;
    }

    /** TTS 播放期间冻结增益步进更新，防止回声诱导增益漂移。 */
    public void setFrozen(boolean frozen) {
        this.frozen = frozen;
    }

    public boolean isFrozen() {
        return frozen;
    }

    public synchronized float currentGainDb() {
        return currentGainDb;
    }

    /** 原地处理一帧 16-bit PCM（{@code len <= buf.length}），返回本帧生效增益（dB）。 */
    public synchronized float process(short[] buf, int len) {
        if (buf == null || len <= 0) {
            return currentGainDb;
        }
        int n = Math.min(len, buf.length);

        long sumSq = 0L;
        int peak = 0;
        for (int i = 0; i < n; i++) {
            int s = buf[i];
            sumSq += (long) s * s;
            int abs = s < 0 ? -s : s;
            if (abs > peak) {
                peak = abs;
            }
        }
        double rms = Math.sqrt(sumSq / (double) n) / 32768.0;
        float rmsDb = rms <= 1e-6 ? -120f : (float) (20.0 * Math.log10(rms));
        double peakNorm = peak / 32768.0;
        float peakDb = peakNorm <= 1e-6 ? -120f : (float) (20.0 * Math.log10(peakNorm));

        float prevGainDb = currentGainDb;
        if (!frozen) {
            boolean isSpeech = rmsDb > (noiseFloorDb + SPEECH_MARGIN_DB) && rmsDb > -80f;
            if (!isSpeech && rmsDb > -115f) {
                if (rmsDb < noiseFloorDb) {
                    noiseFloorDb = noiseFloorDb + 0.30f * (rmsDb - noiseFloorDb);
                } else {
                    noiseFloorDb = Math.min(noiseFloorDb + NOISE_RISE_DB, rmsDb);
                }
                noiseFloorDb = clamp(noiseFloorDb, -95f, -28f);
            }

            if (isSpeech) {
                quietFrames = 0;
                float desired = clamp(TARGET_DB - rmsDb, MIN_GAIN_DB, MAX_GAIN_DB);
                float maxSafeByPeak = PEAK_CEILING_DB - peakDb;
                if (maxSafeByPeak < desired) {
                    desired = Math.max(MIN_GAIN_DB, maxSafeByPeak);
                }
                if (!converged) {
                    currentGainDb = desired;
                    converged = true;
                } else {
                    float diff = desired - currentGainDb;
                    if (diff > RISE_STEP_DB) {
                        currentGainDb += RISE_STEP_DB;
                    } else if (diff < -FALL_STEP_DB) {
                        currentGainDb -= FALL_STEP_DB;
                    } else {
                        currentGainDb = desired;
                    }
                }
                currentGainDb = clamp(currentGainDb, MIN_GAIN_DB, MAX_GAIN_DB);
            } else {
                if (peakDb + currentGainDb > PEAK_CEILING_DB) {
                    // 突发尖峰未判成语音时也迅速压低增益保护不削波
                    float safe = Math.max(MIN_GAIN_DB, PEAK_CEILING_DB - peakDb);
                    currentGainDb = Math.max(safe, currentGainDb - FALL_STEP_DB);
                }
                quietFrames++;
                if (quietFrames > RELEASE_HOLD_FRAMES && currentGainDb > MIN_GAIN_DB) {
                    // 静音保持期过后平滑回落，避免说完话后环境底噪仍被永久抬高 15~22 dB
                    currentGainDb = Math.max(MIN_GAIN_DB, currentGainDb - RELEASE_STEP_DB);
                    if (currentGainDb <= MIN_GAIN_DB) {
                        converged = false;
                    }
                }
            }
        }

        if (prevGainDb <= 0.01f && currentGainDb <= 0.01f) {
            return currentGainDb;
        }

        float g0 = dbToLinear(prevGainDb);
        float g1 = dbToLinear(currentGainDb);
        int rampLen = g1 < g0 ? Math.max(1, n / 4) : n;
        float kneeThreshold = 32768f * SOFT_KNEE;
        float kneeHeadroom = 32768f - kneeThreshold;

        for (int i = 0; i < n; i++) {
            float t = i < rampLen ? (i + 1f) / rampLen : 1f;
            float g = g0 + (g1 - g0) * t;
            float v = buf[i] * g;
            float av = Math.abs(v);
            if (av > kneeThreshold) {
                float limited = kneeThreshold + kneeHeadroom * (float) Math.tanh((av - kneeThreshold) / kneeHeadroom);
                v = v >= 0f ? limited : -limited;
            }
            int iv = Math.round(v);
            if (iv > 32767) {
                iv = 32767;
            } else if (iv < -32768) {
                iv = -32768;
            }
            buf[i] = (short) iv;
        }
        return currentGainDb;
    }

    private static float dbToLinear(float db) {
        return (float) Math.pow(10.0, db / 20.0);
    }

    private static float clamp(float v, float lo, float hi) {
        if (Float.isNaN(v)) {
            return lo;
        }
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
