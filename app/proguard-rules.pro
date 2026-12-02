# Native / JNI libraries: keep everything they reach through JNI
-keep class ai.onnxruntime.** { *; }
-keep class com.googlecode.tesseract.** { *; }
-keep class org.opencv.** { *; }
-keep class org.bytedeco.** { *; }

# Anthropic SDK (Jackson + Kotlin reflection)
-keep class com.anthropic.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class kotlin.Metadata { *; }
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*, RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-dontwarn **

# kotlinx.serialization
-keepclassmembers class com.omniocr.** { *** Companion; *** serializer(...); }
-keep,includedescriptorclasses class com.omniocr.**$$serializer { *; }
