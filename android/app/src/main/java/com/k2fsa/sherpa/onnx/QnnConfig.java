package com.k2fsa.sherpa.onnx;

/**
 * 高通 QNN 加速配置（Kotlin: {@code data class QnnConfig}）。
 *
 * <p>JNI（v2.0.4 的 {@code offline-recognizer.cc}）用 GetFieldID 按字段名取值，
 * 所以字段名必须与 Kotlin 一字不差；这里只是「保持契约」的占位，CPU 推理时全为空。
 */
public class QnnConfig {
    public String backendLib = "";
    public String contextBinary = "";
    public String systemLib = "";
    public boolean htpPerfMode = false;
}
