package com.kofu.assistant

import android.content.ComponentCallbacks2
import com.kofu.assistant.data.AppUpdateManager
import com.kofu.assistant.repository.KofuNativeEngine
import com.kofu.assistant.repository.LlamaRepository
import com.kofu.assistant.repository.NativeStreamCallback
import com.kofu.assistant.repository.TurnMessage
import com.kofu.assistant.service.ExitReasonTracker
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.TrimAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KofuLogicTest {

    @Test
    fun `isTagNewer compares semantic versions accurately`() {
        assertTrue(AppUpdateManager.isTagNewer("v2.2.0", "2.1.5"))
        assertTrue(AppUpdateManager.isTagNewer("2.1.6", "2.1.5"))
        assertTrue(AppUpdateManager.isTagNewer("3.0", "2.9.9"))
        assertFalse(AppUpdateManager.isTagNewer("v2.1.5", "2.1.5"))
        assertFalse(AppUpdateManager.isTagNewer("2.1.4", "2.1.5"))
        assertFalse(AppUpdateManager.isTagNewer("v1.9.9", "2.0.0"))
    }

    @Test
    fun `filterInferenceHistory strips welcome message, errors, and leading model turns`() {
        val welcome = "Inferencia local activa con llama.cpp ARM64. Modelo listo para consultas."
        val rawHistory = listOf(
            TurnMessage("model", welcome),
            TurnMessage("model", "Saludo huérfano previo"),
            TurnMessage("user", "Hola Kofu"),
            TurnMessage("model", "Hola, ¿en qué te ayudo?"),
            TurnMessage("model", "Error de motor: timeout"),
            TurnMessage("model", "Sin respuesta del motor."),
            TurnMessage("user", "Explica punteros en C++"),
            TurnMessage("user", "   ")
        )

        val filtered = LlamaRepository.filterInferenceHistory(rawHistory, welcome)

        assertEquals(3, filtered.size)
        assertEquals("user", filtered[0].role)
        assertEquals("Hola Kofu", filtered[0].content)
        assertEquals("model", filtered[1].role)
        assertEquals("Hola, ¿en qué te ayudo?", filtered[1].content)
        assertEquals("user", filtered[2].role)
        assertEquals("Explica punteros en C++", filtered[2].content)
    }

    @Test
    fun `filterInferenceHistory returns empty when only notices exist`() {
        val welcome = "Inferencia local activa con llama.cpp ARM64. Modelo listo para consultas."
        val rawHistory = listOf(
            TurnMessage("model", welcome),
            TurnMessage("model", "Error [Kofu Engine]: Sin modelo")
        )

        val filtered = LlamaRepository.filterInferenceHistory(rawHistory, welcome)
        assertTrue(filtered.isEmpty())
    }

    @Test
    fun `AppUpdateManager filters nori release APKs by silicon tier and excludes debug or Kofu APKs`() {
        val assets = listOf(
            "kofu-v2.5.0-5nm-release.apk" to "https://github.com/Kineyo/Kofu_Mobile/releases/download/v2.5.0/kofu.apk",
            "nori-v3.0.0-5nm-Android8-15-arm64-v8a-debug.apk" to "https://github.com/Kineyo/Experimento_Nori/releases/download/nori-v3.0.0/debug.apk",
            "nori-v3.0.0-7nm-Android5-7-arm64-v8a-release.apk" to "https://github.com/Kineyo/Experimento_Nori/releases/download/nori-v3.0.0/7nm.apk",
            "nori-v3.0.0-5nm-Android8-15-arm64-v8a-release.apk" to "https://github.com/Kineyo/Experimento_Nori/releases/download/nori-v3.0.0/5nm.apk",
            "nori-v3.0.0-frontier-Android14plus-arm64-v8a-release.apk" to "https://github.com/Kineyo/Experimento_Nori/releases/download/nori-v3.0.0/frontier.apk"
        )

        assertEquals(
            "https://github.com/Kineyo/Experimento_Nori/releases/download/nori-v3.0.0/5nm.apk",
            AppUpdateManager.selectMatchingApkUrl(assets, "5NM_MAINSTREAM")
        )
        assertEquals(
            "https://github.com/Kineyo/Experimento_Nori/releases/download/nori-v3.0.0/7nm.apk",
            AppUpdateManager.selectMatchingApkUrl(assets, "7NM_LEGACY")
        )
        assertEquals(
            "https://github.com/Kineyo/Experimento_Nori/releases/download/nori-v3.0.0/frontier.apk",
            AppUpdateManager.selectMatchingApkUrl(assets, "FRONTIER_SUB5NM")
        )
        assertNull(
            AppUpdateManager.selectMatchingApkUrl(
                listOf("kofu-v2.5.0-5nm-release.apk" to "https://example.com/kofu.apk"),
                "5NM_MAINSTREAM"
            )
        )
        assertEquals(
            "https://github.com/Kineyo/Kofu_Mobile/releases/download/nori-v3.0.0/universal.apk",
            AppUpdateManager.selectMatchingApkUrl(
                listOf(
                    "kofu-v2.5.0-5nm-release.apk" to "https://example.com/kofu.apk",
                    "nori-v3.0.0-5nm-Android8-15-arm64-v8a-debug.apk" to "https://example.com/debug.apk",
                    "nori-v3.0.0-universal-arm64-v8a-release.apk" to "https://github.com/Kineyo/Kofu_Mobile/releases/download/nori-v3.0.0/universal.apk"
                ),
                "5NM_MAINSTREAM"
            )
        )
        assertTrue(AppUpdateManager.isTagNewer("nori-v3.1.0", "3.0.0-5nm"))
    }

    @Test
    fun `NativeStreamCallback decodes 4-byte UTF-8 emojis safely via onTokenBytes and parseStatsJson reads telemetry`() {
        val received = StringBuilder()
        val cb = NativeStreamCallback { token -> received.append(token) }
        val emojiText = "Hola Nori 🌸🚀 APA 7"
        cb.onTokenBytes(emojiText.toByteArray(Charsets.UTF_8))
        assertEquals(emojiText, received.toString())

        val stats = KofuNativeEngine.parseStatsJson(
            """{"tokens_generated":120,"swap_ms":38.5,"ttft_ms":1420.0,"prefill_tps":210.4,"decode_tps":44.8,"kv_reused_tokens":380,"rss_anon_mb":512,"rss_file_mb":740,"available_ram_mb":3200,"active_slot":1,"lora_scale":1.0,"thermal_profile":1,"swa_full":false,"hardware_tier":"CPU"}"""
        )
        assertEquals(120, stats.tokensGenerated)
        assertEquals(38.5, stats.swapMs, 0.01)
        assertEquals(1420.0, stats.ttftMs, 0.01)
        assertEquals(44.8, stats.decodeTps, 0.01)
        assertEquals(380, stats.kvReusedTokens)
        assertEquals(512L, stats.rssAnonMb)
        assertEquals(740L, stats.rssFileMb)
        assertEquals(1, stats.activeSlot)
        assertFalse(stats.swaFull)
    }

    @Test
    fun `MemoryGuard ignores UI_HIDDEN and ExitReasonTracker detects LMK kills`() {
        assertEquals(
            TrimAction.IGNORE_UI_CACHE_ONLY,
            MemoryGuard.classifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, isGenerating = true)
        )
        assertEquals(
            TrimAction.REDUCE_PREFILL_BATCH,
            MemoryGuard.classifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, isGenerating = true)
        )
        assertEquals(
            TrimAction.TRIM_KV_AT_SECTION_BOUNDARY_AND_DISABLE_DUAL,
            MemoryGuard.classifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, isGenerating = true)
        )
        assertEquals(
            TrimAction.RELEASE_IDLE_MODELS,
            MemoryGuard.classifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, isGenerating = false)
        )
        assertEquals(450L, MemoryGuard.minSafeRamForTier("5NM_MAINSTREAM"))
        assertEquals(300L, MemoryGuard.minSafeRamForTier("7NM_LEGACY"))

        assertTrue(ExitReasonTracker.classifyReasonCode(ExitReasonTracker.REASON_LOW_MEMORY).first)
        assertTrue(ExitReasonTracker.classifyReasonCode(ExitReasonTracker.REASON_EXCESSIVE_RESOURCE_USAGE).first)
        assertFalse(ExitReasonTracker.classifyReasonCode(1).first)
    }
}
