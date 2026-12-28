# Add project specific ProGuard rules here.

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**

# Netty（ChannelHandler / 编解码器通过反射初始化）
-keep class io.netty.** { *; }
-dontwarn io.netty.**

# BouncyCastle（JCE Provider 与证书算法通过反射加载）
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# Gson（数据类字段通过反射读写）
-keepattributes Signature
-keepattributes *Annotation*
-keep class com.swupdater.model.** { *; }

# MessagePack（内部使用反射/Unsafe，混淆后可能触发 ExceptionInInitializerError）
-keep class org.msgpack.** { *; }
-dontwarn org.msgpack.**

# Kotlin Coroutines
-dontwarn kotlinx.coroutines.**

# 保留行号便于崩溃排查
-keepattributes SourceFile,LineNumberTable
