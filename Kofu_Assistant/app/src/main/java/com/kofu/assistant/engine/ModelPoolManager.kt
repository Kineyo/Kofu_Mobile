package com.kofu.assistant.engine

import android.util.Log
import com.kofu.assistant.repository.TurnMessage
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.MemorySnapshot
import com.kofu.assistant.service.ThermalState
import com.kofu.assistant.service.TrimAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

data class SlotModelBinding(
    val role: ModelRole,
    val modelId: String,
    val modelName: String,
    val filePath: String,
    val isLoraAdapter: Boolean = false,
    val baseModelPath: String? = null,
    val isLiteRt: Boolean = false
)

sealed class PoolState {
    data object Empty : PoolState()
    data class Loading(val role: ModelRole, val modelName: String) : PoolState()
    data class Ready(
        val role: ModelRole,
        val modelName: String,
        val backend: EngineBackendType,
        val strategy: SwapStrategy
    ) : PoolState()
    data class Generating(
        val role: ModelRole,
        val modelName: String,
        val backend: EngineBackendType
    ) : PoolState()
    data class Swapping(
        val from: ModelRole?,
        val to: ModelRole,
        val targetModelName: String,
        val strategy: SwapStrategy
    ) : PoolState()
    data class Cooldown(
        val role: ModelRole,
        val modelName: String,
        val remainingMs: Long
    ) : PoolState()
    data class Error(
        val reason: String,
        val failedRole: ModelRole? = null
    ) : PoolState()
}

data class HandoffContext(
    val chatBriefing: String = "",
    val documentSummary: String = "",
    val documentTitle: String = "",
    val documentFormat: String = "",
    val documentSections: List<String> = emptyList(),
    val ragSources: List<String> = emptyList()
)

data class HotSwapBenchmarkResult(
    val strategyUsed: SwapStrategy,
    val chatToDocMs: Long,
    val docToChatMs: Long,
    val cyclesCompleted: Int,
    val rssBeforeMb: Long,
    val rssAfterMb: Long,
    val success: Boolean,
    val notes: String = ""
)

/**
 * Serialized dual-slot Hot-Swap Model Pool Manager (PLAN Section 4).
 *
 * Manages ModelRole.CHAT (Slot 0: Gemma IT) and ModelRole.DOCUMENT (Slot 1: Gemma Nori-Muda or LoRA)
 * across LiteRtLmEngine and LlamaCppEngine with:
 * - Strict serialization via [Mutex] + `Dispatchers.IO.limitedParallelism(1)`
 * - Cooperative cancellation of any pending previous `acquire()` before touching OpenCL/JNI
 * - 4 hot-swap strategies: LORA_HOT_SWAP, SEQUENTIAL_SWAP, DUAL_RESIDENT_CPU, SINGLE_MODEL_FALLBACK
 * - Configurable anti-thrashing SwapCooldown (30 / 60 / 120 s)
 * - Context handoff helpers between CHAT and DOCUMENT
 * - Clean StateFlows for UI & NoriInferenceService + benchmarkHotSwap()
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelPoolManager(
    private val liteRtEngine: NoriInferenceEngine,
    private val llamaEngine: NoriInferenceEngine,
    private val memorySampler: () -> MemorySnapshot = { MemoryGuard.sample() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val poolDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
) {
    companion object {
        private const val TAG = "ModelPool"
        const val DEFAULT_COOLDOWN_SECONDS = 60
        const val MIN_COOLDOWN_SECONDS = 30
        const val MAX_COOLDOWN_SECONDS = 120
    }

    private val poolMutex = Mutex()
    private val activeAcquireJob = AtomicReference<Job?>(null)

    private val slotBindings = LinkedHashMap<ModelRole, SlotModelBinding>()

    @Volatile
    private var activeRole: ModelRole? = null

    @Volatile
    private var activeEngine: NoriInferenceEngine? = null

    @Volatile
    private var activeModelId: String? = null

    @Volatile
    private var loadedLoraAdapterPath: String? = null

    @Volatile
    private var loadedBaseChatModelId: String? = null

    @Volatile
    private var lastDocumentFinishedMs: Long = 0L

    @Volatile
    private var dualResidentAllowed: Boolean = true

    @Volatile
    private var currentThermalState: ThermalState = ThermalState.COOL

    @Volatile
    private var degradedContextLength: Int? = null

    private val _poolState = MutableStateFlow<PoolState>(PoolState.Empty)
    val poolState: StateFlow<PoolState> = _poolState.asStateFlow()

    private val _requestedPolicy = MutableStateFlow(SwapStrategy.AUTO)
    val requestedPolicy: StateFlow<SwapStrategy> = _requestedPolicy.asStateFlow()

    private val _effectiveStrategy = MutableStateFlow(SwapStrategy.SINGLE_MODEL_FALLBACK)
    val effectiveStrategy: StateFlow<SwapStrategy> = _effectiveStrategy.asStateFlow()

    private val _swapCooldownSeconds = MutableStateFlow(DEFAULT_COOLDOWN_SECONDS)
    val swapCooldownSeconds: StateFlow<Int> = _swapCooldownSeconds.asStateFlow()

    private val _lastTelemetry = MutableStateFlow(EngineTelemetry())
    val lastTelemetry: StateFlow<EngineTelemetry> = _lastTelemetry.asStateFlow()

    private val _handoffContext = MutableStateFlow(HandoffContext())
    val handoffContext: StateFlow<HandoffContext> = _handoffContext.asStateFlow()

    private val _bindingsFlow = MutableStateFlow<Map<ModelRole, SlotModelBinding>>(emptyMap())
    val bindingsFlow: StateFlow<Map<ModelRole, SlotModelBinding>> = _bindingsFlow.asStateFlow()

    val currentRole: ModelRole?
        get() = activeRole

    val isGenerating: Boolean
        get() = _poolState.value is PoolState.Generating

    fun configureSlot(binding: SlotModelBinding) {
        synchronized(slotBindings) {
            slotBindings[binding.role] = binding
            _bindingsFlow.value = slotBindings.toMap()
        }
        recomputeEffectiveStrategy()
    }

    fun clearSlot(role: ModelRole) {
        synchronized(slotBindings) {
            slotBindings.remove(role)
            _bindingsFlow.value = slotBindings.toMap()
        }
        recomputeEffectiveStrategy()
    }

    fun getSlotBinding(role: ModelRole): SlotModelBinding? = synchronized(slotBindings) {
        slotBindings[role]
    }

    fun setPolicy(strategy: SwapStrategy) {
        _requestedPolicy.value = strategy
        recomputeEffectiveStrategy()
    }

    fun setSwapCooldownSeconds(seconds: Int) {
        _swapCooldownSeconds.value = seconds.coerceIn(MIN_COOLDOWN_SECONDS, MAX_COOLDOWN_SECONDS)
    }

    fun setDegradedContextLength(nCtx: Int?) {
        degradedContextLength = nCtx
    }

    fun getSingleModelFallbackNotice(): String? {
        val chat = getSlotBinding(ModelRole.CHAT)
        val doc = getSlotBinding(ModelRole.DOCUMENT)
        return when {
            chat != null && doc == null -> "Descarga Nori-Muda para generación APA 7 estricta"
            chat == null && doc != null -> "Descarga Gemma IT para conversación fluida"
            else -> null
        }
    }

    fun resolveEffectiveStrategy(
        requested: SwapStrategy = _requestedPolicy.value,
        memAvailableMb: Long = memorySampler().memAvailableMb
    ): SwapStrategy {
        val chat = getSlotBinding(ModelRole.CHAT)
        val doc = getSlotBinding(ModelRole.DOCUMENT)

        if (chat == null || doc == null) {
            return SwapStrategy.SINGLE_MODEL_FALLBACK
        }
        if (chat.modelId == doc.modelId && !doc.isLoraAdapter) {
            return SwapStrategy.SINGLE_MODEL_FALLBACK
        }

        val canUseLora = doc.isLoraAdapter && !chat.isLiteRt && llamaEngine.supportsLoraHotSwap
        val anyLiteRt = chat.isLiteRt || doc.isLiteRt
        val canUseDualCpu = !anyLiteRt &&
            !doc.isLoraAdapter &&
            dualResidentAllowed &&
            llamaEngine.supportsDualResident &&
            memAvailableMb >= MemoryGuard.DUAL_RESIDENT_MIN_AVAIL_MB

        return when (requested) {
            SwapStrategy.SINGLE_MODEL_FALLBACK -> SwapStrategy.SINGLE_MODEL_FALLBACK
            SwapStrategy.LORA_HOT_SWAP -> if (canUseLora) SwapStrategy.LORA_HOT_SWAP else SwapStrategy.SEQUENTIAL_SWAP
            SwapStrategy.DUAL_RESIDENT_CPU -> if (canUseDualCpu) SwapStrategy.DUAL_RESIDENT_CPU else SwapStrategy.SEQUENTIAL_SWAP
            SwapStrategy.SEQUENTIAL_SWAP -> SwapStrategy.SEQUENTIAL_SWAP
            SwapStrategy.AUTO -> when {
                canUseLora -> SwapStrategy.LORA_HOT_SWAP
                anyLiteRt -> SwapStrategy.SEQUENTIAL_SWAP
                canUseDualCpu -> SwapStrategy.DUAL_RESIDENT_CPU
                else -> SwapStrategy.SEQUENTIAL_SWAP
            }
        }
    }

    private fun recomputeEffectiveStrategy(): SwapStrategy {
        val resolved = resolveEffectiveStrategy()
        _effectiveStrategy.value = resolved
        return resolved
    }

    /**
     * Returns true when Slot DOCUMENT was recently used and is still inside the configured
     * SwapCooldown anti-thrashing window.
     */
    fun isWithinDocumentCooldown(): Boolean {
        if (activeRole != ModelRole.DOCUMENT || lastDocumentFinishedMs <= 0L) return false
        val elapsed = clockMs() - lastDocumentFinishedMs
        return elapsed in 0 until (_swapCooldownSeconds.value * 1000L)
    }

    fun remainingCooldownMs(): Long {
        if (activeRole != ModelRole.DOCUMENT || lastDocumentFinishedMs <= 0L) return 0L
        val window = _swapCooldownSeconds.value * 1000L
        return (window - (clockMs() - lastDocumentFinishedMs)).coerceAtLeast(0L)
    }

    /**
     * Called when a document generation/patch finishes. Keeps DOCUMENT loaded for SwapCooldown
     * instead of thrashing back to CHAT immediately.
     */
    fun markDocumentTurnCompleted() {
        lastDocumentFinishedMs = clockMs()
        val binding = resolveTargetBinding(ModelRole.DOCUMENT)
        if (activeRole == ModelRole.DOCUMENT && binding != null) {
            _poolState.value = PoolState.Cooldown(
                role = ModelRole.DOCUMENT,
                modelName = binding.modelName,
                remainingMs = _swapCooldownSeconds.value * 1000L
            )
        }
    }

    /**
     * Acquires an engine ready for [role].
     *
     * - Serialized via [poolDispatcher] + [poolMutex].
     * - Cooperatively cancels any previous in-flight `acquire()` before waiting on [poolMutex].
     * - If [forceSwap] is false and requesting CHAT while DOCUMENT is within SwapCooldown
     *   (and not under memory pressure), keeps DOCUMENT resident to prevent thrashing.
     */
    suspend fun acquire(
        role: ModelRole,
        forceSwap: Boolean = true
    ): Result<NoriInferenceEngine> {
        val myJob = currentCoroutineContext()[Job]
        val previousJob = activeAcquireJob.getAndSet(myJob)
        if (previousJob != null && previousJob !== myJob && previousJob.isActive) {
            previousJob.cancel(CancellationException("Superseded by newer acquire($role)"))
        }

        return withContext(poolDispatcher) {
            poolMutex.withLock {
                try {
                    // Anti-thrashing guard for non-forced background return to CHAT
                    if (!forceSwap && role == ModelRole.CHAT && isWithinDocumentCooldown()) {
                        val memSnap = memorySampler()
                        if (memSnap.pressure == com.kofu.assistant.service.MemoryPressure.NORMAL) {
                            val existing = activeEngine
                            if (existing != null && existing.isLoaded) {
                                return@withLock Result.success(existing)
                            }
                        }
                    }

                    val targetBinding = resolveTargetBinding(role)
                        ?: run {
                            val msg = "No hay ningún modelo descargado para ${role.displayLabel}"
                            _poolState.value = PoolState.Error(msg, role)
                            return@withLock Result.failure(IllegalStateException(msg))
                        }

                    val memSnap = memorySampler()
                    val strategy = resolveEffectiveStrategy(_requestedPolicy.value, memSnap.memAvailableMb)
                    _effectiveStrategy.value = strategy

                    val resolvedRole = targetBinding.role
                    val targetEngine = selectEngineFor(targetBinding)

                    // Fast path: already loaded and active with exact same role & model
                    if (activeRole == resolvedRole &&
                        activeEngine === targetEngine &&
                        activeModelId == targetBinding.modelId &&
                        targetEngine.isLoaded
                    ) {
                        _poolState.value = PoolState.Ready(
                            role = resolvedRole,
                            modelName = targetBinding.modelName,
                            backend = targetEngine.backendType,
                            strategy = strategy
                        )
                        return@withLock Result.success(targetEngine)
                    }

                    val prevRole = activeRole
                    if (prevRole != null) {
                        _poolState.value = PoolState.Swapping(
                            from = prevRole,
                            to = resolvedRole,
                            targetModelName = targetBinding.modelName,
                            strategy = strategy
                        )
                    } else {
                        _poolState.value = PoolState.Loading(resolvedRole, targetBinding.modelName)
                    }

                    val t0 = clockMs()
                    val ok = executeSwapLocked(
                        targetBinding = targetBinding,
                        targetEngine = targetEngine,
                        strategy = strategy,
                        memSnap = memSnap
                    )
                    val swapElapsedMs = (clockMs() - t0).coerceAtLeast(0L)

                    if (!ok) {
                        val msg = "Fallo al cargar ${targetBinding.modelName} ($strategy)"
                        _poolState.value = PoolState.Error(msg, resolvedRole)
                        return@withLock Result.failure(IllegalStateException(msg))
                    }

                    activeRole = resolvedRole
                    activeEngine = targetEngine
                    activeModelId = targetBinding.modelId
                    targetEngine.setThermalProfile(currentThermalState)

                    val telemetry = targetEngine.getTelemetry().copy(swapMs = swapElapsedMs)
                    _lastTelemetry.value = telemetry
                    _poolState.value = PoolState.Ready(
                        role = resolvedRole,
                        modelName = targetBinding.modelName,
                        backend = targetEngine.backendType,
                        strategy = strategy
                    )
                    Result.success(targetEngine)
                } finally {
                    activeAcquireJob.compareAndSet(myJob, null)
                }
            }
        }
    }

    private suspend fun executeSwapLocked(
        targetBinding: SlotModelBinding,
        targetEngine: NoriInferenceEngine,
        strategy: SwapStrategy,
        memSnap: MemorySnapshot
    ): Boolean {
        val effectiveCtx = degradedContextLength ?: memSnap.recommendedContextLength

        // Strategy 1: LORA_HOT_SWAP (<50 ms) on shared llama.cpp base model
        if (strategy == SwapStrategy.LORA_HOT_SWAP && targetEngine === llamaEngine) {
            if (activeEngine === liteRtEngine && liteRtEngine.isLoaded) {
                liteRtEngine.unload()
            }
            val chatBinding = getSlotBinding(ModelRole.CHAT)
            val docBinding = getSlotBinding(ModelRole.DOCUMENT)
            if (chatBinding != null && docBinding != null && docBinding.isLoraAdapter) {
                // Ensure the expected base chat model is loaded before attaching/scaling LoRA
                val needsBaseLoad = !llamaEngine.isLoaded ||
                    (loadedBaseChatModelId != null && loadedBaseChatModelId != chatBinding.modelId)
                if (needsBaseLoad) {
                    loadedLoraAdapterPath = null
                    val baseOk = llamaEngine.load(
                        ModelLoadRequest(
                            modelId = chatBinding.modelId,
                            modelName = chatBinding.modelName,
                            filePath = chatBinding.filePath,
                            role = ModelRole.CHAT,
                            contextLength = effectiveCtx,
                            sectionMode = false
                        )
                    )
                    if (!baseOk) return false
                    loadedBaseChatModelId = chatBinding.modelId
                } else if (loadedBaseChatModelId == null) {
                    loadedBaseChatModelId = chatBinding.modelId
                }

                // Always ensure the current LoRA adapter is attached even when base was already loaded
                if (loadedLoraAdapterPath != docBinding.filePath) {
                    val adapterOk = llamaEngine.loadLoraAdapter(ModelRole.CHAT, docBinding.filePath)
                    if (!adapterOk) return false
                    loadedLoraAdapterPath = docBinding.filePath
                }

                val scale = if (targetBinding.role == ModelRole.DOCUMENT) 1.0f else 0.0f
                val scaled = llamaEngine.setLoraScale(ModelRole.CHAT, scale)
                if (scaled) return true
            }
        }

        // Strategy 3: DUAL_RESIDENT_CPU (2 mmap llama_model* slots, 1 active llama_context*)
        if (strategy == SwapStrategy.DUAL_RESIDENT_CPU && targetEngine === llamaEngine) {
            if (activeEngine === liteRtEngine && liteRtEngine.isLoaded) {
                liteRtEngine.unload()
            }
            val llama = llamaEngine as? LlamaCppEngine
            if (llama != null && llama.isSlotLoaded(targetBinding.role)) {
                val activated = llama.activateExistingSlot(
                    role = targetBinding.role,
                    modelId = targetBinding.modelId,
                    modelName = targetBinding.modelName
                )
                if (activated) return true
            }
            return targetEngine.load(
                ModelLoadRequest(
                    modelId = targetBinding.modelId,
                    modelName = targetBinding.modelName,
                    filePath = targetBinding.filePath,
                    role = targetBinding.role,
                    contextLength = effectiveCtx,
                    preferGpu = false,
                    sectionMode = targetBinding.role == ModelRole.DOCUMENT
                )
            )
        }

        // Strategy 2 & 4: SEQUENTIAL_SWAP / SINGLE_MODEL_FALLBACK
        // CRITICAL: Strictly close previous engine BEFORE opening next (mandatory for LiteRT GPU!)
        val prevEngine = activeEngine
        if (prevEngine != null && prevEngine.isLoaded) {
            if (prevEngine !== targetEngine || targetBinding.isLiteRt || strategy == SwapStrategy.SEQUENTIAL_SWAP) {
                prevEngine.unload()
                if (prevEngine === llamaEngine) {
                    loadedLoraAdapterPath = null
                    loadedBaseChatModelId = null
                }
            }
        }

        val chatBasePath = getSlotBinding(ModelRole.CHAT)?.filePath
        return targetEngine.load(
            ModelLoadRequest(
                modelId = targetBinding.modelId,
                modelName = targetBinding.modelName,
                filePath = targetBinding.filePath,
                role = targetBinding.role,
                isLoraAdapter = targetBinding.isLoraAdapter,
                baseModelPath = targetBinding.baseModelPath ?: chatBasePath,
                loraScale = if (targetBinding.isLoraAdapter) 1.0f else 0.0f,
                contextLength = effectiveCtx,
                preferGpu = targetBinding.isLiteRt,
                sectionMode = targetBinding.role == ModelRole.DOCUMENT
            )
        )
    }

    suspend fun preload(role: ModelRole): Boolean {
        return acquire(role, forceSwap = true).isSuccess
    }

    suspend fun unload(role: ModelRole? = null) {
        withContext(poolDispatcher) {
            poolMutex.withLock {
                if (role == null) {
                    runCatching { liteRtEngine.unload() }
                    runCatching { llamaEngine.unload() }
                    activeRole = null
                    activeEngine = null
                    activeModelId = null
                    loadedLoraAdapterPath = null
                    loadedBaseChatModelId = null
                    _poolState.value = PoolState.Empty
                } else if (activeRole == role) {
                    runCatching { activeEngine?.unload(role) }
                    activeRole = null
                    activeEngine = null
                    activeModelId = null
                    if (role == ModelRole.CHAT) {
                        loadedLoraAdapterPath = null
                        loadedBaseChatModelId = null
                    }
                    _poolState.value = PoolState.Empty
                } else {
                    runCatching { llamaEngine.unload(role) }
                    if (role == ModelRole.CHAT) {
                        loadedLoraAdapterPath = null
                        loadedBaseChatModelId = null
                    }
                }
            }
        }
    }

    /**
     * Acquires [role] and streams tokens while publishing Generating -> Ready/Cooldown transitions
     * and separated telemetry.
     */
    fun generateStream(
        role: ModelRole,
        request: GenerationRequest
    ): Flow<String> = flow {
        val engineResult = acquire(role, forceSwap = true)
        val engine = engineResult.getOrElse { err ->
            emit("Error [ModelPool]: ${err.message ?: "No se pudo cargar el modelo"}")
            return@flow
        }

        val effectiveRole = activeRole ?: role
        val modelName = getSlotBinding(effectiveRole)?.modelName ?: engine.getTelemetry().activeModelName
        val strategy = _effectiveStrategy.value

        _poolState.value = PoolState.Generating(
            role = effectiveRole,
            modelName = modelName,
            backend = engine.backendType
        )

        try {
            engine.generateStream(request).collect { token ->
                emit(token)
            }
        } finally {
            val prevSwapMs = _lastTelemetry.value.swapMs
            val updated = engine.getTelemetry()
            _lastTelemetry.value = if (updated.swapMs == 0L) updated.copy(swapMs = prevSwapMs) else updated
            if (effectiveRole == ModelRole.DOCUMENT) {
                markDocumentTurnCompleted()
            } else {
                _poolState.value = PoolState.Ready(
                    role = effectiveRole,
                    modelName = modelName,
                    backend = engine.backendType,
                    strategy = strategy
                )
            }
        }
    }

    fun stopGeneration() {
        activeEngine?.stop()
    }

    fun onThermalStateChanged(state: ThermalState) {
        currentThermalState = state
        activeEngine?.setThermalProfile(state)
        if (state == ThermalState.CRITICAL_COOLDOWN) {
            activeEngine?.pauseConversationForCooldown()
        }
    }

    fun onTrimMemory(level: Int) {
        val action = MemoryGuard.classifyTrimMemory(level, isGenerating = isGenerating)
        when (action) {
            TrimAction.IGNORE_UI_CACHE_ONLY -> {
                // Never cancel generation or clear KV cache on UI_HIDDEN (20)
            }
            TrimAction.REDUCE_PREFILL_BATCH -> {
                activeEngine?.trimMemory(level)
            }
            TrimAction.TRIM_KV_AT_SECTION_BOUNDARY_AND_DISABLE_DUAL -> {
                dualResidentAllowed = false
                recomputeEffectiveStrategy()
                activeEngine?.trimMemory(level)
            }
            TrimAction.RELEASE_IDLE_MODELS -> {
                dualResidentAllowed = false
                recomputeEffectiveStrategy()
                if (!isGenerating) {
                    activeEngine?.trimMemory(level)
                }
            }
        }
    }

    /**
     * Context preservation helper: builds a compact briefing from the last [maxTurns] chat turns
     * when handing off from CHAT -> DOCUMENT.
     */
    fun buildChatBriefing(recentTurns: List<TurnMessage>, maxTurns: Int = 4): String {
        val briefing = recentTurns
            .filter { it.content.isNotBlank() && it.role != "system" }
            .takeLast(maxTurns)
            .joinToString("\n") { turn ->
                val tag = if (turn.role.equals("user", ignoreCase = true)) "Usuario" else "Asistente"
                "$tag: ${turn.content.trim().take(280)}"
            }
        _handoffContext.value = _handoffContext.value.copy(chatBriefing = briefing)
        return briefing
    }

    /**
     * Context preservation helper: records a compact document summary when returning
     * from DOCUMENT -> CHAT so Gemma IT knows what was generated.
     */
    fun recordDocumentSummary(
        title: String,
        format: String,
        sections: List<String>,
        ragSources: List<String> = emptyList()
    ): String {
        val summary = buildString {
            append("Documento generado: \"").append(title).append("\" (").append(format.uppercase()).append("). ")
            if (sections.isNotEmpty()) {
                append("Secciones (").append(sections.size).append("): ")
                append(sections.take(8).joinToString(", "))
                if (sections.size > 8) append(", ...")
                append(". ")
            }
            if (ragSources.isNotEmpty()) {
                append("Fuentes RAG: ").append(ragSources.take(5).joinToString("; ")).append('.')
            }
        }.trim()

        _handoffContext.value = _handoffContext.value.copy(
            documentSummary = summary,
            documentTitle = title,
            documentFormat = format,
            documentSections = sections,
            ragSources = ragSources
        )
        return summary
    }

    /**
     * Runs [cycles] back-and-forth CHAT -> DOCUMENT -> CHAT swaps and measures swap latency
     * and RSS delta.
     */
    suspend fun benchmarkHotSwap(cycles: Int = 1): HotSwapBenchmarkResult {
        val safeCycles = cycles.coerceIn(1, 10)
        val memBefore = memorySampler()
        var totalChatToDocMs = 0L
        var totalDocToChatMs = 0L
        var completed = 0
        val strategy = resolveEffectiveStrategy(_requestedPolicy.value, memBefore.memAvailableMb)

        if (getSlotBinding(ModelRole.CHAT) == null || getSlotBinding(ModelRole.DOCUMENT) == null) {
            return HotSwapBenchmarkResult(
                strategyUsed = SwapStrategy.SINGLE_MODEL_FALLBACK,
                chatToDocMs = 0L,
                docToChatMs = 0L,
                cyclesCompleted = 0,
                rssBeforeMb = memBefore.rssAnonMb,
                rssAfterMb = memBefore.rssAnonMb,
                success = false,
                notes = "Se requieren ambos slots (Chat y Documentos) configurados para medir hot-swap."
            )
        }

        // Warm start on CHAT
        val initRes = acquire(ModelRole.CHAT, forceSwap = true)
        if (initRes.isFailure) {
            return HotSwapBenchmarkResult(
                strategyUsed = strategy,
                chatToDocMs = 0L,
                docToChatMs = 0L,
                cyclesCompleted = 0,
                rssBeforeMb = memBefore.rssAnonMb,
                rssAfterMb = memorySampler().rssAnonMb,
                success = false,
                notes = initRes.exceptionOrNull()?.message ?: "Error cargando Slot Chat"
            )
        }

        for (i in 0 until safeCycles) {
            val t1 = clockMs()
            val docRes = acquire(ModelRole.DOCUMENT, forceSwap = true)
            if (docRes.isFailure) {
                return HotSwapBenchmarkResult(
                    strategyUsed = strategy,
                    chatToDocMs = if (completed > 0) totalChatToDocMs / completed else 0L,
                    docToChatMs = if (completed > 0) totalDocToChatMs / completed else 0L,
                    cyclesCompleted = completed,
                    rssBeforeMb = memBefore.rssAnonMb,
                    rssAfterMb = memorySampler().rssAnonMb,
                    success = false,
                    notes = "Fallo en ciclo ${i + 1} (CHAT->DOC): ${docRes.exceptionOrNull()?.message}"
                )
            }
            totalChatToDocMs += (clockMs() - t1).coerceAtLeast(0L)

            val t2 = clockMs()
            val chatRes = acquire(ModelRole.CHAT, forceSwap = true)
            if (chatRes.isFailure) {
                return HotSwapBenchmarkResult(
                    strategyUsed = strategy,
                    chatToDocMs = totalChatToDocMs / (i + 1),
                    docToChatMs = if (completed > 0) totalDocToChatMs / completed else 0L,
                    cyclesCompleted = completed,
                    rssBeforeMb = memBefore.rssAnonMb,
                    rssAfterMb = memorySampler().rssAnonMb,
                    success = false,
                    notes = "Fallo en ciclo ${i + 1} (DOC->CHAT): ${chatRes.exceptionOrNull()?.message}"
                )
            }
            totalDocToChatMs += (clockMs() - t2).coerceAtLeast(0L)
            completed++
        }

        val memAfter = memorySampler()
        return HotSwapBenchmarkResult(
            strategyUsed = _effectiveStrategy.value,
            chatToDocMs = totalChatToDocMs / completed,
            docToChatMs = totalDocToChatMs / completed,
            cyclesCompleted = completed,
            rssBeforeMb = memBefore.rssAnonMb,
            rssAfterMb = memAfter.rssAnonMb,
            success = true,
            notes = "OK ($completed ciclo(s) completados)"
        )
    }

    fun clearShaderCache(): Boolean {
        return liteRtEngine.clearShaderCache()
    }

    private fun resolveTargetBinding(requestedRole: ModelRole): SlotModelBinding? {
        synchronized(slotBindings) {
            slotBindings[requestedRole]?.let { return it }
            // Single-model fallback: return whichever slot is available
            val other = if (requestedRole == ModelRole.CHAT) ModelRole.DOCUMENT else ModelRole.CHAT
            return slotBindings[other]
        }
    }

    private fun selectEngineFor(binding: SlotModelBinding): NoriInferenceEngine {
        return if (binding.isLiteRt && liteRtEngine.isSupported) {
            liteRtEngine
        } else {
            llamaEngine
        }
    }
}
