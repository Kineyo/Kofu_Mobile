package com.kofu.assistant.engine

import android.content.Context
import com.kofu.assistant.service.ThermalState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.io.File

/**
 * Clean 7nm Legacy flavor stub for LiteRtLmEngine.
 * litertlm-android requires minSdk >= 24, whereas node7nm targets minSdk 21;
 * on node7nm, inference automatically routes to LlamaCppEngine (ARMv8 NEON).
 */
class LiteRtLmEngine(
    private val cacheRootDir: File
) : NoriInferenceEngine {

    companion object {
        fun isGpuEngineActive(): Boolean = false

        fun create(context: Context): LiteRtLmEngine {
            return LiteRtLmEngine(File(context.cacheDir, "litert"))
        }
    }

    override val backendType: EngineBackendType = EngineBackendType.NONE
    override val isSupported: Boolean = false
    override val supportsLoraHotSwap: Boolean = false
    override val supportsDualResident: Boolean = false
    override val isLoaded: Boolean = false
    override val loadedModelId: String? = null

    override suspend fun load(request: ModelLoadRequest): Boolean = false

    override suspend fun unload(role: ModelRole?) = Unit

    override fun generateStream(request: GenerationRequest): Flow<String> =
        flowOf("Error [LiteRT-LM]: Backend GPU LiteRT-LM no soportado en edición 7nm (API 21). Usa modelos GGUF.")

    override fun stop() = Unit

    override fun setThermalProfile(state: ThermalState) = Unit

    override fun trimMemory(level: Int) = Unit

    override fun getTelemetry(): EngineTelemetry = EngineTelemetry(
        hardwareTier = "7NM_LEGACY",
        backendType = EngineBackendType.NONE
    )

    override fun clearShaderCache(): Boolean {
        return runCatching {
            if (cacheRootDir.exists()) cacheRootDir.deleteRecursively()
            true
        }.getOrDefault(false)
    }
}
