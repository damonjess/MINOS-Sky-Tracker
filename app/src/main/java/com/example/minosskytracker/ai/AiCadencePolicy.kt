package com.example.minosskytracker.ai

/**
 * Chooses the next AI inference interval from the measured AI work time
 * (input preparation + inference + decode).
 *
 * The interval grows when the work is slow, and shrinks when the work has enough
 * headroom inside the current interval. This keeps the AI cadence adaptive without
 * running the detector faster than the phone can sustain.
 */
object AiCadencePolicy {
    const val INITIAL_INTERVAL_MS = 250L
    const val MIN_INTERVAL_MS = 200L
    const val MAX_INTERVAL_MS = 600L

    private const val DECREASE_STEP_MS = 25L
    private const val INCREASE_STEP_MS = 50L
    private const val SLOW_WORK_MS = 220f
    private const val HEADROOM_FRACTION = 0.60f

    fun nextIntervalMs(currentIntervalMs: Long, totalAiMs: Float): Long {
        val current = currentIntervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        return when {
            totalAiMs > SLOW_WORK_MS ->
                (current + INCREASE_STEP_MS).coerceAtMost(MAX_INTERVAL_MS)
            totalAiMs < current * HEADROOM_FRACTION ->
                (current - DECREASE_STEP_MS).coerceAtLeast(MIN_INTERVAL_MS)
            else -> current
        }
    }
}
