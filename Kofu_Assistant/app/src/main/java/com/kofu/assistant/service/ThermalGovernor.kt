package com.kofu.assistant.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thermal operating states matching PLAN_EXPERIMENTO_NORI Section 6.2.
 *
 * | State             | Entry (Headroom / Temp / Status)     | Exit (hysteresis)          |
 * |-------------------|--------------------------------------|----------------------------|
 * | COOL              | < 0.72 / < 38.0 C / NONE             | -                          |
 * | WARM_SUSTAINED    | >= 0.72 / >= 38.0 C / LIGHT          | < 0.62 / < 36.5 C          |
 * | HOT_PACING        | >= 0.85 / >= 40.5 C / MODERATE       | < 0.75 / < 39.0 C          |
 * | CRITICAL_COOLDOWN | >= 0.96 / >= 43.0 C / SEVERE+        | < 0.80 / < 40.0 C          |
 */
enum class ThermalState(
    val level: Int,
    val label: String,
    val interSectionPauseMs: Long,
    val llamaDecodeThreads: Int,
    val llamaPoll: Int,
    val llamaPrefillBatch: Int,
    val allowPrimeCore: Boolean,
    val perTokenPaceMs: Long
) {
    COOL(
        level = 0,
        label = "COOL",
        interSectionPauseMs = 200L,
        llamaDecodeThreads = 4,
        llamaPoll = 10,
        llamaPrefillBatch = 256,
        allowPrimeCore = true,
        perTokenPaceMs = 0L
    ),
    WARM_SUSTAINED(
        level = 1,
        label = "WARM",
        interSectionPauseMs = 1_000L,
        llamaDecodeThreads = 3,
        llamaPoll = 5,
        llamaPrefillBatch = 192,
        allowPrimeCore = false,
        perTokenPaceMs = 0L
    ),
    HOT_PACING(
        level = 2,
        label = "HOT",
        interSectionPauseMs = 3_500L,
        llamaDecodeThreads = 2,
        llamaPoll = 0,
        llamaPrefillBatch = 128,
        allowPrimeCore = false,
        perTokenPaceMs = 2L
    ),
    CRITICAL_COOLDOWN(
        level = 3,
        label = "CRITICAL",
        interSectionPauseMs = 20_000L,
        llamaDecodeThreads = 1,
        llamaPoll = 0,
        llamaPrefillBatch = 64,
        allowPrimeCore = false,
        perTokenPaceMs = 10L
    );

    companion object {
        fun fromLevel(level: Int): ThermalState =
            entries.find { it.level == level } ?: COOL
    }
}

data class ThermalReading(
    val headroom: Float? = null,
    val temperatureC: Float? = null,
    val thermalStatus: Int? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

data class ThermalSnapshot(
    val state: ThermalState = ThermalState.COOL,
    val headroom: Float? = null,
    val temperatureC: Float? = null,
    val thermalStatus: Int = 0,
    val interSectionPauseMs: Long = ThermalState.COOL.interSectionPauseMs,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Predictive ThermalGovernor with strict hysteresis across 4 states.
 *
 * Signals:
 * - API 30+: PowerManager.getThermalHeadroom(10) (primary predictive signal)
 * - API 29+: PowerManager.addThermalStatusListener
 * - API 21+: BatteryManager.EXTRA_TEMPERATURE / 10f fallback
 *
 * Registered inside NoriInferenceService (never in MainActivity).
 */
class ThermalGovernor(
    private val context: Context? = null,
    private val onStateChanged: (ThermalSnapshot) -> Unit = {}
) {
    companion object {
        private const val TAG = "ThermalGovernor"

        // PowerManager.THERMAL_STATUS_* constants mirrored for pure JVM unit testing
        const val STATUS_NONE = 0
        const val STATUS_LIGHT = 1
        const val STATUS_MODERATE = 2
        const val STATUS_SEVERE = 3
        const val STATUS_CRITICAL = 4
        const val STATUS_EMERGENCY = 5
        const val STATUS_SHUTDOWN = 6

        // Entry thresholds
        const val HEADROOM_WARM_ENTER = 0.72f
        const val HEADROOM_HOT_ENTER = 0.85f
        const val HEADROOM_CRITICAL_ENTER = 0.96f

        const val TEMP_WARM_ENTER = 38.0f
        const val TEMP_HOT_ENTER = 40.5f
        const val TEMP_CRITICAL_ENTER = 43.0f

        // Exit (hysteresis) thresholds
        const val HEADROOM_WARM_EXIT = 0.62f
        const val HEADROOM_HOT_EXIT = 0.75f
        const val HEADROOM_CRITICAL_EXIT = 0.80f

        const val TEMP_WARM_EXIT = 36.5f
        const val TEMP_HOT_EXIT = 39.0f
        const val TEMP_CRITICAL_EXIT = 40.0f

        private const val HEADROOM_MIN_POLL_INTERVAL_MS = 10_500L

        /**
         * Pure deterministic hysteresis transition function (JVM unit-testable).
         *
         * Escalation checks the highest triggered entry threshold across all available signals
         * (headroom, temperatureC, thermalStatus). De-escalation only steps down when ALL
         * present signals have fallen below the current state's exit threshold.
         */
        fun evaluateTransition(current: ThermalState, reading: ThermalReading): ThermalState {
            val h = reading.headroom?.takeIf { !it.isNaN() && it >= 0f }
            val t = reading.temperatureC?.takeIf { !it.isNaN() && it > 0f }
            val s = reading.thermalStatus

            // 1. Check escalation (can jump directly to any higher severity state)
            val entrySeverity = highestEntryState(h, t, s)
            if (entrySeverity.level > current.level) {
                return entrySeverity
            }

            // 2. Check de-escalation with hysteresis
            return when (current) {
                ThermalState.COOL -> ThermalState.COOL

                ThermalState.WARM_SUSTAINED -> {
                    val canExitWarm = allPresentBelow(
                        headroom = h, headroomLimit = HEADROOM_WARM_EXIT,
                        temp = t, tempLimit = TEMP_WARM_EXIT,
                        status = s, maxAllowedStatus = STATUS_NONE
                    )
                    if (canExitWarm) ThermalState.COOL else ThermalState.WARM_SUSTAINED
                }

                ThermalState.HOT_PACING -> {
                    val canExitHot = allPresentBelow(
                        headroom = h, headroomLimit = HEADROOM_HOT_EXIT,
                        temp = t, tempLimit = TEMP_HOT_EXIT,
                        status = s, maxAllowedStatus = STATUS_LIGHT
                    )
                    if (!canExitHot) {
                        ThermalState.HOT_PACING
                    } else {
                        // Also check if already cooled all the way to COOL
                        val canExitWarm = allPresentBelow(
                            headroom = h, headroomLimit = HEADROOM_WARM_EXIT,
                            temp = t, tempLimit = TEMP_WARM_EXIT,
                            status = s, maxAllowedStatus = STATUS_NONE
                        )
                        if (canExitWarm) ThermalState.COOL else ThermalState.WARM_SUSTAINED
                    }
                }

                ThermalState.CRITICAL_COOLDOWN -> {
                    val canExitCritical = allPresentBelow(
                        headroom = h, headroomLimit = HEADROOM_CRITICAL_EXIT,
                        temp = t, tempLimit = TEMP_CRITICAL_EXIT,
                        status = s, maxAllowedStatus = STATUS_MODERATE
                    )
                    if (!canExitCritical) {
                        ThermalState.CRITICAL_COOLDOWN
                    } else {
                        val canExitHot = allPresentBelow(
                            headroom = h, headroomLimit = HEADROOM_HOT_EXIT,
                            temp = t, tempLimit = TEMP_HOT_EXIT,
                            status = s, maxAllowedStatus = STATUS_LIGHT
                        )
                        if (!canExitHot) {
                            ThermalState.HOT_PACING
                        } else {
                            val canExitWarm = allPresentBelow(
                                headroom = h, headroomLimit = HEADROOM_WARM_EXIT,
                                temp = t, tempLimit = TEMP_WARM_EXIT,
                                status = s, maxAllowedStatus = STATUS_NONE
                            )
                            if (canExitWarm) ThermalState.COOL else ThermalState.WARM_SUSTAINED
                        }
                    }
                }
            }
        }

        private fun highestEntryState(h: Float?, t: Float?, s: Int?): ThermalState {
            if ((h != null && h >= HEADROOM_CRITICAL_ENTER) ||
                (t != null && t >= TEMP_CRITICAL_ENTER) ||
                (s != null && s >= STATUS_SEVERE)
            ) {
                return ThermalState.CRITICAL_COOLDOWN
            }
            if ((h != null && h >= HEADROOM_HOT_ENTER) ||
                (t != null && t >= TEMP_HOT_ENTER) ||
                (s != null && s >= STATUS_MODERATE)
            ) {
                return ThermalState.HOT_PACING
            }
            if ((h != null && h >= HEADROOM_WARM_ENTER) ||
                (t != null && t >= TEMP_WARM_ENTER) ||
                (s != null && s >= STATUS_LIGHT)
            ) {
                return ThermalState.WARM_SUSTAINED
            }
            return ThermalState.COOL
        }

        private fun allPresentBelow(
            headroom: Float?,
            headroomLimit: Float,
            temp: Float?,
            tempLimit: Float,
            status: Int?,
            maxAllowedStatus: Int
        ): Boolean {
            if (headroom == null && temp == null && status == null) return false
            if (headroom != null && headroom >= headroomLimit) return false
            if (temp != null && temp >= tempLimit) return false
            if (status != null && status > maxAllowedStatus) return false
            return true
        }
    }

    private val _snapshot = MutableStateFlow(ThermalSnapshot())
    val snapshot: StateFlow<ThermalSnapshot> = _snapshot.asStateFlow()

    val currentState: ThermalState
        get() = _snapshot.value.state

    private var powerManager: PowerManager? = null
    private var thermalStatusListener: Any? = null
    private var lastHeadroomPollMs: Long = 0L
    private var cachedHeadroom: Float? = null
    private var lastThermalStatus: Int = STATUS_NONE
    private var started: Boolean = false

    fun start() {
        if (started) return
        val ctx = context?.applicationContext ?: return
        powerManager = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        started = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = powerManager
            if (pm != null) {
                lastThermalStatus = runCatching { pm.currentThermalStatus }.getOrDefault(STATUS_NONE)
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    lastThermalStatus = status
                    val tempC = readBatteryTemperatureC(ctx)
                    applyReading(
                        ThermalReading(
                            headroom = readHeadroomThrottled(pm),
                            temperatureC = tempC,
                            thermalStatus = status
                        )
                    )
                }
                thermalStatusListener = listener
                runCatching { pm.addThermalStatusListener(listener) }
                    .onFailure { Log.w(TAG, "Could not register thermal status listener", it) }
            }
        }

        pollNow()
    }

    fun stop() {
        if (!started) return
        started = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = powerManager
            val listener = thermalStatusListener as? PowerManager.OnThermalStatusChangedListener
            if (pm != null && listener != null) {
                runCatching { pm.removeThermalStatusListener(listener) }
            }
        }
        thermalStatusListener = null
    }

    fun pollNow(): ThermalSnapshot {
        val ctx = context?.applicationContext
        val pm = powerManager ?: ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null) powerManager = pm

        val headroom = if (pm != null) readHeadroomThrottled(pm) else cachedHeadroom
        val status = if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { pm.currentThermalStatus }.getOrDefault(lastThermalStatus)
        } else {
            null
        }
        if (status != null) lastThermalStatus = status
        val tempC = if (ctx != null) readBatteryTemperatureC(ctx) else _snapshot.value.temperatureC

        return applyReading(
            ThermalReading(
                headroom = headroom,
                temperatureC = tempC,
                thermalStatus = status
            )
        )
    }

    /**
     * Applies a thermal reading through the hysteresis engine and updates the StateFlow.
     */
    fun applyReading(reading: ThermalReading): ThermalSnapshot {
        val prev = _snapshot.value
        val nextState = evaluateTransition(prev.state, reading)
        val next = ThermalSnapshot(
            state = nextState,
            headroom = reading.headroom?.takeIf { !it.isNaN() } ?: prev.headroom,
            temperatureC = reading.temperatureC?.takeIf { !it.isNaN() } ?: prev.temperatureC,
            thermalStatus = reading.thermalStatus ?: prev.thermalStatus,
            interSectionPauseMs = nextState.interSectionPauseMs,
            timestampMs = reading.timestampMs
        )
        _snapshot.value = next
        if (nextState != prev.state) {
            Log.i(
                TAG,
                "Thermal transition ${prev.state} -> $nextState " +
                    "(headroom=${next.headroom}, temp=${next.temperatureC}C, status=${next.thermalStatus})"
            )
            onStateChanged(next)
        }
        return next
    }

    private fun readHeadroomThrottled(pm: PowerManager): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val now = System.currentTimeMillis()
        if (cachedHeadroom != null && (now - lastHeadroomPollMs) < HEADROOM_MIN_POLL_INTERVAL_MS) {
            return cachedHeadroom
        }
        lastHeadroomPollMs = now
        val value = runCatching { pm.getThermalHeadroom(10) }.getOrDefault(Float.NaN)
        if (!value.isNaN() && value >= 0f) {
            cachedHeadroom = value
        }
        return cachedHeadroom
    }

    private fun readBatteryTemperatureC(ctx: Context): Float? {
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?: Int.MIN_VALUE
            if (tenths != Int.MIN_VALUE && tenths > 0) tenths / 10.0f else null
        }.getOrNull()
    }
}
