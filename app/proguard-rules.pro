# 保留 Kotlin/Compose 反射与注解元数据
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# JNI 入口（midu_bridge.c / tts_lines.c 按 Java_com_bd_tts_* 符号调用）与
# MttsRuntime 的反射/动态代理都落在 app 包内；app 自身类量很小，整体保住最稳。
-keep class com.bd.tts.** { *; }
-keep class com.bd.min.** { *; }

# Chaquopy 通过反射加载 Java 侧桥接类
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**
