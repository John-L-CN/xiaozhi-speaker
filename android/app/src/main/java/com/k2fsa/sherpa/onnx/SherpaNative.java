package com.k2fsa.sherpa.onnx;

import android.os.Build;
import android.util.Log;

/**
 * sherpa-onnx 原生库加载器（离线唤醒 KWS / VAD 用）。
 *
 * <p>类名/包名/方法名是硬契约：随包的 {@code libsherpa-onnx-jni.so} 里的符号是
 * {@code Java_com_k2fsa_sherpa_onnx_KeywordSpotter_*}，改一个字母就链接不上。
 *
 * <p>降级：API &lt; 21、缺当前 ABI 的 .so、解压失败时 {@link #load()} 返回 false，
 * 调用方静默退回「录制模板唤醒 / 点按唤醒」，绝不因为唤醒引擎不可用而崩掉整条语音链路。
 */
public final class SherpaNative {

    private static final String TAG = "SherpaNative";

    private static volatile boolean attempted;
    private static volatile boolean available;
    private static volatile String lastError = "";

    private SherpaNative() {
    }

    public static synchronized boolean load() {
        if (available) {
            return true;
        }
        if (attempted) {
            return false;
        }
        attempted = true;
        if (Build.VERSION.SDK_INT < 21) {
            lastError = "系统版本低于 Android 5.0，无法加载离线语音引擎";
            return false;
        }
        try {
            // Android 5.x 的 linker 不会在按需加载时递归找同目录依赖，先显式加载 onnxruntime
            try {
                System.loadLibrary("onnxruntime");
            } catch (Throwable ignored) {
                // 有的 ROM 已经把 onnxruntime 静态链进 jni，忽略即可
            }
            System.loadLibrary("sherpa-onnx-jni");
            available = true;
            lastError = "";
            return true;
        } catch (Throwable t) {
            available = false;
            lastError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            Log.w(TAG, "loadLibrary failed: " + lastError, t);
            return false;
        }
    }

    public static boolean isAvailable() {
        return available;
    }

    public static String lastError() {
        return lastError == null ? "" : lastError;
    }
}
