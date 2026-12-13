package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class OfflineRecognizerConfig}。 */
public class OfflineRecognizerConfig {
    public FeatureConfig featConfig = new FeatureConfig();
    public OfflineModelConfig modelConfig = new OfflineModelConfig();
    public HomophoneReplacerConfig hr = new HomophoneReplacerConfig();
    /** greedy_search（默认） 或 modified_beam_search。 */
    public String decodingMethod = "greedy_search";
    public int maxActivePaths = 4;
    public String hotwordsFile = "";
    public float hotwordsScore = 1.5f;
    public String ruleFsts = "";
    public String ruleFars = "";
    public float blankPenalty = 0.0f;
    public OfflineCtcFstDecoderConfig ctcFstDecoderConfig = new OfflineCtcFstDecoderConfig();
}
