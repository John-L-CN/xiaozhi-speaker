package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class OfflineSenseVoiceModelConfig}。 */
public class OfflineSenseVoiceModelConfig {
    public String model = "";
    /** 空串 = 自动；zh/en/ja/ko/yue 可选。 */
    public String language = "";
    /** 反向文本正则化（把「二零二五」写成「2025」）。 */
    public boolean useInverseTextNormalization = true;
    public QnnConfig qnnConfig = new QnnConfig();
}
