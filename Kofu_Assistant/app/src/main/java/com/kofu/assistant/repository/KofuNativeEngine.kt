package com.kofu.assistant.repository

import android.util.Log

/**
 * Callback for streaming tokens from native llama.cpp engine.
 *
 * Native JNI invokes [onTokenBytes] with raw UTF-8 bytes (`[B`) instead of `NewStringUTF`
 * so 4-byte UTF-8 sequences (emojis, supplementary plane characters) never trigger ART
 * Modified-UTF-8 `JNI FatalError`.
 */
fun interface NativeStreamCallback {
    fun onToken(token: String)

    fun onTokenBytes(bytes: ByteArray) {
        if (bytes.isNotEmpty()) {
            onToken(String(bytes, Charsets.UTF_8))
        }
    }
}

/**
 * Parsed separated telemetry snapshot from [KofuNativeEngine.nativeGetStatsJson].
 */
data class NativeTelemetryStats(
    val tokensGenerated: Int = 0,
    val elapsedSeconds: Double = 0.0,
    val tokensPerSec: Double = 0.0,
    val swapMs: Double = 0.0,
    val ttftMs: Double = 0.0,
    val prefillTps: Double = 0.0,
    val decodeTps: Double = 0.0,
    val kvReusedTokens: Int = 0,
    val memoryRssMb: Long = 0L,
    val rssAnonMb: Long = 0L,
    val rssFileMb: Long = 0L,
    val availableRamMb: Long = 0L,
    val nCtx: Int = 0,
    val activeSlot: Int = -1,
    val loraScale: Float = 0f,
    val thermalProfile: Int = 0,
    val swaFull: Boolean = true,
    val hardwareTier: String = "NONE",
    val siliconTier: String = "5NM",
    val isaArch: String = "",
    val socModel: String = "unknown",
    val backend: String = "llama.cpp"
)

object KofuNativeEngine {
    private const val TAG = "KofuNativeEngine"

    const val SLOT_CHAT = 0
    const val SLOT_DOCUMENT = 1

    const val THERMAL_COOL = 0
    const val THERMAL_WARM_SUSTAINED = 1
    const val THERMAL_HOT_PACING = 2
    const val THERMAL_CRITICAL_COOLDOWN = 3

    private var isLibraryLoaded = false

    init {
        try {
            System.loadLibrary("kofu_engine")
            isLibraryLoaded = true
            Log.i(TAG, "Librería nativa libkofu_engine.so cargada correctamente (v3.0 Nori)")
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo cargar la librería nativa libkofu_engine.so", t)
            isLibraryLoaded = false
        }
    }

    fun isNativeReady(): Boolean = isLibraryLoaded

    // ---- Lifecycle & Legacy Single-Slot API (backwards compatible, delegates to SLOT_CHAT / active slot) ----

    external fun nativeInit(): Boolean
    external fun nativeLoadModel(modelPath: String): Boolean
    external fun nativeLoadModelFd(fd: Int, size: Long, name: String): Boolean
    external fun nativeUnloadModel()
    external fun nativeIsModelLoaded(): Boolean
    external fun nativeGetModelName(): String
    external fun nativeGetBackendType(): Int
    external fun nativeGenerateStream(prompt: String, callback: NativeStreamCallback)
    external fun nativeGenerateStreamHistory(
        roles: Array<String>,
        messages: Array<String>,
        callback: NativeStreamCallback
    )
    external fun nativeCancelGeneration()
    external fun nativeSetGenerationConfig(
        temperature: Float,
        topP: Float,
        repeatPenalty: Float,
        maxTokens: Int,
        systemPrompt: String
    )
    external fun nativeGetStatsJson(): String
    external fun nativeTrimMemory(level: Int)
    external fun nativeGetActiveHardwareTier(): String
    external fun nativeSetPreferredAccelerator(mode: Int)

    /** Backwards-compatible overload defaulting to TRIM_MEMORY_RUNNING_CRITICAL (15). */
    fun nativeTrimMemory() {
        nativeTrimMemory(15)
    }

    // ---- Multi-Slot Hot-Swap API (0 = CHAT, 1 = DOCUMENT; strictly 1 active llama_context*) ----

    external fun nativeLoadModelSlot(slotId: Int, modelPath: String): Boolean
    external fun nativeLoadModelFdSlot(slotId: Int, fd: Int, size: Long, name: String): Boolean
    external fun nativeActivateSlot(slotId: Int): Boolean
    external fun nativeUnloadSlot(slotId: Int)
    external fun nativeUnloadAll()
    external fun nativeIsSlotLoaded(slotId: Int): Boolean
    external fun nativeGetActiveSlot(): Int
    external fun nativeGetSlotModelName(slotId: Int): String

    // ---- LoRA Hot-Swap API (llama_adapter_lora_init / llama_set_adapters_lora) ----

    external fun nativeLoadLoraAdapter(slotId: Int, loraPath: String): Boolean
    external fun nativeSetLoraScale(slotId: Int, scale: Float): Boolean
    external fun nativeUnloadLoraAdapter(slotId: Int)

    // ---- Extended Generation (Per-slot + GBNF Grammar + SWA control) ----

    external fun nativeSetGenerationConfigEx(
        slotId: Int,
        temperature: Float,
        topP: Float,
        repeatPenalty: Float,
        maxTokens: Int,
        systemPrompt: String,
        gbnfGrammar: String,
        swaFull: Boolean
    )

    external fun nativeGenerateStreamSlot(
        slotId: Int,
        roles: Array<String>,
        messages: Array<String>,
        gbnfGrammar: String?,
        callback: NativeStreamCallback
    )

    external fun nativeClearKvCache()

    // ---- Thermal Profile & Direct Memory Telemetry ----

    external fun nativeSetThermalProfile(level: Int)
    external fun nativeGetRssAnonMb(): Long
    external fun nativeGetRssFileMb(): Long
    external fun nativeGetAvailableRamMb(): Long

    /**
     * Pure-Kotlin JSON parser for [nativeGetStatsJson] (safe on JVM unit tests without Android org.json).
     */
    fun parseStatsJson(json: String): NativeTelemetryStats {
        if (json.isBlank()) return NativeTelemetryStats()

        fun extractNumber(key: String): String? {
            val regex = Regex("\"$key\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)")
            return regex.find(json)?.groupValues?.getOrNull(1)
        }

        fun extractBool(key: String, default: Boolean): Boolean {
            val regex = Regex("\"$key\"\\s*:\\s*(true|false)")
            return regex.find(json)?.groupValues?.getOrNull(1)?.toBooleanStrictOrNull() ?: default
        }

        fun extractString(key: String, default: String): String {
            val regex = Regex("\"$key\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            return regex.find(json)?.groupValues?.getOrNull(1)
                ?.replace("\\\"", "\"")
                ?.replace("\\\\", "\\")
                ?: default
        }

        return NativeTelemetryStats(
            tokensGenerated = extractNumber("tokens_generated")?.toDoubleOrNull()?.toInt() ?: 0,
            elapsedSeconds = extractNumber("elapsed_seconds")?.toDoubleOrNull() ?: 0.0,
            tokensPerSec = extractNumber("tokens_per_sec")?.toDoubleOrNull() ?: 0.0,
            swapMs = extractNumber("swap_ms")?.toDoubleOrNull() ?: 0.0,
            ttftMs = extractNumber("ttft_ms")?.toDoubleOrNull() ?: 0.0,
            prefillTps = extractNumber("prefill_tps")?.toDoubleOrNull() ?: 0.0,
            decodeTps = extractNumber("decode_tps")?.toDoubleOrNull() ?: 0.0,
            kvReusedTokens = extractNumber("kv_reused_tokens")?.toDoubleOrNull()?.toInt() ?: 0,
            memoryRssMb = extractNumber("memory_rss_mb")?.toDoubleOrNull()?.toLong() ?: 0L,
            rssAnonMb = extractNumber("rss_anon_mb")?.toDoubleOrNull()?.toLong() ?: 0L,
            rssFileMb = extractNumber("rss_file_mb")?.toDoubleOrNull()?.toLong() ?: 0L,
            availableRamMb = extractNumber("available_ram_mb")?.toDoubleOrNull()?.toLong() ?: 0L,
            nCtx = extractNumber("n_ctx")?.toDoubleOrNull()?.toInt() ?: 0,
            activeSlot = extractNumber("active_slot")?.toDoubleOrNull()?.toInt() ?: -1,
            loraScale = extractNumber("lora_scale")?.toFloatOrNull() ?: 0f,
            thermalProfile = extractNumber("thermal_profile")?.toDoubleOrNull()?.toInt() ?: 0,
            swaFull = extractBool("swa_full", true),
            hardwareTier = extractString("hardware_tier", "NONE"),
            siliconTier = extractString("silicon_tier", "5NM"),
            isaArch = extractString("isa_arch", ""),
            socModel = extractString("soc_model", "unknown"),
            backend = extractString("backend", "llama.cpp")
        )
    }
}
