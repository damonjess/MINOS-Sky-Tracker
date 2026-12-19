package com.example.minosskytracker

import com.example.minosskytracker.ai.AiCadencePolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase 2C adaptive AI inference interval policy tests. */
class AiCadencePolicyTest {

    @Test
    fun slowWorkIncreasesInterval() {
        assertEquals(300L, AiCadencePolicy.nextIntervalMs(250L, 300f))
    }

    @Test
    fun fastWorkDecreasesInterval() {
        assertEquals(575L, AiCadencePolicy.nextIntervalMs(600L, 180f))
    }

    @Test
    fun workInDeadBandHoldsInterval() {
        assertEquals(300L, AiCadencePolicy.nextIntervalMs(300L, 180f))
    }

    @Test
    fun intervalIsClampedToSupportedRange() {
        assertEquals(AiCadencePolicy.MIN_INTERVAL_MS, AiCadencePolicy.nextIntervalMs(200L, 50f))
        assertEquals(AiCadencePolicy.MAX_INTERVAL_MS, AiCadencePolicy.nextIntervalMs(600L, 400f))
    }

    @Test
    fun workNearMeasuredPhoneCostSettlesWithHeadroomInsteadOfMaxInterval() {
        // Measured Xiaomi AI work in Phase 2D was 215-230 ms (prep + inference + decode).
        // This work must not ratchet the interval to the 600 ms ceiling.
        var interval = 250L
        repeat(20) { interval = AiCadencePolicy.nextIntervalMs(interval, 225f) }
        assertEquals(350L, interval)

        var recovered = 600L
        repeat(20) { recovered = AiCadencePolicy.nextIntervalMs(recovered, 225f) }
        assertEquals(350L, recovered)
    }

    @Test
    fun measuredWorkSettlesAtSensibleCadence() {
        // 180 ms of AI work is typical on the Xiaomi phone. Starting from the slow
        // 600 ms interval, the policy must recover to about 300 ms (3.3 Hz).
        var interval = 600L
        repeat(20) { interval = AiCadencePolicy.nextIntervalMs(interval, 180f) }
        assertEquals(300L, interval)
    }
}
