package com.kofu.assistant.engine

import android.util.Log
import com.kofu.assistant.repository.KofuNativeEngine
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.ThermalState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * llama.cpp inference engine wrapping [KofuNativeEngine] JNI bridge.
 * Supports:
 * - Multi-slot mmap models (SLOT_CHAT = 0, SLOT_DOCUMENT = 1; strictly 1 active llama_context*)
 * - <50 ms LoRA hot-swap via nativeLoadLoraAdapter / nativeSetLoraScale
 * - UTF-8 safe ByteArray token streaming (JNI calls NativeStreamCallback.onTokenBytes)
 * - Optional GBNF grammar constrained decoding and configurable SWA mode
 * - Thermal profile control (0..3) and trimMemory level forwarding
 */
class LlamaCppEngine : NoriInferenceEngine {

    companion object {
        private const val TAG = "LlamaCppEngine"
    }

    @Volatile
    private var activeRole: ModelRole = ModelRole.CHAT

    @Volatile
    private var currentModelId: String? = null

    @Volatile
    private var currentModelName: String = ""

    @Volatile
    private var sectionModeEnabled: Boolean = false

    @Volatile
    private var loraActiveOnChatSlot: Boolean = false

    @Volatile
    private var loadedLoraPath: String? = null

    @Volatile
    private var loadedModelIdsBySlot = mutableMapOf<Int, String>()

    @Volatile
    private var lastTelemetry: EngineTelemetry = EngineTelemetry()

    override val backendType: EngineBackendType
        get() = when {
            !isLoaded -> EngineBackendType.NONE
            loraActiveOnChatSlot -> EngineBackendType.LLAMA_LORA
            else -> EngineBackendType.LLAMA_CPP
        }

    override val isSupported: Boolean
        get() = KofuNativeEngine.isNativeReady()

    override val supportsLoraHotSwap: Boolean
        get() = KofuNativeEngine.isNativeReady()

    override val supportsDualResident: Boolean
        get() = KofuNativeEngine.isNativeReady()

    override val isLoaded: Boolean
        get() = KofuNativeEngine.isNativeReady() &&
            (KofuNativeEngine.nativeIsSlotLoaded(activeRole.slotId) || KofuNativeEngine.nativeIsModelLoaded())

    override val loadedModelId: String?
        get() = currentModelId

    override suspend fun load(request: ModelLoadRequest): Boolean = withContext(Dispatchers.IO) {
        if (!KofuNativeEngine.isNativeReady()) {
            Log.e(TAG, "libkofu_engine.so not loaded")
            return@withContext false
        }
        KofuNativeEngine.nativeInit()

        val swapStartMs = System.currentTimeMillis()
        sectionModeEnabled = request.sectionMode

        val ok = if (request.isLoraAdapter) {
            loadWithLora(request)
        } else {
            loadBaseSlot(request)
        }

        if (ok) {
            activeRole = if (request.isLoraAdapter) ModelRole.CHAT else request.role
            currentModelId = request.modelId
            currentModelName = request.modelName
            val swapMs = System.currentTimeMillis() - swapStartMs
            refreshTelemetry(overrideSwapMs = swapMs)
            Log.i(TAG, "Loaded ${request.modelName} (role=${request.role}, lora=${request.isLoraAdapter}) in ${swapMs}ms")
        }
        ok
    }

    private fun loadBaseSlot(request: ModelLoadRequest): Boolean {
        val file = File(request.filePath)
        if (!file.exists() || !file.canRead()) {
            Log.e(TAG, "GGUF model file missing or unreadable: ${request.filePath}")
            return false
        }
        val slotId = request.role.slotId
        val alreadyLoadedSame = KofuNativeEngine.nativeIsSlotLoaded(slotId) &&
            loadedModelIdsBySlot[slotId] == request.modelId

        val loaded = if (alreadyLoadedSame) {
            KofuNativeEngine.nativeActivateSlot(slotId)
        } else {
            val ok = KofuNativeEngine.nativeLoadModelSlot(slotId, file.absolutePath)
            if (ok) {
                loadedModelIdsBySlot[slotId] = request.modelId
                KofuNativeEngine.nativeActivateSlot(slotId)
            } else {
                false
            }
        }

        if (loaded && slotId == KofuNativeEngine.SLOT_CHAT && loadedLoraPath != null) {
            // Ensure LoRA is scaled down to 0 when activating pure Chat base model
            KofuNativeEngine.nativeSetLoraScale(KofuNativeEngine.SLOT_CHAT, 0f)
            loraActiveOnChatSlot = false
        }
        return loaded
    }

    private fun loadWithLora(request: ModelLoadRequest): Boolean {
        val adapterFile = File(request.filePath)
        if (!adapterFile.exists() || !adapterFile.canRead()) {
            Log.e(TAG, "LoRA GGUF missing or unreadable: ${request.filePath}")
            return false
        }
        val baseSlot = KofuNativeEngine.SLOT_CHAT
        if (!KofuNativeEngine.nativeIsSlotLoaded(baseSlot)) {
            val basePath = request.baseModelPath
            if (basePath.isNullOrBlank() || !File(basePath).exists()) {
                Log.e(TAG, "Base model path required for LoRA hot-swap is missing")
                return false
            }
            if (!KofuNativeEngine.nativeLoadModelSlot(baseSlot, basePath)) {
                return false
            }
        }
        if (!KofuNativeEngine.nativeActivateSlot(baseSlot)) {
            return false
        }
        if (loadedLoraPath != adapterFile.absolutePath) {
            if (!KofuNativeEngine.nativeLoadLoraAdapter(baseSlot, adapterFile.absolutePath)) {
                return false
            }
            loadedLoraPath = adapterFile.absolutePath
        }
        val scaleOk = KofuNativeEngine.nativeSetLoraScale(baseSlot, request.loraScale)
        loraActiveOnChatSlot = scaleOk && request.loraScale > 0f
        return scaleOk
    }

    suspend fun activateExistingSlot(role: ModelRole, modelId: String, modelName: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!KofuNativeEngine.isNativeReady()) return@withContext false
            val t0 = System.currentTimeMillis()
            val ok = KofuNativeEngine.nativeActivateSlot(role.slotId)
            if (ok) {
                activeRole = role
                currentModelId = modelId
                currentModelName = modelName
                if (role == ModelRole.CHAT && loadedLoraPath != null) {
                    KofuNativeEngine.nativeSetLoraScale(KofuNativeEngine.SLOT_CHAT, 0f)
                    loraActiveOnChatSlot = false
                }
                refreshTelemetry(overrideSwapMs = System.currentTimeMillis() - t0)
            }
            ok
        }

    fun isSlotLoaded(role: ModelRole): Boolean {
        return KofuNativeEngine.isNativeReady() && KofuNativeEngine.nativeIsSlotLoaded(role.slotId)
    }

    override suspend fun loadLoraAdapter(role: ModelRole, adapterPath: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!KofuNativeEngine.isNativeReady()) return@withContext false
            val ok = KofuNativeEngine.nativeLoadLoraAdapter(role.slotId, adapterPath)
            if (ok) loadedLoraPath = adapterPath
            ok
        }

    override suspend fun setLoraScale(role: ModelRole, scale: Float): Boolean =
        withContext(Dispatchers.IO) {
            if (!KofuNativeEngine.isNativeReady()) return@withContext false
            val t0 = System.currentTimeMillis()
            val ok = KofuNativeEngine.nativeSetLoraScale(role.slotId, scale)
            if (ok) {
                loraActiveOnChatSlot = scale > 0f
                refreshTelemetry(overrideSwapMs = System.currentTimeMillis() - t0)
            }
            ok
        }

    override suspend fun unload(role: ModelRole?) = withContext(Dispatchers.IO) {
        if (!KofuNativeEngine.isNativeReady()) return@withContext
        if (role == null) {
            KofuNativeEngine.nativeUnloadAll()
            loadedModelIdsBySlot.clear()
            loadedLoraPath = null
            loraActiveOnChatSlot = false
            currentModelId = null
            currentModelName = ""
        } else {
            KofuNativeEngine.nativeUnloadSlot(role.slotId)
            loadedModelIdsBySlot.remove(role.slotId)
            if (role == ModelRole.CHAT) {
                loadedLoraPath = null
                loraActiveOnChatSlot = false
            }
            if (activeRole == role) {
                currentModelId = null
                currentModelName = ""
            }
        }
    }

    override fun generateStream(request: GenerationRequest): Flow<String> = callbackFlow {
        if (!KofuNativeEngine.isNativeReady() || !isLoaded) {
            trySend("Error [Nori Engine]: No hay un modelo GGUF cargado en memoria local.")
            close()
            return@callbackFlow
        }

        val slotId = activeRole.slotId
        val swaFull = !sectionModeEnabled
        KofuNativeEngine.nativeSetGenerationConfigEx(
            slotId = slotId,
            temperature = request.temperature,
            topP = request.topP,
            repeatPenalty = request.repeatPenalty,
            maxTokens = request.maxTokens,
            systemPrompt = request.systemPrompt,
            gbnfGrammar = request.grammarGbnf ?: "",
            swaFull = swaFull
        )

        val effectiveHistory = if (request.history.isNotEmpty()) {
            request.history
        } else if (!request.prompt.isNullOrBlank()) {
            listOf(com.kofu.assistant.repository.TurnMessage("user", request.prompt))
        } else {
            emptyList()
        }

        val roles = effectiveHistory.map { it.role }.toTypedArray()
        val messages = effectiveHistory.map { it.content }.toTypedArray()

        val startMs = System.currentTimeMillis()
        var firstTokenMs = 0L
        var tokenCount = 0
        val stopSeqs = request.stopSequences.filter { it.isNotEmpty() }
        val accumulated = if (stopSeqs.isNotEmpty()) StringBuilder() else null
        var stopHit = false

        try {
            KofuNativeEngine.nativeGenerateStreamSlot(
                slotId = slotId,
                roles = roles,
                messages = messages,
                gbnfGrammar = request.grammarGbnf
            ) { token ->
                if (!coroutineContext.isActive || stopHit) return@nativeGenerateStreamSlot
                if (tokenCount == 0) {
                    firstTokenMs = System.currentTimeMillis() - startMs
                }
                tokenCount++
                if (accumulated != null) {
                    val prevLen = accumulated.length
                    accumulated.append(token)
                    val curText = accumulated.toString()
                    val matchedStop = stopSeqs.firstOrNull { curText.contains(it) }
                    if (matchedStop != null) {
                        stopHit = true
                        val cutIdx = curText.indexOf(matchedStop)
                        if (cutIdx > prevLen) {
                            trySend(curText.substring(prevLen, cutIdx))
                        }
                        KofuNativeEngine.nativeCancelGeneration()
                        return@nativeGenerateStreamSlot
                    }
                }
                trySend(token)
            }
        } finally {
            if (!coroutineContext.isActive) {
                KofuNativeEngine.nativeCancelGeneration()
            }
        }

        val totalMs = System.currentTimeMillis() - startMs
        refreshTelemetry(
            overrideTtftMs = firstTokenMs,
            overrideTokens = tokenCount,
            overrideDurationMs = totalMs
        )
        close()

        awaitClose {
            KofuNativeEngine.nativeCancelGeneration()
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    override fun stop() {
        if (KofuNativeEngine.isNativeReady()) {
            KofuNativeEngine.nativeCancelGeneration()
        }
    }

    override fun setThermalProfile(state: ThermalState) {
        if (KofuNativeEngine.isNativeReady()) {
            KofuNativeEngine.nativeSetThermalProfile(state.level)
        }
    }

    override fun trimMemory(level: Int) {
        if (KofuNativeEngine.isNativeReady()) {
            KofuNativeEngine.nativeTrimMemory(level)
        }
    }

    override fun getTelemetry(): EngineTelemetry = lastTelemetry

    private fun refreshTelemetry(
        overrideSwapMs: Long? = null,
        overrideTtftMs: Long? = null,
        overrideTokens: Int? = null,
        overrideDurationMs: Long? = null
    ) {
        val rawJson = if (KofuNativeEngine.isNativeReady()) KofuNativeEngine.nativeGetStatsJson() else ""
        val parsed = KofuNativeEngine.parseStatsJson(rawJson)
        val memSnap = MemoryGuard.sample()

        val swapMs = overrideSwapMs ?: parsed.swapMs.toLong()
        val ttftMs = if (parsed.ttftMs > 0.0) parsed.ttftMs.toLong() else (overrideTtftMs ?: lastTelemetry.ttftMs)
        val tokens = overrideTokens ?: parsed.tokensGenerated
        val durationMs = overrideDurationMs ?: (parsed.elapsedSeconds * 1000.0).toLong()
        val decodeTps = when {
            parsed.decodeTps > 0.0 -> parsed.decodeTps
            parsed.tokensPerSec > 0.0 -> parsed.tokensPerSec
            durationMs > 0L -> tokens / (durationMs / 1000.0)
            else -> 0.0
        }

        lastTelemetry = EngineTelemetry(
            swapMs = swapMs,
            ttftMs = ttftMs,
            prefillTps = parsed.prefillTps,
            decodeTps = decodeTps,
            kvReusedTokens = parsed.kvReusedTokens,
            tokensGenerated = tokens,
            totalDurationMs = durationMs,
            rssAnonMb = if (parsed.rssAnonMb > 0L) parsed.rssAnonMb else memSnap.rssAnonMb,
            rssFileMb = if (parsed.rssFileMb > 0L) parsed.rssFileMb else memSnap.rssFileMb,
            availableRamMb = if (parsed.availableRamMb > 0L) parsed.availableRamMb else memSnap.memAvailableMb,
            hardwareTier = parsed.hardwareTier,
            socModel = parsed.socModel,
            backendType = backendType,
            activeModelId = currentModelId ?: "",
            activeModelName = currentModelName
        )
    }
}
