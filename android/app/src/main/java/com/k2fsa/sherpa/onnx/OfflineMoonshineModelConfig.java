package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class OfflineMoonshineModelConfig}（v1 四件套 / v2 两件套）。 */
public class OfflineMoonshineModelConfig {
    public String preprocessor = "";
    public String encoder = "";
    public String uncachedDecoder = "";
    public String cachedDecoder = "";
    public String mergedDecoder = "";
    public QnnConfig qnnConfig = new QnnConfig();
}
