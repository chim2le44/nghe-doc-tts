# Keep JNI methods and native helpers
-keep class com.local.ttsreader.tts.SeaG2pNative { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ONNX Runtime Android & Sherpa-ONNX
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Room & SQLite
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.**

# PDFBox Android, Jsoup, Readability4J, OkHttp
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-dontwarn org.bouncycastle.**
-dontwarn org.jsoup.**
-dontwarn net.dankito.readability4j.**
-dontwarn okhttp3.**
-dontwarn okio.**

# Media3
-keep class androidx.media3.** { *; }
