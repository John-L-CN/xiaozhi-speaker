package com.k2fsa.sherpa.onnx;

/**
 * Kotlin: {@code data class OfflineModelConfig}。
 *
 * <p>JNI（v2.0.4 {@code offline-recognizer.cc::GetOfflineConfig}）会把这里的
 * <b>每一个</b> 子配置对象都取出来读字段：字段名、类型签名（{@code L…;}、{@code I}、
 * {@code F}、{@code Z}）都必须是 Kotlin 里的原样，且子对象不能为 null。
 * 所以虽然本工程只用 transducer，其它子配置也必须保留并初始化成空对象。
 */
public class OfflineModelConfig {
    public OfflineTransducerModelConfig transducer = new OfflineTransducerModelConfig();
    public OfflineParaformerModelConfig paraformer = new OfflineParaformerModelConfig();
    public OfflineWhisperModelConfig whisper = new OfflineWhisperModelConfig();
    public OfflineFireRedAsrModelConfig fireRedAsr = new OfflineFireRedAsrModelConfig();
    public OfflineMoonshineModelConfig moonshine = new OfflineMoonshineModelConfig();
    public OfflineNemoEncDecCtcModelConfig nemo = new OfflineNemoEncDecCtcModelConfig();
    public OfflineSenseVoiceModelConfig senseVoice = new OfflineSenseVoiceModelConfig();
    public OfflineDolphinModelConfig dolphin = new OfflineDolphinModelConfig();
    public OfflineZipformerCtcModelConfig zipformerCtc = new OfflineZipformerCtcModelConfig();
    public OfflineWenetCtcModelConfig wenetCtc = new OfflineWenetCtcModelConfig();
    public OfflineOmnilingualAsrCtcModelConfig omnilingual =
            new OfflineOmnilingualAsrCtcModelConfig();
    public OfflineMedAsrCtcModelConfig medasr = new OfflineMedAsrCtcModelConfig();
    public OfflineFunAsrNanoModelConfig funasrNano = new OfflineFunAsrNanoModelConfig();
    public OfflineQwen3AsrModelConfig qwen3Asr = new OfflineQwen3AsrModelConfig();
    public OfflineFireRedAsrCtcModelConfig fireRedAsrCtc = new OfflineFireRedAsrCtcModelConfig();
    public OfflineCanaryModelConfig canary = new OfflineCanaryModelConfig();
    public OfflineCohereTranscribeModelConfig cohereTranscribe =
            new OfflineCohereTranscribeModelConfig();
    public OfflineW2vBertCtcModelConfig w2vBertCtc = new OfflineW2vBertCtcModelConfig();
    public KaldiModelConfig kaldi = new KaldiModelConfig();
    public String teleSpeech = "";
    public int numThreads = 1;
    public boolean debug = false;
    public String provider = "cpu";
    /** 空串时由 sherpa 依据模型元数据推断；transducer 模型一般留空。 */
    public String modelType = "";
    public String tokens = "";
    public String modelingUnit = "";
    public String bpeVocab = "";
}
