# 保留 Kotlin/Compose 反射与注解元数据
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# JNI 入口（midu_bridge.c / tts_lines.c 按 Java_com_bd_tts_* 符号调用）与
# MttsRuntime 的反射/动态代理都落在 app 包内；app 自身类量很小，整体保住最稳。
# libtxttts.so（Rust 注音引擎）的 Java_com_bd_tts_frontend_RustBridge_* 同样覆盖。
-keep class com.bd.tts.** { *; }
-keep class com.bd.min.** { *; }
