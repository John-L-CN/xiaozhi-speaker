package com.k2fsa.sherpa.onnx;

/** Kotlin: {@code data class HomophoneReplacerConfig}（同音替换/规则纠错）。 */
public class HomophoneReplacerConfig {
    /** 未使用（Kotlin 注释就写着 unused），但 JNI 时代可能取字段，保留。 */
    public String dictDir = "";
    public String lexicon = "";
    public String ruleFsts = "";
}
