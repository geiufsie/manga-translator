# Add project specific ProGuard rules here.

# ONNX Runtime
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# OkHttp
-keep class okhttp3.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**

# AndroidX WebKit (ProxyController)
-keep class androidx.webkit.** { *; }
-dontwarn androidx.webkit.**

# ML Kit
-keep class com.google.mlkit.** { *; }

# LiteRT-LM (native JNI callbacks & reflection)
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**

# Keep our data classes & ErrorCode stacktrace class-name matching
-keep class com.mangatranslator.model.** { *; }
-keep class com.mangatranslator.bubble.DetectedBubble { *; }
-keepnames class com.mangatranslator.ocr.HayaiOcrEngine
-keepnames class com.mangatranslator.ocr.CharspotOcrEngine
-keepnames class com.mangatranslator.ocr.PaddleOcrEngine
-keepnames class com.mangatranslator.util.BertOcrCorrector
