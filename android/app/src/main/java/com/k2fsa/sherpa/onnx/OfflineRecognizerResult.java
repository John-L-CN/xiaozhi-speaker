package com.k2fsa.sherpa.onnx;

/**
 * Kotlin: {@code data class OfflineRecognizerResult}。
 *
 * <p>构造签名是硬契约：JNI（v2.0.4 {@code offline-recognizer.cc::getResult}）用
 * {@code GetMethodID(cls, "&lt;init&gt;", "(Ljava/lang/String;[Ljava/lang/String;[FLjava/lang/String;Ljava/lang/String;Ljava/lang/String;[F[I)V")}
 * 直接 new 出这个对象，参数顺序与类型不能改，也不能加/减参数。
 */
public class OfflineRecognizerResult {
    public final String text;
    public final String[] tokens;
    public final float[] timestamps;
    /** 语种（SenseVoice 会填 zh/en/ja/ko/yue，transducer 为空）。 */
    public final String lang;
    /** 情绪（仅 SenseVoice）。 */
    public final String emotion;
    /** 事件（仅 SenseVoice）。 */
    public final String event;
    /** 仅 TDT 模型有效。 */
    public final float[] durations;
    /** HLG 图解码时的词 ID；贪心解码为空数组。 */
    public final int[] words;

    public OfflineRecognizerResult(String text, String[] tokens, float[] timestamps, String lang,
                                   String emotion, String event, float[] durations, int[] words) {
        this.text = text;
        this.tokens = tokens;
        this.timestamps = timestamps;
        this.lang = lang;
        this.emotion = emotion;
        this.event = event;
        this.durations = durations;
        this.words = words;
    }
}
