package com.k2fsa.sherpa.onnx;

/**
 * Kotlin: {@code data class OnlineModelConfig}（v2.0.4）。
 *
 * <p>JNI 的 {@code GetOnlineModelConfig} 会把这里的<b>每一个</b>子配置对象取出来读字段：
 * 字段名、类型（{@code L…;}/{@code I}/{@code Z}）都必须与 Kotlin 原样一致，
 * 且子对象不能为 null——所以虽然只用 transducer，其它子配置也要保留并初始化。
 */
public class OnlineModelConfig {
    public OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
    public OnlineParaformerModelConfig paraformer = new OnlineParaformerModelConfig();
    public OnlineZipformer2CtcModelConfig zipformer2Ctc = new OnlineZipformer2CtcModelConfig();
    public OnlineNeMoCtcModelConfig neMoCtc = new OnlineNeMoCtcModelConfig();
    public OnlineToneCtcModelConfig toneCtc = new OnlineToneCtcModelConfig();
    public KaldiModelConfig kaldi = new KaldiModelConfig();
    public String tokens = "";
    public int numThreads = 1;
    public boolean debug = false;
    public String provider = "cpu";
    /** zipformer2 / conformer / paraformer …，空串由 sherpa 依模型元数据推断。 */
    public String modelType = "";
    public String modelingUnit = "";
    public String bpeVocab = "";
}
