# Reglas de ProGuard / R8 para Experimento Nori

# Preservar el puente JNI y callbacks invocados desde libkofu_engine.so
-keep class com.kofu.assistant.repository.KofuNativeEngine {
    *;
}
-keepclassmembers class com.kofu.assistant.repository.KofuNativeEngine {
    native <methods>;
}

-keep interface com.kofu.assistant.repository.NativeStreamCallback {
    void onToken(java.lang.String);
    void onTokenBytes(byte[]);
}
-keepclassmembers class * implements com.kofu.assistant.repository.NativeStreamCallback {
    public void onToken(java.lang.String);
    public void onTokenBytes(byte[]);
}

# Preservar Google LiteRT-LM / LiteRT JNI y clases de configuración/callbacks
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
-dontwarn com.google.ai.edge.litert.**

# Preservar motores, snapshots, protocolos y modelos de datos serializados
-keep class com.kofu.assistant.engine.** { *; }
-keep class com.kofu.assistant.docs.** { *; }
-keep class com.kofu.assistant.data.** { *; }
-keep class com.kofu.assistant.repository.TurnMessage { *; }
-keep class com.kofu.assistant.repository.ModelOption { *; }
-keep class com.kofu.assistant.repository.DebugMetrics { *; }
-keep class com.kofu.assistant.repository.NativeTelemetryStats { *; }

# OkHttp, Gson y Kotlin Coroutines
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
