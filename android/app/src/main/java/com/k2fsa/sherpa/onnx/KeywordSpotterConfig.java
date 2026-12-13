package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class KeywordSpotterConfig}（离线唤醒词检测）。 */
public class KeywordSpotterConfig {
    public FeatureConfig featConfig = new FeatureConfig();
    public OnlineModelConfig modelConfig = new OnlineModelConfig();
    public int maxActivePaths = 4;
    public String keywordsFile = "keywords.txt";
    /** 命中加分（1.0~3.0，越大越偏向唤醒词）。 */
    public float keywordsScore = 1.5f;
    /** 命中门限（0.05~0.9，越小越灵敏）。 */
    public float keywordsThreshold = 0.25f;
    public int numTrailingBlanks = 2;
}
