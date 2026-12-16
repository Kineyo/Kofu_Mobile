#include <jni.h>
#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>
#include <android/log.h>
#include "kofu_engine.hpp"
#include "prompt_formatter.hpp"

#define TAG "KofuJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM* g_jvm = nullptr;

namespace {

// Converts a Java UTF-16 jstring to standard RFC 3629 UTF-8 (handles 4-byte surrogate pairs properly,
// avoiding Modified UTF-8 / CESU-8 artifacts from GetStringUTFChars).
std::string jstring_to_utf8(JNIEnv* env, jstring jstr) {
    if (!jstr) return "";
    const jsize len = env->GetStringLength(jstr);
    if (len <= 0) return "";

    const jchar* chars = env->GetStringChars(jstr, nullptr);
    if (!chars) return "";

    std::string out;
    out.reserve(static_cast<size_t>(len) * 2);

    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && (i + 1) < len) {
            uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                cp = 0x10000u + (((cp - 0xD800u) << 10) | (low - 0xDC00u));
                ++i;
            }
        }
        if (cp < 0x80u) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800u) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp < 0x10000u) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }

    env->ReleaseStringChars(jstr, chars);
    return out;
}

// Safely constructs a Java String from arbitrary standard UTF-8 via String(byte[], "UTF-8"),
// avoiding ART Modified UTF-8 FatalError on 4-byte sequences.
jstring utf8_to_jstring(JNIEnv* env, const std::string& str) {
    jclass str_class = env->FindClass("java/lang/String");
    if (!str_class) return nullptr;
    jmethodID ctor = env->GetMethodID(str_class, "<init>", "([BLjava/lang/String;)V");
    if (!ctor) {
        env->DeleteLocalRef(str_class);
        return nullptr;
    }

    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(str.size()));
    if (!bytes) {
        env->DeleteLocalRef(str_class);
        return nullptr;
    }
    if (!str.empty()) {
        env->SetByteArrayRegion(
            bytes,
            0,
            static_cast<jsize>(str.size()),
            reinterpret_cast<const jbyte*>(str.data())
        );
    }

    jstring charset = env->NewStringUTF("UTF-8");
    jstring result = static_cast<jstring>(env->NewObject(str_class, ctor, bytes, charset));
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(str_class);
    return result;
}

std::vector<kofu::ChatTurn> parse_history_arrays(
    JNIEnv* env,
    jobjectArray j_roles,
    jobjectArray j_messages
) {
    std::vector<kofu::ChatTurn> history;
    if (!j_roles || !j_messages) return history;

    const jsize count_roles = env->GetArrayLength(j_roles);
    const jsize count_messages = env->GetArrayLength(j_messages);
    const jsize count = std::min(count_roles, count_messages);
    history.reserve(static_cast<size_t>(count));

    for (jsize i = 0; i < count; ++i) {
        auto j_role = static_cast<jstring>(env->GetObjectArrayElement(j_roles, i));
        auto j_msg = static_cast<jstring>(env->GetObjectArrayElement(j_messages, i));

        std::string role_str = "user";
        std::string msg_str;

        if (j_role != nullptr) {
            role_str = jstring_to_utf8(env, j_role);
            env->DeleteLocalRef(j_role);
        }
        if (j_msg != nullptr) {
            msg_str = jstring_to_utf8(env, j_msg);
            env->DeleteLocalRef(j_msg);
        }

        history.push_back({std::move(role_str), std::move(msg_str)});
    }
    return history;
}

// Emits raw UTF-8 bytes via NativeStreamCallback.onTokenBytes([B)V (zero NewStringUTF calls).
bool create_byte_token_emitter(
    JNIEnv* env,
    jobject j_callback,
    jclass& out_callback_class,
    jmethodID& out_on_token_bytes_method
) {
    out_callback_class = env->GetObjectClass(j_callback);
    if (!out_callback_class) return false;

    out_on_token_bytes_method = env->GetMethodID(out_callback_class, "onTokenBytes", "([B)V");
    if (!out_on_token_bytes_method) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("No se encontró el método onTokenBytes([B)V en NativeStreamCallback");
        env->DeleteLocalRef(out_callback_class);
        out_callback_class = nullptr;
        return false;
    }
    return true;
}

void emit_token_bytes(
    JNIEnv* env,
    jobject j_callback,
    jmethodID on_token_bytes_method,
    const std::string& token
) {
    if (token.empty() || env->ExceptionCheck()) return;

    const jsize len = static_cast<jsize>(token.size());
    jbyteArray j_bytes = env->NewByteArray(len);
    if (!j_bytes) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return;
    }

    env->SetByteArrayRegion(
        j_bytes,
        0,
        len,
        reinterpret_cast<const jbyte*>(token.data())
    );
    env->CallVoidMethod(j_callback, on_token_bytes_method, j_bytes);
    env->DeleteLocalRef(j_bytes);

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

} // namespace

jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_jvm = vm;
    LOGI("JNI_OnLoad: JavaVM registrado correctamente para Experimento Nori (llama.cpp v3)");
    return JNI_VERSION_1_6;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeInit(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    (void)kofu::KofuEngine::instance();
    LOGI("Kofu Native llama.cpp Engine v3 inicializado (multi-slot + LoRA + UTF-8 jbyteArray)");
    return JNI_TRUE;
}

// ---- Legacy Single-Slot API (backwards compatible) ----

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeLoadModel(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring j_model_path
) {
    if (j_model_path == nullptr) return JNI_FALSE;
    std::string path = jstring_to_utf8(env, j_model_path);
    return kofu::KofuEngine::instance().load_model(path) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeLoadModelFd(
    JNIEnv* env,
    jobject /*thiz*/,
    jint j_fd,
    jlong j_size,
    jstring j_name
) {
    std::string name = (j_name != nullptr) ? jstring_to_utf8(env, j_name) : "imported_model.gguf";
    bool success = kofu::KofuEngine::instance().load_model_fd(
        static_cast<int>(j_fd),
        static_cast<size_t>(j_size),
        name
    );
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeUnloadModel(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    kofu::KofuEngine::instance().unload_model();
}

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeIsModelLoaded(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return kofu::KofuEngine::instance().is_model_loaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetModelName(
    JNIEnv* env,
    jobject /*thiz*/
) {
    std::string name = kofu::KofuEngine::instance().get_model_name();
    return utf8_to_jstring(env, name);
}

JNIEXPORT jint JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetBackendType(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jint>(kofu::KofuEngine::instance().get_backend_type());
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGenerateStream(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring j_prompt,
    jobject j_callback
) {
    if (j_prompt == nullptr || j_callback == nullptr) return;

    std::string prompt = jstring_to_utf8(env, j_prompt);
    jclass callback_class = nullptr;
    jmethodID on_token_bytes_method = nullptr;
    if (!create_byte_token_emitter(env, j_callback, callback_class, on_token_bytes_method)) {
        return;
    }

    auto token_emitter = [env, j_callback, on_token_bytes_method](const std::string& token) {
        emit_token_bytes(env, j_callback, on_token_bytes_method, token);
    };

    kofu::KofuEngine::instance().generate_stream(prompt, token_emitter);
    env->DeleteLocalRef(callback_class);
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGenerateStreamHistory(
    JNIEnv* env,
    jobject /*thiz*/,
    jobjectArray j_roles,
    jobjectArray j_messages,
    jobject j_callback
) {
    if (j_roles == nullptr || j_messages == nullptr || j_callback == nullptr) return;

    std::vector<kofu::ChatTurn> history = parse_history_arrays(env, j_roles, j_messages);
    jclass callback_class = nullptr;
    jmethodID on_token_bytes_method = nullptr;
    if (!create_byte_token_emitter(env, j_callback, callback_class, on_token_bytes_method)) {
        return;
    }

    auto token_emitter = [env, j_callback, on_token_bytes_method](const std::string& token) {
        emit_token_bytes(env, j_callback, on_token_bytes_method, token);
    };

    kofu::KofuEngine::instance().generate_stream_history(history, token_emitter);
    env->DeleteLocalRef(callback_class);
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeCancelGeneration(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    kofu::KofuEngine::instance().cancel_generation();
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeSetGenerationConfig(
    JNIEnv* env,
    jobject /*thiz*/,
    jfloat j_temperature,
    jfloat j_top_p,
    jfloat j_repeat_penalty,
    jint j_max_tokens,
    jstring j_system_prompt
) {
    kofu::GenerationConfig cfg;
    cfg.temperature = static_cast<float>(j_temperature);
    cfg.top_p = static_cast<float>(j_top_p);
    cfg.repeat_penalty = static_cast<float>(j_repeat_penalty);
    cfg.max_tokens = static_cast<int32_t>(j_max_tokens);
    if (j_system_prompt != nullptr) {
        cfg.system_prompt = jstring_to_utf8(env, j_system_prompt);
    }
    kofu::KofuEngine::instance().set_generation_config(cfg);
}

JNIEXPORT jstring JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetStatsJson(
    JNIEnv* env,
    jobject /*thiz*/
) {
    std::string stats = kofu::KofuEngine::instance().get_stats_json();
    return utf8_to_jstring(env, stats);
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeTrimMemory(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint level
) {
    kofu::KofuEngine::instance().trim_memory(static_cast<int>(level));
}

JNIEXPORT jstring JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetActiveHardwareTier(
    JNIEnv* env,
    jobject /*thiz*/
) {
    std::string tier = kofu::KofuEngine::instance().get_active_hardware_tier();
    return utf8_to_jstring(env, tier);
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeSetPreferredAccelerator(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint mode
) {
    kofu::KofuEngine::instance().set_preferred_accelerator(static_cast<int>(mode));
}

// ---- Multi-Slot Hot-Swap API ----

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeLoadModelSlot(
    JNIEnv* env,
    jobject /*thiz*/,
    jint slot_id,
    jstring j_model_path
) {
    if (j_model_path == nullptr) return JNI_FALSE;
    std::string path = jstring_to_utf8(env, j_model_path);
    return kofu::KofuEngine::instance().load_model_slot(static_cast<int>(slot_id), path) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeLoadModelFdSlot(
    JNIEnv* env,
    jobject /*thiz*/,
    jint slot_id,
    jint j_fd,
    jlong j_size,
    jstring j_name
) {
    std::string name = (j_name != nullptr) ? jstring_to_utf8(env, j_name) : "imported_model.gguf";
    bool success = kofu::KofuEngine::instance().load_model_fd_slot(
        static_cast<int>(slot_id),
        static_cast<int>(j_fd),
        static_cast<size_t>(j_size),
        name
    );
    return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeActivateSlot(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint slot_id
) {
    return kofu::KofuEngine::instance().activate_slot(static_cast<int>(slot_id)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeUnloadSlot(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint slot_id
) {
    kofu::KofuEngine::instance().unload_slot(static_cast<int>(slot_id));
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeUnloadAll(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    kofu::KofuEngine::instance().unload_all();
}

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeIsSlotLoaded(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint slot_id
) {
    return kofu::KofuEngine::instance().is_slot_loaded(static_cast<int>(slot_id)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetActiveSlot(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jint>(kofu::KofuEngine::instance().get_active_slot());
}

JNIEXPORT jstring JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetSlotModelName(
    JNIEnv* env,
    jobject /*thiz*/,
    jint slot_id
) {
    std::string name = kofu::KofuEngine::instance().get_slot_model_name(static_cast<int>(slot_id));
    return utf8_to_jstring(env, name);
}

// ---- LoRA Hot-Swap API ----

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeLoadLoraAdapter(
    JNIEnv* env,
    jobject /*thiz*/,
    jint slot_id,
    jstring j_lora_path
) {
    if (j_lora_path == nullptr) return JNI_FALSE;
    std::string lora_path = jstring_to_utf8(env, j_lora_path);
    return kofu::KofuEngine::instance().load_lora_adapter(static_cast<int>(slot_id), lora_path) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeSetLoraScale(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint slot_id,
    jfloat scale
) {
    return kofu::KofuEngine::instance().set_lora_scale(static_cast<int>(slot_id), static_cast<float>(scale))
        ? JNI_TRUE
        : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeUnloadLoraAdapter(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint slot_id
) {
    kofu::KofuEngine::instance().unload_lora_adapter(static_cast<int>(slot_id));
}

// ---- Extended Generation (Per-slot + GBNF Grammar + SWA) ----

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeSetGenerationConfigEx(
    JNIEnv* env,
    jobject /*thiz*/,
    jint slot_id,
    jfloat j_temperature,
    jfloat j_top_p,
    jfloat j_repeat_penalty,
    jint j_max_tokens,
    jstring j_system_prompt,
    jstring j_gbnf_grammar,
    jboolean j_swa_full
) {
    kofu::GenerationConfig cfg;
    cfg.temperature = static_cast<float>(j_temperature);
    cfg.top_p = static_cast<float>(j_top_p);
    cfg.repeat_penalty = static_cast<float>(j_repeat_penalty);
    cfg.max_tokens = static_cast<int32_t>(j_max_tokens);
    if (j_system_prompt != nullptr) {
        cfg.system_prompt = jstring_to_utf8(env, j_system_prompt);
    }
    if (j_gbnf_grammar != nullptr) {
        cfg.gbnf_grammar = jstring_to_utf8(env, j_gbnf_grammar);
    }
    cfg.swa_full = (j_swa_full == JNI_TRUE);

    kofu::KofuEngine::instance().set_slot_generation_config(static_cast<int>(slot_id), cfg);
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGenerateStreamSlot(
    JNIEnv* env,
    jobject /*thiz*/,
    jint slot_id,
    jobjectArray j_roles,
    jobjectArray j_messages,
    jstring j_gbnf_grammar,
    jobject j_callback
) {
    if (j_roles == nullptr || j_messages == nullptr || j_callback == nullptr) return;

    std::vector<kofu::ChatTurn> history = parse_history_arrays(env, j_roles, j_messages);
    std::string grammar = (j_gbnf_grammar != nullptr) ? jstring_to_utf8(env, j_gbnf_grammar) : "";

    jclass callback_class = nullptr;
    jmethodID on_token_bytes_method = nullptr;
    if (!create_byte_token_emitter(env, j_callback, callback_class, on_token_bytes_method)) {
        return;
    }

    auto token_emitter = [env, j_callback, on_token_bytes_method](const std::string& token) {
        emit_token_bytes(env, j_callback, on_token_bytes_method, token);
    };

    kofu::KofuEngine::instance().generate_stream_slot(
        static_cast<int>(slot_id),
        history,
        grammar,
        token_emitter
    );
    env->DeleteLocalRef(callback_class);
}

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeClearKvCache(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    kofu::KofuEngine::instance().clear_kv_cache();
}

// ---- Thermal Profile & Direct Memory Telemetry ----

JNIEXPORT void JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeSetThermalProfile(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint level
) {
    kofu::KofuEngine::instance().set_thermal_profile(static_cast<int>(level));
}

JNIEXPORT jlong JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetRssAnonMb(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jlong>(kofu::KofuEngine::get_process_rss_anon_mb());
}

JNIEXPORT jlong JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetRssFileMb(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jlong>(kofu::KofuEngine::get_process_rss_file_mb());
}

JNIEXPORT jlong JNICALL
Java_com_kofu_assistant_repository_KofuNativeEngine_nativeGetAvailableRamMb(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jlong>(kofu::KofuEngine::get_available_ram_mb());
}

} // extern "C"
