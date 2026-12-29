# Keep WebRTC native callbacks
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Keep OkHttp optional platform annotations
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**

# Preserve line numbers for crash symbolication
-keepattributes SourceFile,LineNumberTable

# Strip debug/info/warn logcat output in release builds to prevent data leakage
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
}
