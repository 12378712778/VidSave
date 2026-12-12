# VidSave 4.4.6 R8 优化配置：开启死代码消除、方法内联与资源压缩，保留类名与 10 条 DEX 核验探针
# Media3 AAR 自带 consumer ProGuard 规则，不再全包 -keep 以允许 R8 裁剪未用代码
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

# Media3（依赖内置 consumer rules） / OkHttp / Coroutines 告警抑制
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
