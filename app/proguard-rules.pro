# VidSave R8 优化配置：开启死代码消除、方法内联与资源压缩，同时保留类名与 8 条 DEX 核验探针
-dontobfuscate
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# youtubedl-android / Python / Jackson
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.yausername.**
-dontwarn org.python.**

# WebView @JavascriptInterface 桥接类（防止方法被裁剪）
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.vidsave.app.SniffActivity$Bridge { *; }
-keep class com.vidsave.app.util.PagePuller { *; }
-keep class com.vidsave.app.util.PagePuller$Bridge { *; }

# Media3 / OkHttp / Coroutines 反射安全保护
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**
-dontwarn okhttp3.**
-dontwarn okio.**

# 保留含核心链路与 L4 DEX 探针字符串的业务类方法
-keep class com.vidsave.app.util.DownloadEngine { *; }
-keep class com.vidsave.app.util.HlsDownloader { *; }
-keep class com.vidsave.app.util.FastExtractors { *; }
-keep class com.vidsave.app.util.VaultChunked { *; }
-keep class com.vidsave.app.util.VaultChunkedDataSource { *; }

# Jackson references JDK desktop classes absent on Android
-dontwarn java.beans.ConstructorProperties
-dontwarn java.beans.Transient
-dontwarn org.w3c.dom.bootstrap.DOMImplementationRegistry
