-keep class com.xiaozhi.speaker.core.CoreBridge { *; }
-keep class com.xiaozhi.speaker.service.LxScriptEngine { *; }
-keep class com.xiaozhi.speaker.service.LxScriptEngine$JsBridge { *; }
-keep class com.xiaozhi.speaker.update.UpdateFileProvider { *; }
-keepclasseswithmembernames class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclasseswithmembernames class * { native <methods>; }

# sherpa-onnx 的 Java 绑定是 JNI 硬契约：类名/包名/字段名/方法签名都由 .so 里
# FindClass / GetFieldID / GetMethodID 的字符串决定，混淆掉就链接不上（唤醒/端侧识别全废）。
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
-dontwarn org.conscrypt.**
