package com.example.minosskytracker.ai

/**
 * Chooses the next AI inference interval from the measured AI work time
 * (input preparation + inference + decode).
 *
 * The interval grows when AI work uses more than [GROW_LOAD_FRACTION] of the current
 * interval, and shrinks when work fits under [HEADROOM_FRACTION] of it. A load check
 * relative to the current interval avoids the Phase 2D failure where work just over a
 * fixed 220 ms line pushed the interval to the 600 ms ceiling and kept it there.
 */
object AiCadencePolicy {
    const val INITIAL_INTERVAL_MS = 250L
    const val MIN_INTERVAL_MS = 200L
    const val MAX_INTERVAL_MS = 600L

    private const val DECREASE_STEP_MS = 25L
    private const val INCREASE_STEP_MS = 50L
    private const val GROW_LOAD_FRACTION = 0.70f
    private const val HEADROOM_FRACTION = 0.60f

    fun nextIntervalMs(currentIntervalMs: Long, totalAiMs: Float): Long {
        val current = currentIntervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        return when {
            totalAiMs > current * GROW_LOAD_FRACTION ->
                (current + INCREASE_STEP_MS).coerceAtMost(MAX_INTERVAL_MS)
            totalAiMs < current * HEADROOM_FRACTION ->
                (current - DECREASE_STEP_MS).coerceAtLeast(MIN_INTERVAL_MS)
            else -> current
        }
    }
}
