package com.kofu.assistant

import android.content.ComponentCallbacks2
import com.kofu.assistant.engine.EngineBackendType
import com.kofu.assistant.engine.EngineTelemetry
import com.kofu.assistant.engine.GenerationRequest
import com.kofu.assistant.engine.ModelLoadRequest
import com.kofu.assistant.engine.ModelPoolManager
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.engine.NoriInferenceEngine
import com.kofu.assistant.engine.PoolState
import com.kofu.assistant.engine.SlotModelBinding
import com.kofu.assistant.engine.SwapStrategy
import com.kofu.assistant.repository.TurnMessage
import com.kofu.assistant.service.MemoryPressure
import com.kofu.assistant.service.MemorySnapshot
import com.kofu.assistant.service.ThermalState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ModelPoolManagerTest {

    private class FakeEngine(
        override val backendType: EngineBackendType,
        override val isSupported: Boolean = true,
        override val supportsLoraHotSwap: Boolean = false,
        override val supportsDualResident: Boolean = false,
        private val loadDelayMs: Long = 0L,
        private val enforceSingleGpuActive: Boolean = false
    ) : NoriInferenceEngine {

        val activeCount = AtomicInteger(0)
        var maxConcurrentLoaded = 0
        var loadCalls = 0
        var unloadCalls = 0
        var loraLoadCalls = 0
        var lastLoraScale = -1f
        val trimLevelsReceived = mutableListOf<Int>()
        val events = mutableListOf<String>()

        override var isLoaded: Boolean = false
        override var loadedModelId: String? = null
        private var loraLoadedPath: String? = null
        private var currentName: String = ""

        override suspend fun load(request: ModelLoadRequest): Boolean {
            if (enforceSingleGpuActive && isLoaded) {
                throw IllegalStateException("GPU non-concurrency violated: load() called while previous engine still loaded!")
            }
            loadCalls++
            events.add("load:${request.modelId}")
            if (loadDelayMs > 0L) delay(loadDelayMs)
            val cur = activeCount.incrementAndGet()
            if (cur > maxConcurrentLoaded) maxConcurrentLoaded = cur
            isLoaded = true
            loadedModelId = request.modelId
            currentName = request.modelName
            return true
        }

        override suspend fun unload(role: ModelRole?) {
            unloadCalls++
            events.add("unload:${loadedModelId ?: "none"}")
            if (isLoaded) {
                activeCount.decrementAndGet()
            }
            isLoaded = false
            loadedModelId = null
            loraLoadedPath = null
        }

        override suspend fun loadLoraAdapter(role: ModelRole, adapterPath: String): Boolean {
            loraLoadCalls++
            loraLoadedPath = adapterPath
            events.add("loadLora:$adapterPath")
            return true
        }

        override suspend fun setLoraScale(role: ModelRole, scale: Float): Boolean {
            if (scale > 0f && loraLoadedPath == null) return false
            lastLoraScale = scale
            events.add("loraScale:$scale")
            return true
        }

        override fun generateStream(request: GenerationRequest): Flow<String> = flowOf("Hola ", "Nori")
        override fun stop() {}
        override fun setThermalProfile(state: ThermalState) {}
        override fun trimMemory(level: Int) {
            trimLevelsReceived.add(level)
        }

        override fun getTelemetry(): EngineTelemetry = EngineTelemetry(
            backendType = backendType,
            activeModelId = loadedModelId ?: "",
            activeModelName = currentName
        )
    }

    private fun healthyMemory(availMb: Long = 3500L) = MemorySnapshot(
        rssAnonMb = 400L,
        rssFileMb = 300L,
        rssTotalMb = 700L,
        memAvailableMb = availMb,
        totalRamMb = 8192L,
        pressure = MemoryPressure.NORMAL
    )

    @Test
    fun `single model fallback serves both CHAT and DOCUMENT with UI notice`() = runTest {
        val liteRt = FakeEngine(EngineBackendType.LITERT_GPU)
        val llama = FakeEngine(EngineBackendType.LLAMA_CPP, supportsLoraHotSwap = true)
        val pool = ModelPoolManager(liteRt, llama, memorySampler = { healthyMemory() })

        pool.configureSlot(
            SlotModelBinding(
                role = ModelRole.CHAT,
                modelId = "gemma3-1b-it-litert",
                modelName = "Gemma 3 1B-IT",
                filePath = "/tmp/gemma.litertlm",
                isLiteRt = true
            )
        )

        assertEquals(SwapStrategy.SINGLE_MODEL_FALLBACK, pool.effectiveStrategy.value)
        assertNotNull(pool.getSingleModelFallbackNotice())
        assertTrue(pool.getSingleModelFallbackNotice()!!.contains("Nori-Muda"))

        val docAcquire = pool.acquire(ModelRole.DOCUMENT)
        assertTrue("Fallback must succeed using available CHAT slot", docAcquire.isSuccess)
        assertEquals(ModelRole.CHAT, pool.currentRole)
    }

    @Test
    fun `GPU sequential swap strictly unloads previous LiteRT engine BEFORE loading next`() = runTest {
        val liteRt = FakeEngine(EngineBackendType.LITERT_GPU, enforceSingleGpuActive = true)
        val llama = FakeEngine(EngineBackendType.LLAMA_CPP)
        val pool = ModelPoolManager(liteRt, llama, memorySampler = { healthyMemory() })

        pool.configureSlot(
            SlotModelBinding(ModelRole.CHAT, "chat-litert", "Gemma IT", "/tmp/chat.litertlm", isLiteRt = true)
        )
        pool.configureSlot(
            SlotModelBinding(ModelRole.DOCUMENT, "doc-litert", "Nori Muda", "/tmp/doc.litertlm", isLiteRt = true)
        )

        assertEquals(SwapStrategy.SEQUENTIAL_SWAP, pool.effectiveStrategy.value)
        assertTrue(pool.acquire(ModelRole.CHAT).isSuccess)
        assertTrue(pool.acquire(ModelRole.DOCUMENT).isSuccess)
        assertTrue(pool.acquire(ModelRole.CHAT).isSuccess)

        assertEquals("Never more than 1 LiteRT GPU engine loaded concurrently", 1, liteRt.maxConcurrentLoaded)
        assertEquals(
            listOf(
                "load:chat-litert",
                "unload:chat-litert",
                "load:doc-litert",
                "unload:doc-litert",
                "load:chat-litert"
            ),
            liteRt.events
        )
    }

    @Test
    fun `swap cooldown keeps DOCUMENT loaded against non-forced CHAT return until window expires`() = runTest {
        var fakeNow = 10_000L
        val liteRt = FakeEngine(EngineBackendType.LITERT_GPU, enforceSingleGpuActive = true)
        val llama = FakeEngine(EngineBackendType.LLAMA_CPP)
        val pool = ModelPoolManager(
            liteRtEngine = liteRt,
            llamaEngine = llama,
            memorySampler = { healthyMemory() },
            clockMs = { fakeNow }
        )
        pool.setSwapCooldownSeconds(60)
        pool.configureSlot(SlotModelBinding(ModelRole.CHAT, "chat", "Gemma IT", "/tmp/chat.litertlm", isLiteRt = true))
        pool.configureSlot(SlotModelBinding(ModelRole.DOCUMENT, "doc", "Nori Muda", "/tmp/doc.litertlm", isLiteRt = true))

        val tokens = pool.generateStream(ModelRole.DOCUMENT, GenerationRequest(prompt = "Crea docx")).toList()
        assertEquals(listOf("Hola ", "Nori"), tokens)
        assertTrue("DOCUMENT turn completion should enter Cooldown state", pool.poolState.value is PoolState.Cooldown)
        assertTrue(pool.isWithinDocumentCooldown())

        // 20s later: non-forced CHAT acquire stays on DOCUMENT (anti-thrashing)
        fakeNow += 20_000L
        val kept = pool.acquire(ModelRole.CHAT, forceSwap = false)
        assertTrue(kept.isSuccess)
        assertEquals(ModelRole.DOCUMENT, pool.currentRole)
        assertEquals(1, liteRt.loadCalls)

        // 70s later (past 60s cooldown): non-forced CHAT acquire now swaps back to CHAT
        fakeNow += 50_000L
        assertFalse(pool.isWithinDocumentCooldown())
        val swapped = pool.acquire(ModelRole.CHAT, forceSwap = false)
        assertTrue(swapped.isSuccess)
        assertEquals(ModelRole.CHAT, pool.currentRole)
        assertEquals(2, liteRt.loadCalls)
    }

    @Test
    fun `LoRA hot-swap toggles scale without unloading base GGUF model`() = runTest {
        val liteRt = FakeEngine(EngineBackendType.LITERT_GPU)
        val llama = FakeEngine(EngineBackendType.LLAMA_CPP, supportsLoraHotSwap = true)
        val pool = ModelPoolManager(liteRt, llama, memorySampler = { healthyMemory() })

        pool.configureSlot(
            SlotModelBinding(ModelRole.CHAT, "gemma-base", "Gemma 3 1B GGUF", "/tmp/gemma.gguf", isLiteRt = false)
        )
        // Simulate Chat already loaded before Document LoRA was configured
        assertTrue(pool.acquire(ModelRole.CHAT).isSuccess)
        assertEquals(1, llama.loadCalls)

        pool.configureSlot(
            SlotModelBinding(
                role = ModelRole.DOCUMENT,
                modelId = "nori-lora",
                modelName = "Nori-Muda LoRA",
                filePath = "/tmp/nori-muda-lora.gguf",
                isLoraAdapter = true,
                baseModelPath = "/tmp/gemma.gguf",
                isLiteRt = false
            )
        )
        assertEquals(SwapStrategy.LORA_HOT_SWAP, pool.effectiveStrategy.value)

        // Swap to DOCUMENT via LoRA scale=1.0 without unloading base model
        assertTrue(pool.acquire(ModelRole.DOCUMENT).isSuccess)
        assertEquals(1.0f, llama.lastLoraScale, 0.001f)
        assertEquals(0, llama.unloadCalls)
        assertEquals(1, llama.loadCalls)

        // Swap back to CHAT via LoRA scale=0.0
        assertTrue(pool.acquire(ModelRole.CHAT).isSuccess)
        assertEquals(0.0f, llama.lastLoraScale, 0.001f)
        assertEquals(0, llama.unloadCalls)
        assertEquals(1, llama.loadCalls)
    }

    @Test
    fun `cooperative cancellation supersedes in-flight acquire and serializes swaps`() = runTest {
        val liteRt = FakeEngine(EngineBackendType.LITERT_GPU, loadDelayMs = 80L, enforceSingleGpuActive = true)
        val llama = FakeEngine(EngineBackendType.LLAMA_CPP)
        val pool = ModelPoolManager(
            liteRtEngine = liteRt,
            llamaEngine = llama,
            memorySampler = { healthyMemory() },
            poolDispatcher = Dispatchers.Default.limitedParallelism(1)
        )
        pool.configureSlot(SlotModelBinding(ModelRole.CHAT, "chat", "Gemma IT", "/tmp/chat.litertlm", isLiteRt = true))
        pool.configureSlot(SlotModelBinding(ModelRole.DOCUMENT, "doc", "Nori Muda", "/tmp/doc.litertlm", isLiteRt = true))

        val first = async {
            try {
                pool.acquire(ModelRole.CHAT)
            } catch (ce: CancellationException) {
                Result.failure(ce)
            }
        }
        delay(15L)
        val second = async { pool.acquire(ModelRole.DOCUMENT) }

        val secondResult = second.await()
        first.join()

        assertTrue("First acquire must be cancelled cleanly", first.isCancelled)
        assertTrue("Newer acquire(DOCUMENT) must succeed", secondResult.isSuccess)
        assertEquals(ModelRole.DOCUMENT, pool.currentRole)
        assertEquals(1, liteRt.maxConcurrentLoaded)
    }

    @Test
    fun `onTrimMemory ignores UI_HIDDEN and handoff helpers preserve context`() = runTest {
        val liteRt = FakeEngine(EngineBackendType.LITERT_GPU)
        val llama = FakeEngine(EngineBackendType.LLAMA_CPP)
        val pool = ModelPoolManager(liteRt, llama, memorySampler = { healthyMemory() })

        pool.configureSlot(SlotModelBinding(ModelRole.CHAT, "chat", "Gemma IT", "/tmp/chat.litertlm", isLiteRt = true))
        pool.acquire(ModelRole.CHAT)

        pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue("UI_HIDDEN (20) must NEVER forward trimMemory to engine", liteRt.trimLevelsReceived.isEmpty())

        val briefing = pool.buildChatBriefing(
            listOf(
                TurnMessage("user", "Quiero un ensayo sobre Edge AI"),
                TurnMessage("model", "Claro, puedo incluir benchmarks en Snapdragon.")
            )
        )
        assertTrue(briefing.contains("Edge AI"))

        val summary = pool.recordDocumentSummary(
            title = "IA Edge en Android",
            format = "docx",
            sections = listOf("Introducción", "Metodología", "Conclusiones"),
            ragSources = listOf("Kofu Wiki #12")
        )
        assertTrue(summary.contains("IA Edge en Android"))
        assertTrue(summary.contains("DOCX"))
        assertEquals(summary, pool.handoffContext.value.documentSummary)
    }
}
