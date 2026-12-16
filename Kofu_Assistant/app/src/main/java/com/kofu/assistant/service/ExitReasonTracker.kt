package com.kofu.assistant.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log

data class ProcessExitReport(
    val wasKilledByLmkOrResource: Boolean,
    val reasonCode: Int,
    val reasonLabel: String,
    val timestampMs: Long,
    val pssKb: Long = 0L,
    val rssKb: Long = 0L,
    val description: String = ""
)

/**
 * Inspects Android API 30+ ActivityManager.getHistoricalProcessExitReasons() to detect
 * previous process kills caused by REASON_LOW_MEMORY (lmkd) or REASON_EXCESSIVE_RESOURCE_USAGE,
 * enabling automatic checkpoint recovery prompts and context/swap degradation.
 */
object ExitReasonTracker {
    private const val TAG = "ExitReasonTracker"
    private const val PREFS_NAME = "nori_exit_reason_prefs"
    private const val KEY_LAST_ACK_TIMESTAMP = "last_ack_exit_timestamp"

    // Mirrored Android ApplicationExitInfo reason codes for pure JVM unit testing
    const val REASON_LOW_MEMORY = 3
    const val REASON_EXCESSIVE_RESOURCE_USAGE = 9

    /**
     * Pure JVM-testable reason classifier.
     */
    fun classifyReasonCode(reasonCode: Int): Pair<Boolean, String> {
        return when (reasonCode) {
            REASON_LOW_MEMORY -> true to "REASON_LOW_MEMORY"
            REASON_EXCESSIVE_RESOURCE_USAGE -> true to "REASON_EXCESSIVE_RESOURCE_USAGE"
            1 -> false to "REASON_EXIT_SELF"
            2 -> false to "REASON_SIGNALED"
            4 -> false to "REASON_CRASH"
            5 -> false to "REASON_CRASH_NATIVE"
            6 -> false to "REASON_ANR"
            7 -> false to "REASON_INITIALIZATION_FAILURE"
            8 -> false to "REASON_PERMISSION_CHANGE"
            10 -> false to "REASON_USER_REQUESTED"
            11 -> false to "REASON_USER_STOPPED"
            12 -> false to "REASON_DEPENDENCY_DIED"
            else -> false to "REASON_OTHER($reasonCode)"
        }
    }

    /**
     * Checks the most recent historical exit reason on API 30+.
     * Returns null on API < 30, if no exit info exists, or if the latest exit was already acknowledged.
     */
    fun checkLastExitReason(context: Context): ProcessExitReport? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null
        }
        return try {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return null
            val reasons = am.getHistoricalProcessExitReasons(appCtx.packageName, 0, 5)
            val latest = reasons.firstOrNull() ?: return null

            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastAckTs = prefs.getLong(KEY_LAST_ACK_TIMESTAMP, 0L)
            if (latest.timestamp <= lastAckTs) {
                return null
            }

            val isLmkOrResource = latest.reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
                latest.reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE
            val (_, label) = classifyReasonCode(latest.reason)

            val report = ProcessExitReport(
                wasKilledByLmkOrResource = isLmkOrResource,
                reasonCode = latest.reason,
                reasonLabel = label,
                timestampMs = latest.timestamp,
                pssKb = latest.pss,
                rssKb = latest.rss,
                description = latest.description ?: ""
            )

            if (isLmkOrResource) {
                Log.w(
                    TAG,
                    "Detected previous LMK/resource kill: $label (pss=${latest.pss}KB, rss=${latest.rss}KB, desc=${latest.description})"
                )
            }
            report
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query historical process exit reasons", e)
            null
        }
    }

    fun acknowledgeExitReason(context: Context, timestampMs: Long) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_ACK_TIMESTAMP, timestampMs).apply()
    }
}
