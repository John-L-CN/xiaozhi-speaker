package com.k2fsa.sherpa.onnx;

/**
 * Kotlin: {@code data class KeywordSpotterResult}。
 *
 * <p>JNI 用 {@code GetMethodID("<init>", "(Ljava/lang/String;[Ljava/lang/String;[F)V")}
 * 构造本对象，所以这个三参构造器与方法签名都是契约，不能改。
 */
public class KeywordSpotterResult {
    public final String keyword;
    public final String[] tokens;
    public final float[] timestamps;

    public KeywordSpotterResult(String keyword, String[] tokens, float[] timestamps) {
        this.keyword = keyword == null ? "" : keyword;
        this.tokens = tokens == null ? new String[0] : tokens;
        this.timestamps = timestamps == null ? new float[0] : timestamps;
    }

    @Override
    public String toString() {
        return "Keyword: " + keyword;
    }
}
