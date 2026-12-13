# VidSave 4.5.0 R8 优化与混淆配置
# 已开启全量代码混淆（移除 -dontobfuscate），并输出 mapping.txt 供 L4 探针核验与堆栈反混淆

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# JNI native 方法最小保护
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# youtubedl-android / Python / Jackson 反射与序列化最小规则
-keep class com.yausername.youtubedl_android.mapper.** { *; }
-keep class com.yausername.youtubedl_android.YoutubeDL { *; }
-keep class com.yausername.youtubedl_android.YoutubeDLRequest { *; }
-keep class com.yausername.youtubedl_android.YoutubeDLResponse { *; }
-keep class com.yausername.ffmpeg.FFmpeg { *; }
-keep class com.fasterxml.jackson.annotation.** { *; }
-keepclassmembers class * {
    @com.fasterxml.jackson.annotation.* <fields>;
    @com.fasterxml.jackson.annotation.* <methods>;
}
-dontwarn com.yausername.**
-dontwarn org.python.**

# WebView @JavascriptInterface 桥接方法最小规则
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Parcelable / Serializable 最小规则
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# L4 探针符号防裁剪保护（允许混淆名称，禁止被 R8 裁剪删除）
-keep,allowobfuscation class com.vidsave.app.DownloadService
-keep,allowobfuscation class com.vidsave.app.util.DownloadEngine
-keep,allowobfuscation class com.vidsave.app.util.HlsDownloader
-keep,allowobfuscation class com.vidsave.app.util.FastExtractors
-keep,allowobfuscation class com.vidsave.app.util.VaultChunked
-keep,allowobfuscation class com.vidsave.app.util.VaultChunkedDataSource

# Media3（依赖内置 consumer rules） / OkHttp / Coroutines / Jackson JDK 告警抑制
-dontwarn androidx.media3.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn java.beans.ConstructorProperties
-dontwarn java.beans.Transient
-dontwarn org.w3c.dom.bootstrap.DOMImplementationRegistry
