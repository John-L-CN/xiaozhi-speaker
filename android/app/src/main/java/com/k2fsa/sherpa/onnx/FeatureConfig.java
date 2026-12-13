package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class FeatureConfig}（fbank 特征参数）。 */
public class FeatureConfig {
    public int sampleRate = 16000;
    public int featureDim = 80;
    public float dither = 0.0f;

    public FeatureConfig() {
    }

    public FeatureConfig(int sampleRate, int featureDim) {
        this.sampleRate = sampleRate;
        this.featureDim = featureDim;
    }
}
