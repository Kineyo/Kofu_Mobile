package com.kofu.assistant.engine

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.ThermalState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LiteRT-LM inference engine for node5nm and frontierSub5nm flavors (Android API 24+, Adreno GPU).
 *
 * CRITICAL HARDWARE INVARIANT:
 * Strictly ONE active GPU Engine is allowed in the process at any time (enforced via process-wide
 * [activeGpuEngineGuard] AtomicBoolean). Before initializing any new model, any existing
 * Conversation and Engine are closed (`conversation.close() -> engine.close() -> null`).
 * Each model uses an isolated shader cache directory `cacheDir/litert/<modelId>/`.
 */
class LiteRtLmEngine(
    private val cacheRootDir: File
) : NoriInferenceEngine {

    companion object {
        private const val TAG = "LiteRtEngine"
        private val SAFE_DIR_REGEX = Regex("[^a-zA-Z0-9._-]")

        /** Process-wide guard ensuring at most 1 GPU Engine is active at a time. */
        private val activeGpuEngineGuard = AtomicBoolean(false)

        fun isGpuEngineActive(): Boolean = activeGpuEngineGuard.get()

        fun create(context: Context): LiteRtLmEngine {
            return LiteRtLmEngine(File(context.cacheDir, "litert"))
        }
    }

    private val lifecycleMutex = Mutex()

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var activeConversation: Conversation? = null

    @Volatile
    private var holdsGpuGuard: Boolean = false

    @Volatile
    private var currentModelId: String? = null

    @Volatile
    private var currentModelName: String = ""

    @Volatile
    private var currentBackendType: EngineBackendType = EngineBackendType.NONE

    @Volatile
    private var currentThermalState: ThermalState = ThermalState.COOL

    @Volatile
    private var lastTelemetry: EngineTelemetry = EngineTelemetry()

    override val backendType: EngineBackendType
        get() = currentBackendType

    override val isSupported: Boolean = true

    override val supportsLoraHotSwap: Boolean = false

    override val supportsDualResident: Boolean = false

    override val isLoaded: Boolean
        get() = engine != null && runCatching { engine?.isInitialized() == true }.getOrDefault(false)

    override val loadedModelId: String?
        get() = currentModelId

    override suspend fun load(request: ModelLoadRequest): Boolean = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            val swapStartMs = System.currentTimeMillis()
            val modelFile = File(request.filePath)
            if (!modelFile.exists() || !modelFile.canRead()) {
                Log.e(TAG, "LiteRT-LM model file missing or unreadable: ${request.filePath}")
                return@withLock false
            }

            // Always tear down any existing conversation + engine BEFORE initializing the next one
            closeActiveLocked()

            runCatching { Engine.setNativeMinLogSeverity(LogSeverity.WARNING) }

            val safeModelDir = request.modelId.replace(SAFE_DIR_REGEX, "_").ifBlank { "default" }
            val modelCacheDir = File(cacheRootDir, safeModelDir).apply { mkdirs() }

            var initializedEngine: Engine? = null
            var chosenBackend = EngineBackendType.NONE

            // Priority #1: GPU (Adreno OpenCL/WebGPU) with strict single-engine process guard
            if (request.preferGpu) {
                if (!activeGpuEngineGuard.compareAndSet(false, true)) {
                    Log.e(TAG, "Refusing concurrent GPU Engine initialization: another GPU Engine is still active")
                    return@withLock false
                }
                holdsGpuGuard = true

                val gpuAttempt = runCatching {
                    val config = EngineConfig(
                        modelPath = modelFile.absolutePath,
                        backend = Backend.GPU(),
                        maxNumTokens = request.contextLength,
                        cacheDir = modelCacheDir.absolutePath
                    )
                    Engine(config).also { it.initialize() }
                }
                if (gpuAttempt.isSuccess) {
                    initializedEngine = gpuAttempt.getOrNull()
                    chosenBackend = EngineBackendType.LITERT_GPU
                } else {
                    Log.w(TAG, "LiteRT-LM GPU init failed, releasing GPU guard and falling back to CPU", gpuAttempt.exceptionOrNull())
                    holdsGpuGuard = false
                    activeGpuEngineGuard.set(false)
                }
            }

            // Fallback: LiteRT-LM CPU backend
            if (initializedEngine == null) {
                val cpuThreads = currentThermalState.llamaDecodeThreads.coerceAtLeast(2)
                val cpuAttempt = runCatching {
                    val config = EngineConfig(
                        modelPath = modelFile.absolutePath,
                        backend = Backend.CPU(threadCount = cpuThreads),
                        maxNumTokens = request.contextLength,
                        cacheDir = modelCacheDir.absolutePath
                    )
                    Engine(config).also { it.initialize() }
                }
                if (cpuAttempt.isSuccess) {
                    initializedEngine = cpuAttempt.getOrNull()
                    chosenBackend = EngineBackendType.LITERT_CPU
                } else {
                    Log.e(TAG, "LiteRT-LM CPU fallback init failed", cpuAttempt.exceptionOrNull())
                    return@withLock false
                }
            }

            engine = initializedEngine
            currentModelId = request.modelId
            currentModelName = request.modelName
            currentBackendType = chosenBackend

            val swapMs = System.currentTimeMillis() - swapStartMs
            val memSnap = MemoryGuard.sample()
            lastTelemetry = EngineTelemetry(
                swapMs = swapMs,
                rssAnonMb = memSnap.rssAnonMb,
                rssFileMb = memSnap.rssFileMb,
                availableRamMb = memSnap.memAvailableMb,
                hardwareTier = if (chosenBackend == EngineBackendType.LITERT_GPU) "ADRENO_GPU" else "LITERT_CPU",
                backendType = chosenBackend,
                activeModelId = request.modelId,
                activeModelName = request.modelName
            )
            Log.i(TAG, "Loaded ${request.modelName} via $chosenBackend in ${swapMs}ms (cache=${modelCacheDir.name})")
            true
        }
    }

    override suspend fun unload(role: ModelRole?) = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            closeActiveLocked()
        }
    }

    override fun generateStream(request: GenerationRequest): Flow<String> = callbackFlow {
        val currentEngine = engine
        if (currentEngine == null || !isLoaded) {
            trySend("Error [LiteRT-LM]: Motor no inicializado.")
            close()
            return@callbackFlow
        }

        // Close any previous conversation before creating a fresh one for this turn
        closeConversationOnly()

        val startMs = System.currentTimeMillis()
        var firstTokenMs = 0L
        var tokenChunks = 0

        val allHistory = request.history
        val (priorTurns, activePrompt) = if (!request.prompt.isNullOrBlank() && allHistory.isEmpty()) {
            emptyList<com.kofu.assistant.repository.TurnMessage>() to request.prompt
        } else {
            val lastUserIdx = allHistory.indexOfLast {
                it.role.equals("user", ignoreCase = true) || it.role.equals("tool", ignoreCase = true)
            }
            if (lastUserIdx >= 0) {
                allHistory.subList(0, lastUserIdx) to allHistory[lastUserIdx].content
            } else {
                emptyList<com.kofu.assistant.repository.TurnMessage>() to (request.prompt ?: "")
            }
        }

        val initialMessages = priorTurns.mapNotNull { turn ->
            val content = turn.content.trim()
            if (content.isEmpty()) return@mapNotNull null
            when (turn.role.lowercase()) {
                "user", "tool" -> Message.user(content)
                "model", "assistant" -> Message.model(content)
                "system" -> Message.system(content)
                else -> Message.user(content)
            }
        }

        val conversationConfig = ConversationConfig(
            systemInstruction = if (request.systemPrompt.isNotBlank()) {
                Contents.of(request.systemPrompt)
            } else {
                null
            },
            initialMessages = initialMessages,
            samplerConfig = SamplerConfig(
                topK = 40,
                topP = request.topP.toDouble().coerceIn(0.05, 1.0),
                temperature = request.temperature.toDouble().coerceIn(0.0, 2.0)
            )
        )

        val conversation = try {
            currentEngine.createConversation(conversationConfig)
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating LiteRT-LM conversation", e)
            close(e)
            return@callbackFlow
        }
        activeConversation = conversation

        val callback = object : MessageCallback {
            override fun onMessage(message: Message) {
                val text = message.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (text.isNotEmpty()) {
                    if (tokenChunks == 0) {
                        firstTokenMs = System.currentTimeMillis() - startMs
                    }
                    tokenChunks++
                    trySend(text)
                }
            }

            override fun onDone() {
                updateTelemetryAfterTurn(conversation, startMs, firstTokenMs, tokenChunks)
                close()
            }

            override fun onError(throwable: Throwable) {
                Log.e(TAG, "LiteRT-LM generation error", throwable)
                updateTelemetryAfterTurn(conversation, startMs, firstTokenMs, tokenChunks)
                close(throwable)
            }
        }

        try {
            conversation.sendMessageAsync(activePrompt, callback)
        } catch (e: Exception) {
            Log.e(TAG, "sendMessageAsync failed", e)
            close(e)
            return@callbackFlow
        }

        awaitClose {
            runCatching { conversation.cancelProcess() }
            closeConversationOnly()
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    override fun stop() {
        runCatching { activeConversation?.cancelProcess() }
    }

    override fun setThermalProfile(state: ThermalState) {
        currentThermalState = state
        if (state == ThermalState.CRITICAL_COOLDOWN) {
            pauseConversationForCooldown()
        }
    }

    override fun pauseConversationForCooldown() {
        Log.i(TAG, "Closing LiteRT-LM Conversation for CRITICAL_COOLDOWN (retaining Engine)")
        closeConversationOnly()
    }

    override fun trimMemory(level: Int) {
        // Never cancel active generation on UI_HIDDEN (20); close idle conversation on severe background trim
        if (level >= 40) {
            closeConversationOnly()
        }
    }

    override fun getTelemetry(): EngineTelemetry = lastTelemetry

    override fun clearShaderCache(): Boolean {
        return runCatching {
            if (cacheRootDir.exists()) {
                cacheRootDir.deleteRecursively()
            }
            cacheRootDir.mkdirs()
            true
        }.getOrDefault(false)
    }

    private fun closeConversationOnly() {
        val conv = activeConversation
        activeConversation = null
        if (conv != null) {
            runCatching { conv.cancelProcess() }
            runCatching { conv.close() }
        }
    }

    private fun closeActiveLocked() {
        // Strict teardown order: conversation.close() -> engine.close() -> null -> release guard
        closeConversationOnly()
        val eng = engine
        engine = null
        if (eng != null) {
            runCatching { eng.close() }
                .onFailure { Log.w(TAG, "Error closing LiteRT-LM Engine", it) }
        }
        if (holdsGpuGuard) {
            holdsGpuGuard = false
            activeGpuEngineGuard.set(false)
        }
        currentModelId = null
        currentModelName = ""
        currentBackendType = EngineBackendType.NONE
    }

    @OptIn(ExperimentalApi::class)
    private fun updateTelemetryAfterTurn(
        conversation: Conversation,
        startMs: Long,
        firstTokenMs: Long,
        tokenChunks: Int
    ) {
        val totalMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        val bench = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
        val memSnap = MemoryGuard.sample()

        val ttft = bench?.timeToFirstTokenInSecond
            ?.takeIf { !it.isNaN() && it > 0.0 }
            ?.let { (it * 1000.0).toLong() }
            ?: firstTokenMs
        val decodeTokens = bench?.lastDecodeTokenCount?.takeIf { it > 0 } ?: tokenChunks
        val prefillTps = bench?.lastPrefillTokensPerSecond?.takeIf { !it.isNaN() && it > 0.0 } ?: 0.0
        val decodeTps = bench?.lastDecodeTokensPerSecond?.takeIf { !it.isNaN() && it > 0.0 }
            ?: (decodeTokens / (totalMs / 1000.0))

        lastTelemetry = lastTelemetry.copy(
            ttftMs = ttft,
            prefillTps = prefillTps,
            decodeTps = decodeTps,
            tokensGenerated = decodeTokens,
            totalDurationMs = totalMs,
            rssAnonMb = memSnap.rssAnonMb,
            rssFileMb = memSnap.rssFileMb,
            availableRamMb = memSnap.memAvailableMb,
            backendType = currentBackendType,
            activeModelId = currentModelId ?: "",
            activeModelName = currentModelName
        )
    }
}
