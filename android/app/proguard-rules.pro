# kotlinx.serialization：保留生成的 serializer 与伴生对象。
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keep,includedescriptorclasses class com.mozunitor.app.**$$serializer { *; }
-keepclassmembers class com.mozunitor.app.**$$serializer { *; }
-keepclassmembers class com.mozunitor.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.mozunitor.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp 在 API 26+ 走反射探测可选组件，缺失时无需警告。
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Tink（androidx.security.crypto 的传递依赖）只在源码里用这些注解，运行时不存在。
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.api.client.http.**
-dontwarn com.google.api.client.json.**
-dontwarn javax.annotation.**
-dontwarn org.joda.time.**
