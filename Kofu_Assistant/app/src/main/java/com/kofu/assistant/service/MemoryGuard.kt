package com.kofu.assistant.service

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import com.kofu.assistant.data.KofuEditionProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

enum class MemoryPressure {
    NORMAL,
    MODERATE,
    CRITICAL,
    LOW_MEMORY_KILL_RISK
}

enum class TrimAction {
    IGNORE_UI_CACHE_ONLY,
    REDUCE_PREFILL_BATCH,
    TRIM_KV_AT_SECTION_BOUNDARY_AND_DISABLE_DUAL,
    RELEASE_IDLE_MODELS
}

data class MemorySnapshot(
    val rssAnonMb: Long = 0L,
    val rssFileMb: Long = 0L,
    val rssTotalMb: Long = 0L,
    val memAvailableMb: Long = 0L,
    val totalRamMb: Long = 0L,
    val isLowMemory: Boolean = false,
    val minSafeRamMb: Long = MemoryGuard.MIN_SAFE_RAM_5NM_MB,
    val pressure: MemoryPressure = MemoryPressure.NORMAL,
    val recommendedContextLength: Int = 4096,
    val allowDualResidentCpu: Boolean = false,
    val disableWeightRepack: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Monitors native/anonymous RSS (/proc/self/status RssAnon & RssFile), kernel MemAvailable
 * (/proc/meminfo), and ActivityManager.MemoryInfo.lowMemory, and classifies Android onTrimMemory
 * levels without ever cancelling active inference on TRIM_MEMORY_UI_HIDDEN (20).
 */
object MemoryGuard {

    const val MIN_SAFE_RAM_5NM_MB = 450L
    const val MIN_SAFE_RAM_7NM_MB = 300L
    const val DUAL_RESIDENT_MIN_AVAIL_MB = 4_500L
    const val REDUCED_CTX_THRESHOLD_MB = 2_500L

    private val _snapshot = MutableStateFlow(MemorySnapshot())
    val snapshot: StateFlow<MemorySnapshot> = _snapshot.asStateFlow()

    fun minSafeRamForTier(siliconTierCode: String): Long {
        return if (siliconTierCode.contains("7NM", ignoreCase = true)) {
            MIN_SAFE_RAM_7NM_MB
        } else {
            MIN_SAFE_RAM_5NM_MB
        }
    }

    /**
     * Parses /proc/self/status text and returns Pair(rssAnonMb, rssFileMb).
     */
    fun parseProcStatus(statusText: String): Pair<Long, Long> {
        var anonKb = 0L
        var fileKb = 0L
        statusText.lineSequence().forEach { line ->
            when {
                line.startsWith("RssAnon:") -> anonKb = extractKbValue(line)
                line.startsWith("RssFile:") -> fileKb = extractKbValue(line)
            }
        }
        return (anonKb / 1024L) to (fileKb / 1024L)
    }

    /**
     * Parses /proc/meminfo text and returns Pair(memAvailableMb, memTotalMb).
     */
    fun parseMemInfo(memInfoText: String): Pair<Long, Long> {
        var availKb = 0L
        var totalKb = 0L
        memInfoText.lineSequence().forEach { line ->
            when {
                line.startsWith("MemAvailable:") -> availKb = extractKbValue(line)
                line.startsWith("MemTotal:") -> totalKb = extractKbValue(line)
            }
        }
        return (availKb / 1024L) to (totalKb / 1024L)
    }

    /**
     * Pure JVM-testable evaluator producing MemorySnapshot from raw counters.
     */
    fun evaluateSnapshot(
        rssAnonMb: Long,
        rssFileMb: Long,
        memAvailableMb: Long,
        totalRamMb: Long,
        isLowMemory: Boolean,
        siliconTierCode: String = "5NM_MAINSTREAM",
        timestampMs: Long = System.currentTimeMillis()
    ): MemorySnapshot {
        val minSafe = minSafeRamForTier(siliconTierCode)
        val pressure = when {
            isLowMemory -> MemoryPressure.LOW_MEMORY_KILL_RISK
            memAvailableMb in 1 until minSafe -> MemoryPressure.LOW_MEMORY_KILL_RISK
            memAvailableMb in minSafe until (minSafe + 300L) -> MemoryPressure.CRITICAL
            memAvailableMb in (minSafe + 300L) until (minSafe + 750L) -> MemoryPressure.MODERATE
            else -> MemoryPressure.NORMAL
        }
        val lowBudget = memAvailableMb in 1 until REDUCED_CTX_THRESHOLD_MB
        val recommendedCtx = if (lowBudget || isLowMemory) 2048 else 4096
        val allowDual = !isLowMemory && memAvailableMb >= DUAL_RESIDENT_MIN_AVAIL_MB

        return MemorySnapshot(
            rssAnonMb = rssAnonMb.coerceAtLeast(0L),
            rssFileMb = rssFileMb.coerceAtLeast(0L),
            rssTotalMb = (rssAnonMb + rssFileMb).coerceAtLeast(0L),
            memAvailableMb = memAvailableMb.coerceAtLeast(0L),
            totalRamMb = totalRamMb.coerceAtLeast(0L),
            isLowMemory = isLowMemory,
            minSafeRamMb = minSafe,
            pressure = pressure,
            recommendedContextLength = recommendedCtx,
            allowDualResidentCpu = allowDual,
            disableWeightRepack = lowBudget || isLowMemory,
            timestampMs = timestampMs
        )
    }

    /**
     * Reads live /proc/self/status, /proc/meminfo, and ActivityManager.MemoryInfo.
     */
    fun sample(
        context: Context? = null,
        siliconTierCode: String = runCatching { KofuEditionProfile.current.code }.getOrDefault("5NM_MAINSTREAM")
    ): MemorySnapshot {
        val (rssAnonMb, rssFileMb) = runCatching {
            val file = File("/proc/self/status")
            if (file.canRead()) parseProcStatus(file.readText()) else (0L to 0L)
        }.getOrDefault(0L to 0L)

        var (memAvailMb, memTotalMb) = runCatching {
            val file = File("/proc/meminfo")
            if (file.canRead()) parseMemInfo(file.readText()) else (0L to 0L)
        }.getOrDefault(0L to 0L)

        var isLowMemory = false
        if (context != null) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (am != null) {
                    val mi = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(mi)
                    isLowMemory = mi.lowMemory
                    val amAvailMb = mi.availMem / (1024L * 1024L)
                    val amTotalMb = mi.totalMem / (1024L * 1024L)
                    if (memAvailMb <= 0L || amAvailMb in 1 until memAvailMb) {
                        memAvailMb = amAvailMb
                    }
                    if (memTotalMb <= 0L) {
                        memTotalMb = amTotalMb
                    }
                }
            }
        }

        val snap = evaluateSnapshot(
            rssAnonMb = rssAnonMb,
            rssFileMb = rssFileMb,
            memAvailableMb = memAvailMb,
            totalRamMb = memTotalMb,
            isLowMemory = isLowMemory,
            siliconTierCode = siliconTierCode
        )
        _snapshot.value = snap
        return snap
    }

    /**
     * Classifies Android onTrimMemory(level) strictly per PLAN Section 2 #1 & 6.1:
     * - TRIM_MEMORY_UI_HIDDEN (20): NEVER cancel generation or clear KV cache (visual cache only).
     * - RUNNING_MODERATE (5) / RUNNING_LOW (10): reduce prefill batch size.
     * - RUNNING_CRITICAL (15): trim KV at section boundary + checkpoint + disable DUAL_RESIDENT_CPU.
     * - BACKGROUND (40) / MODERATE (60) / COMPLETE (80): release idle models if NOT generating;
     *   if actively generating, checkpoint & trim at section boundary (never abruptly abort).
     */
    fun classifyTrimMemory(level: Int, isGenerating: Boolean): TrimAction {
        return when (level) {
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> TrimAction.IGNORE_UI_CACHE_ONLY
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> TrimAction.REDUCE_PREFILL_BATCH
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ->
                TrimAction.TRIM_KV_AT_SECTION_BOUNDARY_AND_DISABLE_DUAL
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                if (isGenerating) {
                    TrimAction.TRIM_KV_AT_SECTION_BOUNDARY_AND_DISABLE_DUAL
                } else {
                    TrimAction.RELEASE_IDLE_MODELS
                }
            }
            else -> TrimAction.IGNORE_UI_CACHE_ONLY
        }
    }

    fun isSafeToContinueGeneration(
        context: Context? = null,
        siliconTierCode: String = runCatching { KofuEditionProfile.current.code }.getOrDefault("5NM_MAINSTREAM")
    ): Boolean {
        val snap = sample(context, siliconTierCode)
        return snap.pressure != MemoryPressure.LOW_MEMORY_KILL_RISK
    }

    private fun extractKbValue(line: String): Long {
        val colonIdx = line.indexOf(':')
        if (colonIdx < 0) return 0L
        val parts = line.substring(colonIdx + 1).trim().split(Regex("\\s+"))
        return parts.firstOrNull()?.toLongOrNull() ?: 0L
    }
}
