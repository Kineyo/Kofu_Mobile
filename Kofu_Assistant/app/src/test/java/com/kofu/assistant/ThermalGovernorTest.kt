package com.kofu.assistant

import com.kofu.assistant.service.ThermalGovernor
import com.kofu.assistant.service.ThermalReading
import com.kofu.assistant.service.ThermalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalGovernorTest {

    @Test
    fun `escalates across all 4 states by headroom, temperature, and status`() {
        // COOL -> WARM_SUSTAINED (>= 0.72 headroom or >= 38.0 C or LIGHT)
        assertEquals(
            ThermalState.WARM_SUSTAINED,
            ThermalGovernor.evaluateTransition(ThermalState.COOL, ThermalReading(headroom = 0.72f))
        )
        assertEquals(
            ThermalState.WARM_SUSTAINED,
            ThermalGovernor.evaluateTransition(ThermalState.COOL, ThermalReading(temperatureC = 38.0f))
        )
        assertEquals(
            ThermalState.WARM_SUSTAINED,
            ThermalGovernor.evaluateTransition(ThermalState.COOL, ThermalReading(thermalStatus = ThermalGovernor.STATUS_LIGHT))
        )

        // WARM_SUSTAINED -> HOT_PACING (>= 0.85 headroom or >= 40.5 C or MODERATE)
        assertEquals(
            ThermalState.HOT_PACING,
            ThermalGovernor.evaluateTransition(ThermalState.WARM_SUSTAINED, ThermalReading(headroom = 0.85f))
        )
        assertEquals(
            ThermalState.HOT_PACING,
            ThermalGovernor.evaluateTransition(ThermalState.WARM_SUSTAINED, ThermalReading(temperatureC = 40.5f))
        )
        assertEquals(
            ThermalState.HOT_PACING,
            ThermalGovernor.evaluateTransition(ThermalState.WARM_SUSTAINED, ThermalReading(thermalStatus = ThermalGovernor.STATUS_MODERATE))
        )

        // Direct jump COOL -> CRITICAL_COOLDOWN (>= 0.96 headroom or >= 43.0 C or SEVERE+)
        assertEquals(
            ThermalState.CRITICAL_COOLDOWN,
            ThermalGovernor.evaluateTransition(ThermalState.COOL, ThermalReading(headroom = 0.96f))
        )
        assertEquals(
            ThermalState.CRITICAL_COOLDOWN,
            ThermalGovernor.evaluateTransition(ThermalState.COOL, ThermalReading(temperatureC = 43.0f))
        )
        assertEquals(
            ThermalState.CRITICAL_COOLDOWN,
            ThermalGovernor.evaluateTransition(ThermalState.COOL, ThermalReading(thermalStatus = ThermalGovernor.STATUS_SEVERE))
        )
    }

    @Test
    fun `enforces hysteresis deadband preventing rapid oscillation`() {
        // In WARM_SUSTAINED: headroom 0.68 (< 0.72 enter, >= 0.62 exit) stays WARM_SUSTAINED
        assertEquals(
            ThermalState.WARM_SUSTAINED,
            ThermalGovernor.evaluateTransition(
                ThermalState.WARM_SUSTAINED,
                ThermalReading(headroom = 0.68f, temperatureC = 37.0f, thermalStatus = ThermalGovernor.STATUS_NONE)
            )
        )
        // Below exit (< 0.62 and < 36.5 C and NONE) returns to COOL
        assertEquals(
            ThermalState.COOL,
            ThermalGovernor.evaluateTransition(
                ThermalState.WARM_SUSTAINED,
                ThermalReading(headroom = 0.61f, temperatureC = 36.4f, thermalStatus = ThermalGovernor.STATUS_NONE)
            )
        )

        // In HOT_PACING: headroom 0.78 (< 0.85 enter, >= 0.75 exit) stays HOT_PACING
        assertEquals(
            ThermalState.HOT_PACING,
            ThermalGovernor.evaluateTransition(
                ThermalState.HOT_PACING,
                ThermalReading(headroom = 0.78f, temperatureC = 39.2f, thermalStatus = ThermalGovernor.STATUS_LIGHT)
            )
        )
        // Below HOT exit (< 0.75 and < 39.0 C) but above WARM exit steps down to WARM_SUSTAINED
        assertEquals(
            ThermalState.WARM_SUSTAINED,
            ThermalGovernor.evaluateTransition(
                ThermalState.HOT_PACING,
                ThermalReading(headroom = 0.70f, temperatureC = 37.5f, thermalStatus = ThermalGovernor.STATUS_LIGHT)
            )
        )

        // In CRITICAL_COOLDOWN: 0.82 headroom (>= 0.80 exit) stays CRITICAL_COOLDOWN
        assertEquals(
            ThermalState.CRITICAL_COOLDOWN,
            ThermalGovernor.evaluateTransition(
                ThermalState.CRITICAL_COOLDOWN,
                ThermalReading(headroom = 0.82f, temperatureC = 40.5f, thermalStatus = ThermalGovernor.STATUS_MODERATE)
            )
        )
        // Below CRITICAL exit (< 0.80 and < 40.0 C) steps down to HOT_PACING if still >= 0.75
        assertEquals(
            ThermalState.HOT_PACING,
            ThermalGovernor.evaluateTransition(
                ThermalState.CRITICAL_COOLDOWN,
                ThermalReading(headroom = 0.78f, temperatureC = 39.5f, thermalStatus = ThermalGovernor.STATUS_MODERATE)
            )
        )
    }

    @Test
    fun `thermal governor stateful applyReading invokes callback only on transitions and matches Section 6_2 params`() {
        val observed = mutableListOf<ThermalState>()
        val governor = ThermalGovernor(context = null) { snap -> observed.add(snap.state) }

        assertEquals(ThermalState.COOL, governor.currentState)
        assertTrue(ThermalState.COOL.allowPrimeCore)
        assertFalse(ThermalState.WARM_SUSTAINED.allowPrimeCore)
        assertFalse(ThermalState.HOT_PACING.allowPrimeCore)
        assertEquals(200L, ThermalState.COOL.interSectionPauseMs)
        assertEquals(1_000L, ThermalState.WARM_SUSTAINED.interSectionPauseMs)
        assertEquals(3_500L, ThermalState.HOT_PACING.interSectionPauseMs)
        assertTrue(ThermalState.CRITICAL_COOLDOWN.interSectionPauseMs in 15_000L..25_000L)

        governor.applyReading(ThermalReading(headroom = 0.74f, temperatureC = 38.5f))
        governor.applyReading(ThermalReading(headroom = 0.70f, temperatureC = 37.8f)) // hysteresis holds WARM
        governor.applyReading(ThermalReading(headroom = 0.97f, temperatureC = 43.2f))
        governor.applyReading(ThermalReading(headroom = 0.55f, temperatureC = 35.0f, thermalStatus = ThermalGovernor.STATUS_NONE))

        assertEquals(
            listOf(ThermalState.WARM_SUSTAINED, ThermalState.CRITICAL_COOLDOWN, ThermalState.COOL),
            observed
        )
    }
}
