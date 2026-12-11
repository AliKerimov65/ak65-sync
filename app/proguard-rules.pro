-keep class com.cryptobot.app.** { *; }
# JNI ONNX Runtime обращается к Java-классам, конструкторам и полям по исходным именам.
# AAR 1.20.0 не содержит consumer ProGuard rules: R8 обязан сохранить весь API без переименования.
-keep,includedescriptorclasses class ai.onnxruntime.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.crypto.tink.**
