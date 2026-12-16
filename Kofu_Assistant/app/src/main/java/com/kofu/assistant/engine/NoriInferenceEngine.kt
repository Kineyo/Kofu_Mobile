package com.kofu.assistant.engine

import com.kofu.assistant.repository.TurnMessage
import com.kofu.assistant.service.ThermalState
import kotlinx.coroutines.flow.Flow

enum class ModelRole(val slotId: Int, val displayLabel: String) {
    CHAT(0, "Chat"),
    DOCUMENT(1, "Documentos")
}

enum class SwapStrategy(val displayName: String) {
    AUTO("Automático"),
    LORA_HOT_SWAP("LoRA Hot-Swap (<50 ms)"),
    SEQUENTIAL_SWAP("Secuencial LiteRT/GGUF"),
    DUAL_RESIDENT_CPU("Dual Residente CPU"),
    SINGLE_MODEL_FALLBACK("1 Modelo (Fallback)")
}

enum class EngineBackendType(val displayName: String, val badgeLabel: String) {
    NONE("Sin motor", "OFFLINE"),
    LITERT_GPU("LiteRT-LM (GPU Adreno)", "LiteRT GPU"),
    LITERT_CPU("LiteRT-LM (CPU)", "LiteRT CPU"),
    LLAMA_CPP("llama.cpp (ARMv8)", "GGUF"),
    LLAMA_LORA("llama.cpp + LoRA", "GGUF+LoRA")
}

data class ModelLoadRequest(
    val modelId: String,
    val modelName: String,
    val filePath: String,
    val role: ModelRole,
    val isLoraAdapter: Boolean = false,
    val baseModelPath: String? = null,
    val loraScale: Float = 1.0f,
    val contextLength: Int = 4096,
    val preferGpu: Boolean = true,
    val sectionMode: Boolean = false
)

data class GenerationRequest(
    val systemPrompt: String = "",
    val history: List<TurnMessage> = emptyList(),
    val prompt: String? = null,
    val temperature: Float = 0.5f,
    val topP: Float = 0.9f,
    val repeatPenalty: Float = 1.1f,
    val maxTokens: Int = 1024,
    val grammarGbnf: String? = null,
    val stopSequences: List<String> = emptyList()
)

data class EngineTelemetry(
    val swapMs: Long = 0L,
    val ttftMs: Long = 0L,
    val prefillTps: Double = 0.0,
    val decodeTps: Double = 0.0,
    val kvReusedTokens: Int = 0,
    val tokensGenerated: Int = 0,
    val totalDurationMs: Long = 0L,
    val rssAnonMb: Long = 0L,
    val rssFileMb: Long = 0L,
    val availableRamMb: Long = 0L,
    val hardwareTier: String = "NONE",
    val socModel: String = "",
    val backendType: EngineBackendType = EngineBackendType.NONE,
    val activeModelId: String = "",
    val activeModelName: String = ""
)

/**
 * Common inference engine abstraction implemented by LiteRtLmEngine (GPU/CPU on 5nm/Frontier,
 * stub on 7nm) and LlamaCppEngine (multi-slot + LoRA + GBNF via KofuNativeEngine).
 */
interface NoriInferenceEngine {
    val backendType: EngineBackendType
    val isSupported: Boolean
    val supportsLoraHotSwap: Boolean
    val supportsDualResident: Boolean
    val isLoaded: Boolean
    val loadedModelId: String?

    suspend fun load(request: ModelLoadRequest): Boolean
    suspend fun unload(role: ModelRole? = null)
    fun generateStream(request: GenerationRequest): Flow<String>
    fun stop()
    fun setThermalProfile(state: ThermalState)
    fun trimMemory(level: Int)

    suspend fun loadLoraAdapter(role: ModelRole, adapterPath: String): Boolean = false
    suspend fun setLoraScale(role: ModelRole, scale: Float): Boolean = false

    /**
     * Used on CRITICAL_COOLDOWN in LiteRT-LM: closes active Conversation while retaining Engine.
     */
    fun pauseConversationForCooldown() {}

    fun getTelemetry(): EngineTelemetry
    fun clearShaderCache(): Boolean = false
}
