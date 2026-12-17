package com.kofu.assistant.repository

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kofu.assistant.data.ChatCacheManager
import com.kofu.assistant.data.ChatMessageData
import com.kofu.assistant.data.ChatSession
import com.kofu.assistant.data.KofuEditionProfile
import com.kofu.assistant.data.rag.HallucinationGuard
import com.kofu.assistant.data.rag.KofuBenchmark500Suite
import com.kofu.assistant.data.rag.KofuRagDatabase
import com.kofu.assistant.engine.EngineBackendType
import com.kofu.assistant.engine.EngineTelemetry
import com.kofu.assistant.engine.GenerationRequest
import com.kofu.assistant.engine.LiteRtLmEngine
import com.kofu.assistant.engine.LlamaCppEngine
import com.kofu.assistant.engine.ModelHeaderValidator
import com.kofu.assistant.engine.ModelPoolManager
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.engine.PoolState
import com.kofu.assistant.engine.SlotModelBinding
import com.kofu.assistant.engine.SwapStrategy
import com.kofu.assistant.service.DownloadState
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.ModelDownloadService
import com.kofu.assistant.service.ThermalSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

enum class InferenceBackend(val displayName: String, val badgeLabel: String) {
    NONE("Sin motor", "OFFLINE"),
    LITERT("LiteRT-LM (GPU/CPU)", "LiteRT"),
    GGUF_FALLBACK("GGUF C++ (ARMv8 Edge)", "EDGE ARMv8"),
    OLLAMA_SERVER("Servidor Ollama (Opcional)", "OLLAMA")
}

enum class BackendMode(val displayName: String) {
    LOCAL_CPP("Motor Edge 100% Offline (Recomendado)"),
    AUTO("Detección Automática (Edge + Ollama)"),
    OLLAMA("Servidor Ollama (Red Local)")
}

enum class AcceleratorPreference(val code: Int, val label: String) {
    AUTO(0, "Auto (NPU -> GPU -> CPU)"),
    NPU(1, "Priorizar NPU"),
    GPU(2, "Priorizar GPU"),
    CPU(3, "Solo CPU ARMv8")
}

data class TurnMessage(
    val role: String, // "user", "model", "system", "tool"
    val content: String
)

data class ModelOption(
    val id: String,
    val name: String,
    val shortName: String,
    val description: String,
    val fileName: String,
    val downloadUrl: String,
    val sizeLabel: String,
    val isGemma4: Boolean = false,
    val isRecommended: Boolean = false,
    val minBytes: Long = 1_400_000_000L,
    val sha256: String = "",
    val role: ModelRole = ModelRole.CHAT,
    val isLoraAdapter: Boolean = false,
    val baseModelId: String? = null
) {
    val isLiteRt: Boolean
        get() {
            val lower = fileName.lowercase()
            return lower.endsWith(".litertlm") || lower.endsWith(".task") || lower.endsWith(".tflite")
        }
}

data class DebugMetrics(
    val tokensGenerated: Int = 0,
    val tokensPerSec: Double = 0.0,
    val latencyFirstTokenMs: Long = 0,
    val totalDurationMs: Long = 0,
    val memoryRssMb: Long = 0,
    val availableRamMb: Long = 0,
    val activeBackend: String = "Inactivo",
    val activeModel: String = "Ninguno",
    val hardwareTier: String = "NONE",
    val socModel: String = "",
    val activeRagDomain: String = "OFF",
    val ragLookupMs: Long = 0,
    val ragChunksCount: Int = 0,
    val lastRawPrompt: String = "",
    val lastRawResponse: String = "",
    // Separated Nori v3 telemetry fields (defaulted for backwards compatibility)
    val swapMs: Long = 0L,
    val prefillTps: Double = 0.0,
    val decodeTps: Double = 0.0,
    val kvReusedTokens: Int = 0,
    val rssAnonMb: Long = 0L,
    val rssFileMb: Long = 0L,
    val activeSlot: String = "CHAT",
    val thermalState: String = "COOL",
    val thermalHeadroom: Float? = null,
    val temperatureC: Float? = null,
    val currentSection: Int = 0,
    val totalSections: Int = 0
)

/**
 * Central offline inference repository for Experimento Nori.
 *
 * Bridges [ModelPoolManager] (dual-slot Chat/Document hot-swap across [LiteRtLmEngine] and
 * [LlamaCppEngine]), [ModelDownloadService], [KofuRagDatabase], and legacy UI/Console callers.
 *
 * Thread-safety invariant (PLAN Section 2 #14):
 * Compose `mutableStateOf` properties are NEVER mutated on `Dispatchers.IO`; all background
 * telemetry & download updates publish via [StateFlow] and mirror to Compose state on `Dispatchers.Main`.
 */
object LlamaRepository {
    private const val TAG = "LlamaRepository"
    private const val PREFS_SETTINGS = "kofu_assistant_settings"

    private val repositoryScope: CoroutineScope by lazy {
        CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var poolInstance: ModelPoolManager? = null

    private val poolInitLock = Any()

    // Thread-safe StateFlows (primary reactive source for Nori v3 UI & Orchestrator)
    private val _debugMetricsFlow = MutableStateFlow(DebugMetrics())
    val debugMetricsFlow: StateFlow<DebugMetrics> = _debugMetricsFlow.asStateFlow()

    val downloadStateFlow: StateFlow<DownloadState>
        get() = ModelDownloadService.downloadState

    // Compose-observable state (mutated ONLY on Dispatchers.Main!)
    var isModelLoaded: Boolean by mutableStateOf(false)
    var currentModelName: String by mutableStateOf("")
    var activeBackend: InferenceBackend by mutableStateOf(InferenceBackend.NONE)
    var lastBenchmarkStats: String by mutableStateOf("")

    // Autonomía 100% On-Device Offline por defecto
    var backendMode: BackendMode by mutableStateOf(BackendMode.LOCAL_CPP)
    var ollamaHost: String by mutableStateOf("http://127.0.0.1:11434")
    var ollamaModel: String by mutableStateOf("nori:latest")
    var isOllamaConnected: Boolean by mutableStateOf(false)
    var ollamaAvailableModels: List<String> by mutableStateOf(emptyList())

    // Configuración Edge, RAG y Aceleración Hardware
    var isRagEnabled: Boolean by mutableStateOf(true)
    var preferredAccelerator: AcceleratorPreference by mutableStateOf(AcceleratorPreference.AUTO)
    var activeHardwareTier: String by mutableStateOf("NONE")

    var temperature: Float by mutableStateOf(KofuEditionProfile.current.defaultTemperature)
    var topP: Float by mutableStateOf(0.9f)
    var repeatPenalty: Float by mutableStateOf(1.1f)
    var maxTokens: Int by mutableStateOf(KofuEditionProfile.current.defaultMaxTokens)
    var systemPrompt: String by mutableStateOf(KofuEditionProfile.current.defaultSystemPrompt)

    // Modo de Depuración
    var isDebugMode: Boolean by mutableStateOf(false)
    var debugMetrics: DebugMetrics by mutableStateOf(DebugMetrics())

    // Estado de descarga automática desde Hugging Face (mirrored on Main from ModelDownloadService)
    var isDownloadingModel: Boolean by mutableStateOf(false)
    var isDownloadPaused: Boolean by mutableStateOf(false)
    var downloadProgress: Float by mutableStateOf(0f)
    var downloadStatusText: String by mutableStateOf("")
    var currentDownloadingUrl: String by mutableStateOf("")
    var currentDownloadingFileName: String by mutableStateOf("")
    var currentDownloadingModelName: String by mutableStateOf("")
    var downloadTotalBytes: Long by mutableStateOf(0L)

    val ollamaClient: OllamaClient = OllamaClient(ollamaHost)
    private val supportedExtensions = listOf(".litertlm", ".task", ".tflite", ".bin", ".gguf")

    /**
     * Catalog of Nori Dual-Slot models (Chat = shebxyd/kofu-v2-edge, Document = Gemma 3 270M Muda-RAG
     * from shebxyd/gemma-3-270m-muda-rag connected to shebxyd/pure-knowledge-distilled RAG)
     * plus optional 1B Nori-Muda & legacy options.
     */
    val AVAILABLE_MODELS = listOf(
        ModelOption(
            id = "gemma3-270m-muda-rag",
            name = "Gemma 3 270M Muda-RAG (Docs · GGUF)",
            shortName = "Gemma 3 270M Muda",
            description = "Slot Documentos recomendado (shebxyd/gemma-3-270m-muda-rag, Q4_K_M ~170 MB) conectado a shebxyd/pure-knowledge-distilled. Motor RAG mudo sin muletillas, extracción directa, abstención NO_DATA y salida JSON.",
            fileName = "gemma-3-270m-muda-rag-q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/shebxyd/gemma-3-270m-muda-rag/resolve/main/gemma-3-270m-muda-rag-q4_k_m.gguf",
            sizeLabel = "~170 MB",
            isGemma4 = false,
            isRecommended = true,
            minBytes = 90_000_000L,
            sha256 = "",
            role = ModelRole.DOCUMENT,
            isLoraAdapter = false
        ),
        ModelOption(
            id = "gemma3-1b-it-litert",
            name = "Gemma 3 1B-IT (Chat · LiteRT GPU)",
            shortName = "Gemma 3 1B LiteRT",
            description = "Slot Chat alternativo para Snapdragon Adreno GPU (.litertlm INT4). Conversación rápida y fluida offline.",
            fileName = "gemma3-1b-it-int4.litertlm",
            downloadUrl = "https://huggingface.co/shebxyd/Nori-Gemma3-1B-Muda-RAG/resolve/main/gemma3-1b-it-int4.litertlm",
            sizeLabel = "~550 MB",
            isGemma4 = false,
            isRecommended = false,
            minBytes = 420_000_000L,
            sha256 = "",
            role = ModelRole.CHAT,
            isLoraAdapter = false
        ),
        ModelOption(
            id = "nori-muda-litert",
            name = "Nori-Muda 1B (Docs · LiteRT GPU)",
            shortName = "Nori-Muda LiteRT",
            description = "Slot Documentos alternativo para Adreno GPU (.litertlm INT4 fusionado). Modo Mudo APA 7, OOXML y RAG.",
            fileName = "Nori-Gemma3-1B-Muda-INT4.litertlm",
            downloadUrl = "https://huggingface.co/shebxyd/Nori-Gemma3-1B-Muda-RAG/resolve/main/Nori-Gemma3-1B-Muda-INT4.litertlm",
            sizeLabel = "~549 MB",
            isGemma4 = false,
            isRecommended = false,
            minBytes = 420_000_000L,
            sha256 = "",
            role = ModelRole.DOCUMENT,
            isLoraAdapter = false
        ),
        ModelOption(
            id = "gemma3-1b-it-gguf",
            name = "Gemma 3 1B-IT (Chat · GGUF Base)",
            shortName = "Gemma 3 1B GGUF",
            description = "Slot Chat universal ARMv8 GGUF Q4_K_M. Compatible con dispositivos 7nm/CPU.",
            fileName = "gemma-3-1b-it-q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/shebxyd/Nori-Gemma3-1B-Muda-RAG/resolve/main/gemma-3-1b-it-q4_k_m.gguf",
            sizeLabel = "~720 MB",
            isGemma4 = false,
            isRecommended = false,
            minBytes = 550_000_000L,
            sha256 = "",
            role = ModelRole.CHAT,
            isLoraAdapter = false
        ),
        ModelOption(
            id = "nori-muda-lora-gguf",
            name = "Nori-Muda LoRA (<50 ms Hot-Swap)",
            shortName = "Nori-Muda LoRA",
            description = "Adaptador LoRA GGUF sobre Gemma 3 1B-IT Base (~104 MB). Cambio instantáneo Chat <-> Documentos sin recargar pesos.",
            fileName = "nori-muda-lora-f16.gguf",
            downloadUrl = "https://huggingface.co/shebxyd/Nori-Gemma3-1B-Muda-RAG/resolve/main/nori-muda-lora-f16.gguf",
            sizeLabel = "~104 MB",
            isGemma4 = false,
            isRecommended = false,
            minBytes = 20_000_000L,
            sha256 = "",
            role = ModelRole.DOCUMENT,
            isLoraAdapter = true,
            baseModelId = "gemma3-1b-it-gguf"
        ),
        ModelOption(
            id = "nori-muda-gguf",
            name = "Nori-Muda 1B Full (Docs · GGUF)",
            shortName = "Nori-Muda GGUF",
            description = "Slot Documentos GGUF independiente Q4_K_M para teléfonos sin GPU LiteRT o modo secuencial GGUF.",
            fileName = "Nori-Gemma3-1B-Muda-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/shebxyd/Nori-Gemma3-1B-Muda-RAG/resolve/main/Nori-Gemma3-1B-Muda-Q4_K_M.gguf",
            sizeLabel = "~806 MB",
            isGemma4 = false,
            isRecommended = false,
            minBytes = 550_000_000L,
            sha256 = "",
            role = ModelRole.DOCUMENT,
            isLoraAdapter = false
        ),
        ModelOption(
            id = "kofu-v2",
            name = "Kofu v2 Edge 2B (Chat · GGUF)",
            shortName = "Kofu v2 Edge",
            description = "Slot Chat recomendado (shebxyd/kofu-v2-edge, Gemma 2 2B Q4_K_M ~1.6 GB). Conversación fluida en español, lógica de programación y razonamiento offline ARMv8.",
            fileName = "kofu-v2-edge-q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/shebxyd/kofu-v2-edge/resolve/main/kofu-v2-edge-q4_k_m.gguf",
            sizeLabel = "~1.6 GB",
            isGemma4 = false,
            isRecommended = true,
            minBytes = 1_400_000_000L,
            sha256 = "",
            role = ModelRole.CHAT,
            isLoraAdapter = false
        ),
        ModelOption(
            id = "kofu-2b",
            name = "Nori Lite 2B (Gemma 1 2B)",
            shortName = "Gemma 1 Lite",
            description = "Modelo ultraligero de baja huella de memoria para dispositivos 7nm.",
            fileName = "kofu-gemma-2b-edge-q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/shebxyd/kofu-2b-edge/resolve/main/kofu-gemma-2b-edge-q4_k_m.gguf",
            sizeLabel = "~1.4 GB",
            isGemma4 = false,
            isRecommended = false,
            minBytes = 1_200_000_000L,
            sha256 = "",
            role = ModelRole.CHAT,
            isLoraAdapter = false
        ),
        ModelOption(
            id = "kofu-gemma4",
            name = "Nori Pro 4B (Gemma 4 E4B)",
            shortName = "Gemma 4 Pro",
            description = "Modelo insignia de razonamiento profundo (requiere 12GB+ RAM).",
            fileName = "kofu-gemma4-edge-q4_k_m.gguf",
            downloadUrl = "https://huggingface.co/shebxyd/kofu-gemma4-edge/resolve/main/kofu-gemma4-edge-q4_k_m.gguf",
            sizeLabel = "~5.3 GB",
            isGemma4 = true,
            isRecommended = false,
            minBytes = 4_500_000_000L,
            sha256 = "",
            role = ModelRole.CHAT,
            isLoraAdapter = false
        )
    )

    var selectedModel: ModelOption by mutableStateOf(
        AVAILABLE_MODELS.find { it.id == "kofu-v2" } ?: AVAILABLE_MODELS.first()
    )

    var selectedChatModel: ModelOption by mutableStateOf(
        AVAILABLE_MODELS.find { it.id == "kofu-v2" } ?: AVAILABLE_MODELS.first()
    )

    var selectedDocumentModel: ModelOption by mutableStateOf(
        AVAILABLE_MODELS.find { it.id == "gemma3-270m-muda-rag" }
            ?: AVAILABLE_MODELS.first { it.role == ModelRole.DOCUMENT }
    )

    init {
        if (KofuNativeEngine.isNativeReady()) {
            KofuNativeEngine.nativeInit()
            syncNativeConfig()
            Log.i(TAG, "Motor nativo C++20 Edge inicializado")
        } else {
            Log.w(TAG, "Librería nativa C++ aún no cargada")
        }
    }

    /**
     * Initializes (once) and returns the process-wide [ModelPoolManager].
     */
    fun ensurePoolInitialized(context: Context): ModelPoolManager {
        poolInstance?.let { return it }
        synchronized(poolInitLock) {
            poolInstance?.let { return it }
            val appCtx = context.applicationContext
            appContext = appCtx
            val liteRt = LiteRtLmEngine.create(appCtx)
            val llama = LlamaCppEngine()
            val pool = ModelPoolManager(
                liteRtEngine = liteRt,
                llamaEngine = llama,
                memorySampler = { MemoryGuard.sample(appCtx) }
            )
            poolInstance = pool
            scanAndBindLocalModels(appCtx, pool)
            return pool
        }
    }

    fun getModelPoolOrNull(): ModelPoolManager? = poolInstance

    fun getRecommendedChatModel(preferLiteRt: Boolean = isLiteRtAvailable()): ModelOption {
        return AVAILABLE_MODELS.find { it.id == "kofu-v2" }
            ?: AVAILABLE_MODELS.first { it.role == ModelRole.CHAT }
    }

    fun getRecommendedDocumentModel(preferLiteRt: Boolean = isLiteRtAvailable()): ModelOption {
        return AVAILABLE_MODELS.find { it.id == "gemma3-270m-muda-rag" }
            ?: AVAILABLE_MODELS.first { it.role == ModelRole.DOCUMENT }
    }

    fun isLiteRtAvailable(): Boolean {
        val ctx = appContext ?: return !KofuEditionProfile.current.code.contains("7NM", ignoreCase = true)
        return LiteRtLmEngine.create(ctx).isSupported
    }

    fun modelsForRole(role: ModelRole): List<ModelOption> =
        AVAILABLE_MODELS.filter { it.role == role }

    fun installRecommendedPair(context: Context, preferLiteRt: Boolean = isLiteRtAvailable()) {
        val chat = getRecommendedChatModel(preferLiteRt)
        val doc = getRecommendedDocumentModel(preferLiteRt)
        repositoryScope.launch {
            selectedChatModel = chat
            selectedDocumentModel = doc
            selectedModel = chat
            savePreferences(context)
        }
        ModelDownloadService.enqueueRecommendedPair(context, chat, doc)
    }

    /**
     * Mirrors download state updates strictly on Dispatchers.Main (called by ModelDownloadService).
     */
    fun applyDownloadStateOnMain(state: DownloadState) {
        repositoryScope.launch {
            isDownloadingModel = state.isDownloading
            isDownloadPaused = state.isPaused
            downloadProgress = state.progress
            downloadStatusText = state.statusText
            downloadTotalBytes = state.totalBytes
            state.currentItem?.let { item ->
                currentDownloadingUrl = item.url
                currentDownloadingFileName = item.fileName
                currentDownloadingModelName = item.modelName
            }
        }
    }

    fun updateThermalTelemetry(snap: ThermalSnapshot) {
        val updated = _debugMetricsFlow.value.copy(
            thermalState = snap.state.label,
            thermalHeadroom = snap.headroom,
            temperatureC = snap.temperatureC
        )
        _debugMetricsFlow.value = updated
        repositoryScope.launch {
            debugMetrics = updated
        }
    }

    fun updateSectionTelemetry(currentSection: Int, totalSections: Int) {
        val updated = _debugMetricsFlow.value.copy(
            currentSection = currentSection,
            totalSections = totalSections
        )
        _debugMetricsFlow.value = updated
        repositoryScope.launch {
            debugMetrics = updated
        }
    }

    fun publishDebugMetrics(metrics: DebugMetrics) {
        _debugMetricsFlow.value = metrics
        repositoryScope.launch {
            debugMetrics = metrics
        }
    }

    fun syncNativeConfig(
        effectiveTemp: Float = temperature,
        effectiveSystemPrompt: String = systemPrompt,
        effectiveMaxTokens: Int = maxTokens
    ) {
        if (!KofuNativeEngine.isNativeReady()) return
        KofuNativeEngine.nativeSetPreferredAccelerator(preferredAccelerator.code)
        KofuNativeEngine.nativeSetGenerationConfig(
            temperature = effectiveTemp,
            topP = topP,
            repeatPenalty = repeatPenalty,
            maxTokens = effectiveMaxTokens,
            systemPrompt = effectiveSystemPrompt
        )
    }

    fun filterInferenceHistory(turns: List<TurnMessage>, welcomeText: String): List<TurnMessage> {
        val cleaned = mutableListOf<TurnMessage>()
        var seenUser = false
        for (turn in turns) {
            val content = turn.content.trim()
            if (content.isBlank()) continue
            if (content == welcomeText ||
                content.startsWith("Error [") ||
                content.startsWith("Error de motor:") ||
                content == "Sin respuesta del motor."
            ) {
                continue
            }
            val role = turn.role.lowercase()
            if (!seenUser) {
                if (role != "user") continue
                seenUser = true
            }
            cleaned.add(TurnMessage(role = role, content = content))
        }
        return cleaned
    }

    fun loadPreferences(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val prefs = appCtx.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val edition = KofuEditionProfile.current
        val preferLiteRt = !edition.code.contains("7NM", ignoreCase = true)

        ollamaHost = prefs.getString("ollama_host", "http://127.0.0.1:11434") ?: "http://127.0.0.1:11434"
        ollamaModel = prefs.getString("ollama_model", "nori:latest") ?: "nori:latest"
        val savedMode = prefs.getString("backend_mode", BackendMode.LOCAL_CPP.name)
        backendMode = runCatching {
            BackendMode.valueOf(savedMode ?: BackendMode.LOCAL_CPP.name)
        }.getOrDefault(BackendMode.LOCAL_CPP)

        val defaultChat = getRecommendedChatModel(preferLiteRt)
        val defaultDoc = getRecommendedDocumentModel(preferLiteRt)

        val savedChatId = prefs.getString("selected_chat_model_id", prefs.getString("selected_model_id", defaultChat.id))
        selectedChatModel = AVAILABLE_MODELS.find { it.id == savedChatId } ?: defaultChat
        selectedModel = selectedChatModel

        val savedDocId = prefs.getString("selected_doc_model_id", defaultDoc.id)
        selectedDocumentModel = AVAILABLE_MODELS.find { it.id == savedDocId } ?: defaultDoc

        isRagEnabled = prefs.getBoolean("rag_enabled", true)
        val accelCode = prefs.getInt("preferred_accelerator", AcceleratorPreference.AUTO.code)
        preferredAccelerator = AcceleratorPreference.entries.find { it.code == accelCode } ?: AcceleratorPreference.AUTO

        temperature = prefs.getFloat("temperature", edition.defaultTemperature)
        topP = prefs.getFloat("top_p", 0.9f)
        repeatPenalty = prefs.getFloat("repeat_penalty", 1.1f)
        maxTokens = prefs.getInt("max_tokens", edition.defaultMaxTokens)
        systemPrompt = prefs.getString("system_prompt", edition.defaultSystemPrompt) ?: edition.defaultSystemPrompt
        isDebugMode = prefs.getBoolean("debug_mode", false)

        isDownloadPaused = prefs.getBoolean("download_paused", false)
        currentDownloadingUrl = prefs.getString("download_url", "") ?: ""
        currentDownloadingFileName = prefs.getString("download_file_name", "") ?: ""
        currentDownloadingModelName = prefs.getString("download_model_name", "") ?: ""
        downloadTotalBytes = prefs.getLong("download_total_bytes", 0L)

        val pool = ensurePoolInitialized(appCtx)
        val savedPolicy = prefs.getString("swap_policy", SwapStrategy.AUTO.name)
        runCatching { SwapStrategy.valueOf(savedPolicy ?: SwapStrategy.AUTO.name) }
            .onSuccess { pool.setPolicy(it) }
        val savedCooldown = prefs.getInt("swap_cooldown_sec", ModelPoolManager.DEFAULT_COOLDOWN_SECONDS)
        pool.setSwapCooldownSeconds(savedCooldown)

        val partial = getPartialModelFile(appCtx, selectedModel)
        if (partial != null) {
            val expected = getExpectedMinSize(selectedModel)
            val pct = (partial.length().toFloat() / expected.coerceAtLeast(1L)).coerceIn(0f, 0.99f)
            downloadProgress = pct
            isDownloadPaused = true
            downloadStatusText = "Descarga pausada (${(pct * 100).toInt()}%)"
            currentDownloadingFileName = selectedModel.fileName
            currentDownloadingModelName = selectedModel.name
            currentDownloadingUrl = selectedModel.downloadUrl
        }

        ollamaClient.updateBaseUrl(ollamaHost)
        syncNativeConfig()
    }

    fun savePreferences(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val prefs = appCtx.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val pool = poolInstance
        prefs.edit().apply {
            putString("ollama_host", ollamaHost)
            putString("ollama_model", ollamaModel)
            putString("backend_mode", backendMode.name)
            putString("selected_model_id", selectedModel.id)
            putString("selected_chat_model_id", selectedChatModel.id)
            putString("selected_doc_model_id", selectedDocumentModel.id)
            putBoolean("rag_enabled", isRagEnabled)
            putInt("preferred_accelerator", preferredAccelerator.code)
            putFloat("temperature", temperature)
            putFloat("top_p", topP)
            putFloat("repeat_penalty", repeatPenalty)
            putInt("max_tokens", maxTokens)
            putString("system_prompt", systemPrompt)
            putBoolean("debug_mode", isDebugMode)
            putBoolean("download_paused", isDownloadPaused)
            putString("download_url", currentDownloadingUrl)
            putString("download_file_name", currentDownloadingFileName)
            putString("download_model_name", currentDownloadingModelName)
            putLong("download_total_bytes", downloadTotalBytes)
            if (pool != null) {
                putString("swap_policy", pool.requestedPolicy.value.name)
                putInt("swap_cooldown_sec", pool.swapCooldownSeconds.value)
            }
            apply()
        }
        ollamaClient.updateBaseUrl(ollamaHost)
        syncNativeConfig()
    }

    /**
     * Scans `externalFilesDir` for `.litertlm`, `.task`, `.tflite`, and `.gguf` files and binds
     * available Chat and Document models into [ModelPoolManager].
     */
    fun scanAndBindLocalModels(context: Context, pool: ModelPoolManager = ensurePoolInitialized(context)) {
        val externalDir = context.getExternalFilesDir(null) ?: return
        val liteRtSupported = isLiteRtAvailable()

        // 1. Try binding selected Chat model first, else any downloaded Chat catalog model
        val chatCandidates = (listOf(selectedChatModel) + modelsForRole(ModelRole.CHAT)).distinctBy { it.id }
        var boundChat: SlotModelBinding? = null
        for (opt in chatCandidates) {
            if (opt.isLiteRt && !liteRtSupported) continue
            val file = getLocalModelFile(context, opt)
            if (file != null && ModelHeaderValidator.isValidModelHeader(file, opt.fileName)) {
                boundChat = opt.toSlotBinding(file)
                break
            }
        }

        // 2. Fallback: scan any unrecognized local .litertlm/.task/.gguf in externalFilesDir
        if (boundChat == null) {
            val discovered = externalDir.listFiles { f ->
                f.isFile && f.length() >= 10_000_000L && isSupportedModelFile(f.name)
            }?.sortedByDescending { it.lastModified() }?.firstOrNull { f ->
                val isLite = isLiteRtFileName(f.name)
                (!isLite || liteRtSupported) && ModelHeaderValidator.isValidModelHeader(f, f.name)
            }
            if (discovered != null) {
                boundChat = SlotModelBinding(
                    role = ModelRole.CHAT,
                    modelId = discovered.nameWithoutExtension,
                    modelName = discovered.name,
                    filePath = discovered.absolutePath,
                    isLiteRt = isLiteRtFileName(discovered.name)
                )
            }
        }

        if (boundChat != null) {
            pool.configureSlot(boundChat)
        } else {
            pool.clearSlot(ModelRole.CHAT)
        }

        // 3. Try binding selected Document model (or LoRA adapter if compatible base exists)
        val docCandidates = (listOf(selectedDocumentModel) + modelsForRole(ModelRole.DOCUMENT)).distinctBy { it.id }
        var boundDoc: SlotModelBinding? = null
        for (opt in docCandidates) {
            if (opt.isLiteRt && !liteRtSupported) continue
            val file = getLocalModelFile(context, opt) ?: continue
            if (!ModelHeaderValidator.isValidModelHeader(file, opt.fileName)) continue

            val basePath = if (opt.isLoraAdapter) {
                val baseOpt = AVAILABLE_MODELS.find { it.id == opt.baseModelId }
                val baseFile = baseOpt?.let { getLocalModelFile(context, it) }
                baseFile?.absolutePath ?: boundChat?.takeIf { !it.isLiteRt }?.filePath
            } else {
                null
            }
            if (opt.isLoraAdapter && basePath == null) continue

            boundDoc = opt.toSlotBinding(file, basePath)
            break
        }

        if (boundDoc != null) {
            pool.configureSlot(boundDoc)
        } else {
            pool.clearSlot(ModelRole.DOCUMENT)
        }
    }

    private fun ModelOption.toSlotBinding(file: File, resolvedBasePath: String? = null): SlotModelBinding {
        return SlotModelBinding(
            role = role,
            modelId = id,
            modelName = name,
            filePath = file.absolutePath,
            isLoraAdapter = isLoraAdapter,
            baseModelPath = resolvedBasePath,
            isLiteRt = isLiteRt
        )
    }

    private fun isSupportedModelFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".litertlm") || lower.endsWith(".task") || lower.endsWith(".gguf") || lower.endsWith(".tflite")
    }

    private fun isLiteRtFileName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".litertlm") || lower.endsWith(".task") || lower.endsWith(".tflite")
    }

    fun probeOllama(scope: CoroutineScope, onFinished: (Boolean) -> Unit = {}) {
        if (backendMode == BackendMode.LOCAL_CPP) {
            onFinished(false)
            return
        }
        scope.launch(Dispatchers.IO) {
            val res = ollamaClient.checkHealthAndFetchModels()
            withContext(Dispatchers.Main) {
                if (res.isSuccess) {
                    val models = res.getOrNull() ?: emptyList()
                    val names = models.map { it.name }
                    isOllamaConnected = true
                    ollamaAvailableModels = names

                    if (names.any { it.contains("nori") || it.contains("kofu") }) {
                        ollamaModel = names.first { it.contains("nori") || it.contains("kofu") }
                    } else if (names.isNotEmpty() && !names.contains(ollamaModel)) {
                        ollamaModel = names.first()
                    }

                    if (backendMode == BackendMode.OLLAMA || (backendMode == BackendMode.AUTO && !isAnyLocalEngineLoaded())) {
                        activeBackend = InferenceBackend.OLLAMA_SERVER
                        isModelLoaded = true
                        currentModelName = "$ollamaModel (Ollama)"
                        publishDebugMetrics(
                            _debugMetricsFlow.value.copy(
                                activeBackend = "Servidor Ollama",
                                activeModel = ollamaModel
                            )
                        )
                    }
                    onFinished(true)
                } else {
                    isOllamaConnected = false
                    if (backendMode == BackendMode.OLLAMA) {
                        isModelLoaded = false
                        activeBackend = InferenceBackend.NONE
                    }
                    onFinished(false)
                }
            }
        }
    }

    private fun isAnyLocalEngineLoaded(): Boolean {
        val state = poolInstance?.poolState?.value
        if (state is PoolState.Ready || state is PoolState.Generating || state is PoolState.Cooldown) {
            return true
        }
        return KofuNativeEngine.isNativeReady() && KofuNativeEngine.nativeIsModelLoaded()
    }

    /**
     * Loads a local or imported model URI, routing `.litertlm`/`.task` to [LiteRtLmEngine] and
     * `.gguf` to [LlamaCppEngine] via [ModelPoolManager] (fixes PLAN Section 2 #15).
     */
    fun loadModel(
        context: Context,
        modelUri: Uri,
        scope: CoroutineScope = repositoryScope,
        role: ModelRole = ModelRole.CHAT
    ) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val fileName = resolveFileName(appCtx, modelUri)
        val lower = fileName.lowercase()

        if (supportedExtensions.none { lower.endsWith(it) }) {
            repositoryScope.launch {
                isModelLoaded = false
                activeBackend = InferenceBackend.NONE
                currentModelName = "Error: Formato no soportado (.litertlm, .task, .tflite, .gguf)"
            }
            Log.e(TAG, "Extensión no soportada: $lower")
            return
        }

        val pool = ensurePoolInitialized(appCtx)

        scope.launch(Dispatchers.IO) {
            val localFilePath = resolveLocalFilePath(appCtx, modelUri, fileName)
            var loaded = false

            if (localFilePath != null) {
                val localFile = File(localFilePath)
                val headerCheck = ModelHeaderValidator.validateFile(localFile, fileName)
                if (!headerCheck.isValid) {
                    Log.e(TAG, "Cabecera de modelo inválida: ${headerCheck.reason}")
                } else {
                    val catalogOpt = AVAILABLE_MODELS.find { it.fileName.equals(fileName, ignoreCase = true) }
                    val targetRole = catalogOpt?.role ?: role
                    val isLite = isLiteRtFileName(fileName)
                    val basePath = if (catalogOpt?.isLoraAdapter == true) {
                        val baseOpt = AVAILABLE_MODELS.find { it.id == catalogOpt.baseModelId }
                        baseOpt?.let { getLocalModelFile(appCtx, it)?.absolutePath }
                            ?: pool.getSlotBinding(ModelRole.CHAT)?.takeIf { !it.isLiteRt }?.filePath
                    } else {
                        null
                    }

                    pool.configureSlot(
                        SlotModelBinding(
                            role = targetRole,
                            modelId = catalogOpt?.id ?: localFile.nameWithoutExtension,
                            modelName = catalogOpt?.name ?: fileName,
                            filePath = localFile.absolutePath,
                            isLoraAdapter = catalogOpt?.isLoraAdapter ?: false,
                            baseModelPath = basePath,
                            isLiteRt = isLite
                        )
                    )
                    loaded = pool.acquire(targetRole, forceSwap = true).isSuccess
                }
            }

            syncUiFromPoolOnMain(pool, loaded)
        }
    }

    /**
     * Synchronous model load by file path (used by ADB console and stress benchmarks).
     */
    suspend fun loadModelFromPathSync(
        context: Context,
        filePath: String,
        role: ModelRole = ModelRole.CHAT
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val file = File(filePath)
        if (!file.exists() || !file.canRead()) {
            Log.e(TAG, "Modelo no encontrado o sin permiso de lectura: $filePath")
            return@withContext false
        }
        val pool = ensurePoolInitialized(appCtx)
        val catalogOpt = AVAILABLE_MODELS.find { it.fileName.equals(file.name, ignoreCase = true) }
        val targetRole = catalogOpt?.role ?: role
        pool.configureSlot(
            SlotModelBinding(
                role = targetRole,
                modelId = catalogOpt?.id ?: file.nameWithoutExtension,
                modelName = catalogOpt?.name ?: file.name,
                filePath = file.absolutePath,
                isLoraAdapter = catalogOpt?.isLoraAdapter ?: false,
                isLiteRt = isLiteRtFileName(file.name)
            )
        )
        val ok = pool.acquire(targetRole, forceSwap = true).isSuccess
        syncUiFromPoolOnMain(pool, ok)
        ok
    }

    private suspend fun syncUiFromPoolOnMain(pool: ModelPoolManager, loaded: Boolean) {
        val telemetry = pool.lastTelemetry.value
        val statsJson = if (KofuNativeEngine.isNativeReady()) KofuNativeEngine.nativeGetStatsJson() else "{}"
        val roleLabel = pool.currentRole?.name ?: "CHAT"
        withContext(Dispatchers.Main) {
            if (loaded) {
                isModelLoaded = true
                currentModelName = telemetry.activeModelName.ifBlank {
                    if (KofuNativeEngine.isNativeReady()) KofuNativeEngine.nativeGetModelName() else "Nori"
                }
                activeHardwareTier = telemetry.hardwareTier.ifBlank {
                    if (KofuNativeEngine.isNativeReady()) KofuNativeEngine.nativeGetActiveHardwareTier() else "EDGE"
                }
                activeBackend = when (telemetry.backendType) {
                    EngineBackendType.LITERT_GPU, EngineBackendType.LITERT_CPU -> InferenceBackend.LITERT
                    EngineBackendType.LLAMA_CPP, EngineBackendType.LLAMA_LORA -> InferenceBackend.GGUF_FALLBACK
                    EngineBackendType.NONE -> InferenceBackend.NONE
                }
                lastBenchmarkStats = statsJson
                publishDebugMetrics(
                    _debugMetricsFlow.value.copy(
                        activeBackend = "${telemetry.backendType.displayName} [$activeHardwareTier]",
                        activeModel = currentModelName,
                        hardwareTier = activeHardwareTier,
                        socModel = telemetry.socModel,
                        availableRamMb = telemetry.availableRamMb,
                        rssAnonMb = telemetry.rssAnonMb,
                        rssFileMb = telemetry.rssFileMb,
                        memoryRssMb = telemetry.rssAnonMb + telemetry.rssFileMb,
                        swapMs = telemetry.swapMs,
                        activeSlot = roleLabel
                    )
                )
            } else {
                if (isOllamaConnected && backendMode != BackendMode.LOCAL_CPP) {
                    activeBackend = InferenceBackend.OLLAMA_SERVER
                    isModelLoaded = true
                    currentModelName = "$ollamaModel (Ollama)"
                } else {
                    isModelLoaded = false
                    activeBackend = InferenceBackend.NONE
                    activeHardwareTier = "NONE"
                    currentModelName = "Error: Fallo al cargar modelo"
                }
            }
        }
    }

    private fun resolveLocalFilePath(context: Context, uri: Uri, fileName: String): String? {
        if (uri.scheme == "file") {
            return uri.path
        }
        return try {
            val safeFileName = File(fileName).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val cacheFile = File(context.cacheDir, "kofu_active_model_$safeFileName")
            if (!cacheFile.canonicalPath.startsWith(context.cacheDir.canonicalPath)) {
                Log.e(TAG, "Ruta no permitida (Path Traversal)")
                return null
            }

            context.cacheDir.listFiles { file ->
                file.name.startsWith("kofu_active_model_") && file.name != cacheFile.name
            }?.forEach { staleFile ->
                staleFile.delete()
            }

            if (!cacheFile.exists() || cacheFile.length() < 1024L) {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(cacheFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
            cacheFile.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Error resolviendo ruta local de archivo", e)
            null
        }
    }

    private fun resolveFileName(context: Context, uri: Uri): String {
        if (uri.scheme == "content") {
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex >= 0) {
                            return cursor.getString(nameIndex)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo consultar DISPLAY_NAME", e)
            }
        }
        return uri.lastPathSegment ?: "modelo_nori.gguf"
    }

    fun generateChatStream(
        history: List<TurnMessage>,
        maxTokensOverride: Int? = null,
        role: ModelRole = ModelRole.CHAT,
        systemPromptOverride: String? = null,
        grammarGbnf: String? = null
    ): Flow<String> = flow {
        val shouldUseOllama = when (backendMode) {
            BackendMode.OLLAMA -> true
            BackendMode.LOCAL_CPP -> false
            BackendMode.AUTO -> activeBackend == InferenceBackend.OLLAMA_SERVER || (!isAnyLocalEngineLoaded() && isOllamaConnected)
        }

        var effectiveHistory = history
        var effectiveTemp = temperature
        var effectiveSystem = systemPromptOverride ?: systemPrompt
        var ragDomainLabel = "OFF"
        var ragLookupMs = 0L
        var ragChunksCount = 0

        val lastUserIdx = history.indexOfLast { it.role.equals("user", ignoreCase = true) }
        val ctx = appContext
        if (role == ModelRole.CHAT && isRagEnabled && lastUserIdx >= 0 && ctx != null) {
            val userQuery = history[lastUserIdx].content
            val ragResult = KofuRagDatabase.getInstance(ctx).retrieveDynamicContext(userQuery)
            val grounded = HallucinationGuard.prepareGroundedPrompt(
                userQuery = userQuery,
                ragResult = ragResult,
                baseTemperature = temperature,
                baseSystemPrompt = effectiveSystem
            )
            effectiveTemp = grounded.effectiveTemperature
            effectiveSystem = grounded.effectiveSystemPrompt
            ragDomainLabel = ragResult.domain.id
            ragLookupMs = ragResult.lookupTimeMs
            ragChunksCount = ragResult.matchedChunks.size

            if (grounded.augmentedUserPrompt != userQuery) {
                val mutable = history.toMutableList()
                mutable[lastUserIdx] = TurnMessage("user", grounded.augmentedUserPrompt)
                effectiveHistory = mutable
            }
        }

        // Inject compact document summary when chatting after a document was generated
        val docSummary = poolInstance?.handoffContext?.value?.documentSummary.orEmpty()
        if (role == ModelRole.CHAT && docSummary.isNotBlank() && !effectiveSystem.contains(docSummary)) {
            effectiveSystem = "$effectiveSystem\n[CONTEXTO DEL ÚLTIMO DOCUMENTO]: $docSummary"
        }

        val effectiveMaxTokens = maxTokensOverride ?: maxTokens
        val fullPromptRepresentation = buildString {
            append("[SYSTEM | slot=").append(role.name).append(" | temp=").append("%.2f".format(effectiveTemp))
            append(" | RAG=").append(ragDomainLabel).append("]: ").append(effectiveSystem).append('\n')
            effectiveHistory.forEach {
                append('[').append(it.role.uppercase()).append("]: ").append(it.content).append('\n')
            }
        }.trimEnd()

        val startTime = System.currentTimeMillis()

        if (shouldUseOllama) {
            var ttftLatency = 0L
            val accumulated = StringBuilder()

            ollamaClient.chatStream(
                history = effectiveHistory,
                modelName = ollamaModel,
                systemPrompt = effectiveSystem,
                temperature = effectiveTemp,
                topP = topP,
                repeatPenalty = repeatPenalty,
                maxTokens = effectiveMaxTokens,
                onFirstTokenLatency = { ttft -> ttftLatency = ttft }
            ).collect { chunk ->
                if (chunk.content.isNotEmpty()) {
                    accumulated.append(chunk.content)
                    emit(chunk.content)
                }

                if (chunk.isDone) {
                    val totalDurationMs = System.currentTimeMillis() - startTime
                    val evalSec = if (chunk.evalDurationNs > 0) chunk.evalDurationNs / 1_000_000_000.0 else (totalDurationMs / 1000.0)
                    val tps = if (evalSec > 0.0 && chunk.evalCount > 0) chunk.evalCount / evalSec else 0.0

                    publishDebugMetrics(
                        _debugMetricsFlow.value.copy(
                            tokensGenerated = chunk.evalCount,
                            tokensPerSec = tps,
                            decodeTps = tps,
                            latencyFirstTokenMs = ttftLatency,
                            totalDurationMs = totalDurationMs,
                            activeBackend = "Servidor Ollama (${ollamaClient.getBaseUrl()})",
                            activeModel = ollamaModel,
                            hardwareTier = "REMOTE",
                            activeRagDomain = ragDomainLabel,
                            ragLookupMs = ragLookupMs,
                            ragChunksCount = ragChunksCount,
                            lastRawPrompt = fullPromptRepresentation,
                            lastRawResponse = accumulated.toString()
                        )
                    )
                }
            }
            return@flow
        }

        val pool = ctx?.let { ensurePoolInitialized(it) } ?: poolInstance
        if (pool == null) {
            emit("Error [Nori Engine]: Pool de modelos no inicializado.")
            return@flow
        }

        val boundedHistory = if (effectiveHistory.size > 16) {
            val sysTurns = effectiveHistory.filter { it.role == "system" }
            val recentTurns = effectiveHistory.filter { it.role != "system" }.takeLast(14)
            sysTurns + recentTurns
        } else {
            effectiveHistory
        }

        val responseAcc = StringBuilder()
        var tokenCount = 0
        var firstTokenTime = 0L

        val genRequest = GenerationRequest(
            systemPrompt = effectiveSystem,
            history = boundedHistory,
            temperature = effectiveTemp,
            topP = topP,
            repeatPenalty = repeatPenalty,
            maxTokens = effectiveMaxTokens,
            grammarGbnf = grammarGbnf
        )

        try {
            pool.generateStream(role, genRequest).collect { token ->
                if (tokenCount == 0) {
                    firstTokenTime = System.currentTimeMillis() - startTime
                }
                tokenCount++
                responseAcc.append(token)
                emit(token)
            }
        } catch (ce: CancellationException) {
            pool.stopGeneration()
            throw ce
        } finally {
            val totalTime = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
            val telemetry: EngineTelemetry = pool.lastTelemetry.value
            val tps = if (telemetry.decodeTps > 0.0) telemetry.decodeTps else tokenCount / (totalTime / 1000.0)
            val statsJson = if (KofuNativeEngine.isNativeReady()) KofuNativeEngine.nativeGetStatsJson() else "{}"

            val newMetrics = _debugMetricsFlow.value.copy(
                tokensGenerated = if (telemetry.tokensGenerated > 0) telemetry.tokensGenerated else tokenCount,
                tokensPerSec = tps,
                decodeTps = telemetry.decodeTps.takeIf { it > 0.0 } ?: tps,
                prefillTps = telemetry.prefillTps,
                latencyFirstTokenMs = if (telemetry.ttftMs > 0L) telemetry.ttftMs else firstTokenTime,
                totalDurationMs = totalTime,
                memoryRssMb = telemetry.rssAnonMb + telemetry.rssFileMb,
                rssAnonMb = telemetry.rssAnonMb,
                rssFileMb = telemetry.rssFileMb,
                availableRamMb = telemetry.availableRamMb,
                swapMs = telemetry.swapMs,
                kvReusedTokens = telemetry.kvReusedTokens,
                activeBackend = "${telemetry.backendType.displayName} [${telemetry.hardwareTier}]",
                activeModel = telemetry.activeModelName.ifBlank { currentModelName },
                hardwareTier = telemetry.hardwareTier,
                socModel = telemetry.socModel,
                activeSlot = (pool.currentRole ?: role).name,
                activeRagDomain = ragDomainLabel,
                ragLookupMs = ragLookupMs,
                ragChunksCount = ragChunksCount,
                lastRawPrompt = fullPromptRepresentation,
                lastRawResponse = responseAcc.toString()
            )
            publishDebugMetrics(newMetrics)

            withContext(Dispatchers.Main) {
                activeHardwareTier = telemetry.hardwareTier
                lastBenchmarkStats = statsJson
                if (telemetry.activeModelName.isNotBlank()) {
                    currentModelName = telemetry.activeModelName
                    isModelLoaded = true
                }
            }
        }

    }.flowOn(Dispatchers.IO)

    suspend fun runAutomatedStressBenchmark(
        context: Context,
        questionCount: Int = 500,
        maxTokensPerQuestion: Int = 16,
        fullLlmAllQuestions: Boolean = false,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val ragDb = KofuRagDatabase.getInstance(appCtx)
        val questions = KofuBenchmark500Suite.generate500Questions().take(questionCount.coerceIn(1, 500))
        val hasModel = isAnyLocalEngineLoaded()

        val sessions = ChatCacheManager.loadSessions(appCtx)
        val benchSession = ChatSession(title = "Benchmark 500 Preguntas (${if (hasModel) "On-Device LLM" else "RAG Only"})")
        sessions.add(0, benchSession)

        val reportResults = JSONArray()
        var domainHits = 0
        var totalRagMs = 0L
        var totalInferenceMs = 0L
        var totalTokensGen = 0
        var llmEvaluatedCount = 0
        var minAvailRamMb = Long.MAX_VALUE
        var maxRssMb = 0L
        var errorCount = 0

        val startAllMs = System.currentTimeMillis()
        Log.i("KofuConsole", "=== INICIANDO BENCHMARK DE ${questions.size} PREGUNTAS (ModelLoaded=$hasModel | FullLLM=$fullLlmAllQuestions) ===")

        for ((idx, q) in questions.withIndex()) {
            val ragRes = ragDb.retrieveDynamicContext(q.prompt)
            val domainOk = ragRes.domain == q.expectedDomain || q.category == "STRESS_ANTI_HALLUCINATION"
            if (domainOk) domainHits++
            totalRagMs += ragRes.lookupTimeMs

            val grounded = HallucinationGuard.prepareGroundedPrompt(
                userQuery = q.prompt,
                ragResult = ragRes,
                baseTemperature = temperature,
                baseSystemPrompt = systemPrompt
            )

            val runLlmOnThisItem = hasModel && (fullLlmAllQuestions || (idx % 20 == 0))
            val responseBuilder = StringBuilder()
            val qStart = System.currentTimeMillis()
            if (runLlmOnThisItem) {
                llmEvaluatedCount++
                try {
                    generateChatStream(
                        history = listOf(TurnMessage("user", q.prompt)),
                        maxTokensOverride = maxTokensPerQuestion
                    ).collect { tok ->
                        responseBuilder.append(tok)
                    }
                } catch (e: Exception) {
                    errorCount++
                    Log.e("KofuConsole", "Error en pregunta #${q.id}: ${e.message}", e)
                }
            } else {
                responseBuilder.append(
                    if (ragRes.formattedContext.isNotBlank()) ragRes.formattedContext
                    else "[CHITCHAT / SIN CONTEXTO EXTRA]"
                )
            }
            val qElapsed = System.currentTimeMillis() - qStart
            if (runLlmOnThisItem) {
                totalInferenceMs += qElapsed
            }

            val cleanResp = HallucinationGuard.sanitizeAndValidateResponse(responseBuilder.toString())
            if (cleanResp.isBlank() || cleanResp.startsWith("Error [")) {
                errorCount++
            }

            val m = _debugMetricsFlow.value
            if (runLlmOnThisItem) {
                totalTokensGen += m.tokensGenerated
                if (m.availableRamMb > 0 && m.availableRamMb < minAvailRamMb) {
                    minAvailRamMb = m.availableRamMb
                }
                if (m.memoryRssMb > maxRssMb) {
                    maxRssMb = m.memoryRssMb
                }
            }

            benchSession.messages.add(ChatMessageData(sender = "USER", text = q.prompt))
            benchSession.messages.add(ChatMessageData(sender = "NORI", text = cleanResp.ifBlank { "[vacío]" }))
            ChatCacheManager.compactSessionsInPlace(sessions)

            if ((idx + 1) % 25 == 0 || idx == questions.lastIndex) {
                ChatCacheManager.flushSync(appCtx, sessions)
                val tpsAvg = if (totalInferenceMs > 0) (totalTokensGen * 1000.0) / totalInferenceMs else 0.0
                val summaryLine = "Progreso ${idx + 1}/${questions.size} | DomOK=$domainHits | RAG=${totalRagMs}ms | LLMCalls=$llmEvaluatedCount | GenTok=$totalTokensGen (${"%.1f".format(tpsAvg)} t/s) | MaxRSS=${maxRssMb}MB | MinAvailRAM=${if (minAvailRamMb == Long.MAX_VALUE) 0 else minAvailRamMb}MB | Err=$errorCount"
                Log.i("KofuConsole", summaryLine)
                onProgress(idx + 1, summaryLine)
            }

            if (runLlmOnThisItem || q.isAntiHallucinationTrap || cleanResp.startsWith("Error")) {
                val item = JSONObject().apply {
                    put("id", q.id)
                    put("category", q.category)
                    put("domain", ragRes.domain.id)
                    put("llm_evaluated", runLlmOnThisItem)
                    put("rag_ms", ragRes.lookupTimeMs)
                    put("effective_temp", grounded.effectiveTemperature.toDouble())
                    put("elapsed_ms", qElapsed)
                    put("prompt", q.prompt)
                    put("response_preview", cleanResp.take(180))
                }
                reportResults.put(item)
            }
        }

        ChatCacheManager.flushSync(appCtx, sessions)
        val totalWallMs = System.currentTimeMillis() - startAllMs
        val avgTps = if (totalInferenceMs > 0) (totalTokensGen * 1000.0) / totalInferenceMs else 0.0

        val finalReport = JSONObject().apply {
            put("total_questions", questions.size)
            put("llm_evaluated_questions", llmEvaluatedCount)
            put("model_loaded", hasModel)
            put("model_name", _debugMetricsFlow.value.activeModel)
            put("hardware_tier", _debugMetricsFlow.value.hardwareTier)
            put("domain_routing_accuracy_pct", (domainHits * 100.0) / questions.size)
            put("total_rag_lookup_ms", totalRagMs)
            put("avg_rag_lookup_ms", totalRagMs.toDouble() / questions.size)
            put("total_tokens_generated", totalTokensGen)
            put("avg_tokens_per_sec", avgTps)
            put("max_rss_mb", maxRssMb)
            put("min_available_ram_mb", if (minAvailRamMb == Long.MAX_VALUE) 0 else minAvailRamMb)
            put("persisted_session_messages", benchSession.messages.size)
            put("error_count", errorCount)
            put("total_wall_time_ms", totalWallMs)
            put("samples", reportResults)
        }

        val outDir = appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
        val reportFile = File(outDir, "kofu_stress_500_report.json")
        reportFile.writeText(finalReport.toString(2), Charsets.UTF_8)

        Log.i("KofuConsole", "=== BENCHMARK 500 COMPLETADO EN ${totalWallMs}ms | Archivo=${reportFile.absolutePath} ===")
        reportFile
    }

    fun cancelGeneration() {
        poolInstance?.stopGeneration()
        if (KofuNativeEngine.isNativeReady()) {
            KofuNativeEngine.nativeCancelGeneration()
        }
    }

    fun getExpectedMinSize(modelOption: ModelOption): Long = modelOption.minBytes

    fun isModelDownloaded(context: Context, modelOption: ModelOption): Boolean {
        return getLocalModelFile(context, modelOption) != null
    }

    fun getLocalModelFile(context: Context, modelOption: ModelOption): File? {
        val externalDir = context.getExternalFilesDir(null) ?: return null
        val file = File(externalDir, modelOption.fileName)
        return if (file.exists() && file.length() >= getExpectedMinSize(modelOption)) file else null
    }

    fun getDownloadedModelSizeLabel(context: Context, modelOption: ModelOption): String? {
        val file = getLocalModelFile(context, modelOption) ?: return null
        val gb = file.length() / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) "%.2f GB".format(gb) else "${file.length() / (1024 * 1024)} MB"
    }

    fun getPartialModelFile(context: Context, modelOption: ModelOption = selectedModel): File? {
        val externalDir = context.getExternalFilesDir(null) ?: return null
        val targetName = currentDownloadingFileName.ifBlank { modelOption.fileName }
        val partFile = File(externalDir, "$targetName.part")
        if (partFile.exists() && partFile.length() > 0 && !isModelLoaded) {
            return partFile
        }
        val legacyFile = File(externalDir, targetName)
        val expected = getExpectedMinSize(modelOption)
        return if (legacyFile.exists() && legacyFile.length() in 1 until expected && !isModelLoaded) {
            legacyFile
        } else {
            null
        }
    }

    fun deleteDownloadedModel(context: Context, modelOption: ModelOption): Boolean {
        val externalDir = context.getExternalFilesDir(null) ?: return false
        val pool = poolInstance
        if (pool != null && pool.getSlotBinding(modelOption.role)?.modelId == modelOption.id) {
            repositoryScope.launch {
                pool.unload(modelOption.role)
                pool.clearSlot(modelOption.role)
                scanAndBindLocalModels(context, pool)
            }
        }
        val finalFile = File(externalDir, modelOption.fileName)
        val partFile = File(externalDir, "${modelOption.fileName}.part")
        var deleted = false
        if (finalFile.exists()) deleted = finalFile.delete() || deleted
        if (partFile.exists()) deleted = partFile.delete() || deleted
        return deleted
    }

    fun switchModel(
        context: Context,
        modelOption: ModelOption,
        scope: CoroutineScope = repositoryScope,
        onNeedsDownload: () -> Unit
    ) {
        if (modelOption.role == ModelRole.CHAT) {
            selectedChatModel = modelOption
            selectedModel = modelOption
        } else {
            selectedDocumentModel = modelOption
        }
        savePreferences(context)
        val file = getLocalModelFile(context, modelOption)
        if (file != null) {
            loadModel(context, Uri.fromFile(file), scope, modelOption.role)
        } else {
            onNeedsDownload()
        }
    }

    fun downloadModel(
        context: Context,
        modelOption: ModelOption,
        onProgress: (Float) -> Unit = {},
        onComplete: (Uri) -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val externalDir = context.getExternalFilesDir(null)
        if (externalDir == null) {
            onError("Almacenamiento externo no disponible")
            return
        }

        val localFile = File(externalDir, modelOption.fileName)
        if (localFile.exists() &&
            localFile.length() >= getExpectedMinSize(modelOption) &&
            ModelHeaderValidator.isValidModelHeader(localFile, modelOption.fileName)
        ) {
            onProgress(1f)
            onComplete(Uri.fromFile(localFile))
            loadModel(context, Uri.fromFile(localFile), repositoryScope, modelOption.role)
            return
        }

        ModelDownloadService.startDownload(
            context = context,
            url = modelOption.downloadUrl,
            fileName = modelOption.fileName,
            modelName = modelOption.name,
            modelId = modelOption.id,
            role = modelOption.role,
            minBytes = modelOption.minBytes,
            sha256 = modelOption.sha256
        )
    }

    fun pauseDownload(context: Context) {
        ModelDownloadService.pauseDownload(context)
        savePreferences(context)
    }

    fun resumeDownload(context: Context) {
        val modelToDownload = AVAILABLE_MODELS.find { it.fileName == currentDownloadingFileName } ?: selectedModel
        savePreferences(context)
        val url = currentDownloadingUrl.ifBlank { modelToDownload.downloadUrl }
        val fileName = currentDownloadingFileName.ifBlank { modelToDownload.fileName }
        val modelName = currentDownloadingModelName.ifBlank { modelToDownload.name }
        ModelDownloadService.startDownload(
            context = context,
            url = url,
            fileName = fileName,
            modelName = modelName,
            modelId = modelToDownload.id,
            role = modelToDownload.role,
            minBytes = modelToDownload.minBytes,
            sha256 = modelToDownload.sha256
        )
    }

    fun cancelDownload(context: Context? = null) {
        context?.let { ctx ->
            ModelDownloadService.cancelDownload(ctx)
        }
    }

    fun startAutoDownloadIfNeeded(context: Context, scope: CoroutineScope = repositoryScope) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val pool = ensurePoolInitialized(appCtx)
        scanAndBindLocalModels(appCtx, pool)

        val boundChat = pool.getSlotBinding(ModelRole.CHAT)
        if (boundChat != null) {
            if (!isAnyLocalEngineLoaded()) {
                Log.i(TAG, "Slot Chat local detectado: ${boundChat.modelName}. Precargando...")
                scope.launch(Dispatchers.IO) {
                    val ok = pool.preload(ModelRole.CHAT)
                    syncUiFromPoolOnMain(pool, ok)
                }
            }
            return
        }

        val boundDoc = pool.getSlotBinding(ModelRole.DOCUMENT)
        if (boundDoc != null) {
            if (!isAnyLocalEngineLoaded()) {
                scope.launch(Dispatchers.IO) {
                    val ok = pool.preload(ModelRole.DOCUMENT)
                    syncUiFromPoolOnMain(pool, ok)
                }
            }
            return
        }

        if (isDownloadingModel || isDownloadPaused) return

        // Do not aggressively auto-download gigabytes silently if user hasn't picked a slot,
        // or download recommended Chat model to get started quickly.
        val recommendedChat = getRecommendedChatModel()
        Log.i(TAG, "Iniciando descarga de modelo Chat recomendado: ${recommendedChat.name}")
        downloadModel(appCtx, recommendedChat)
    }

    fun onDownloadedModelReady(
        context: Context,
        targetFile: File,
        role: ModelRole = ModelRole.CHAT
    ) {
        val appCtx = context.applicationContext
        val pool = ensurePoolInitialized(appCtx)
        scanAndBindLocalModels(appCtx, pool)

        // Immediately load Chat slot once downloaded; if Document slot finished while Chat is idle, bind it ready for hot-swap
        if (role == ModelRole.CHAT || !isAnyLocalEngineLoaded()) {
            Log.i(TAG, "Modelo descargado (${role.name}): ${targetFile.name}. Cargando...")
            loadModel(appCtx, Uri.fromFile(targetFile), repositoryScope, role)
        } else {
            Log.i(TAG, "Slot ${role.name} descargado y vinculado para hot-swap: ${targetFile.name}")
        }
    }
}
