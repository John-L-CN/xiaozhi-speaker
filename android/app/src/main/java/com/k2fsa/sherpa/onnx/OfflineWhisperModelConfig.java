package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class OfflineWhisperModelConfig}。 */
public class OfflineWhisperModelConfig {
    public String encoder = "";
    public String decoder = "";
    /** 多语种模型用；单语种（.en）模型忽略。 */
    public String language = "en";
    /** transcribe 或 translate。 */
    public String task = "transcribe";
    /** 末尾补的静音样本数。 */
    public int tailPaddings = 1000;
    public boolean enableTokenTimestamps = false;
    public boolean enableSegmentTimestamps = false;
    public QnnConfig qnnConfig = new QnnConfig();
}
