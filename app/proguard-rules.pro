# R8 keep 规则（2026-12-15 启动优化，用户批准）
# mpv libmpv JNI 桥：native 按类名/方法名回调，绝不能混淆
-keep class is.xyz.mpv.** { *; }
# Media3：DefaultMediaSourceFactory 靠反射找 Hls/Dash Factory
-keep class androidx.media3.** { *; }
# DataStore Preferences 底层 protobuf lite
-keep class androidx.datastore.** { *; }
-keep class com.google.protobuf.** { *; }
# Coil 图片加载
-keep class coil.** { *; }
# 本 App 枚举按名字存盘/读回（Engine/AspectMode 等 valueOf）
-keepclassmembers enum com.iptv.tv.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
    <fields>;
}
# 预约通知 Receiver（Manifest 引用，R8 本会保留，双保险）
-keep class com.iptv.tv.data.ReservationReceiver { *; }
-keep class com.iptv.tv.ui.MainActivity { *; }
# Kotlin 协程/Compose 运行时元数据
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-dontwarn kotlinx.coroutines.**
-dontwarn coil.**
-keep class androidx.compose.** { *; }
-keep class androidx.tv.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn org.jetbrains.annotations.**
-dontwarn com.google.errorprone.**
-dontwarn kotlin.**
-dontwarn androidx.**
