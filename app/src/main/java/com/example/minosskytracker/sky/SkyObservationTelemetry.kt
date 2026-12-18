package com.example.minosskytracker.sky

import com.example.minosskytracker.ai.CocoLabels
import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackedObject
import com.example.minosskytracker.tracking.UNKNOWN_CLASS_LABEL
import java.util.Locale

/** Read-only numbers for the Sky Observation panel and diagnostic logs. */
data class SkyTelemetry(
    val active: Boolean = false,
    /** Fresh CONFIRMED targets only. Coasting predictions are counted separately. */
    val confirmedTargets: Int = 0,
    val airplaneCount: Int = 0,
    val birdCount: Int = 0,
    /** Confirmed AI tracks whose stable label is UNKNOWN. */
    val unknownMovingCount: Int = 0,
    val otherConfirmedCount: Int = 0,
    /** Amber COASTING predictions. These are not fresh detections. */
    val predictedTargets: Int = 0,
    /** Separate motion-only regions that do not overlap an AI track. */
    val unclassifiedMotionCount: Int = 0,
    val selectedTrackId: Long? = null,
    val selectedStatus: String = "IDLE",
    val selectedObserved: Boolean = false,
    val selectedPredicted: Boolean = false,
    val selectedLabel: String? = null,
    val selectedClassStable: Boolean = false,
    val selectedConfidence: Float = 0f,
    val selectedDirectionDegrees: Float? = null,
    val selectedDurationMs: Long = 0L,
    val selectedLastObservedAgeMs: Long = 0L
)

/** Builds Sky Observation telemetry without changing tracking state. */
object SkyObservationTelemetry {
    private val AIRPLANE_LABEL = CocoLabels.displayName(SkyObservationPolicy.AIRPLANE_CLASS_ID)
    private val BIRD_LABEL = CocoLabels.displayName(SkyObservationPolicy.BIRD_CLASS_ID)

    fun summarize(
        mode: ObservationMode,
        tracks: List<TrackedObject>,
        unclassifiedMotion: List<MotionDetection>,
        selectedTrackId: Long?,
        nowMs: Long,
        framesFresh: Boolean = true
    ): SkyTelemetry {
        val displayable = if (framesFresh) {
            tracks.asSequence()
                .filter { it.isOverlayVisible }
                .distinctBy { it.id }
                .toList()
        } else {
            emptyList()
        }
        val observed = displayable.filter { it.status == TrackStatus.CONFIRMED }
        val predicted = displayable.filter { it.status == TrackStatus.COASTING }
        val airplane = observed.count { it.label == AIRPLANE_LABEL }
        val bird = observed.count { it.label == BIRD_LABEL }
        val unknown = observed.count { it.label == UNKNOWN_CLASS_LABEL }
        val other = (observed.size - airplane - bird - unknown).coerceAtLeast(0)

        val selected = selectedTrackId?.let { id -> tracks.firstOrNull { it.id == id } }
        val status = when {
            selectedTrackId == null || selected == null -> "IDLE"
            selected.cameraStale -> "LOCKED / STALE"
            selected.status == TrackStatus.CONFIRMED -> "LOCKED / OBSERVED"
            selected.status == TrackStatus.COASTING -> "LOCKED / PREDICTED"
            selected.status == TrackStatus.LOST || selected.status == TrackStatus.EXPIRED ->
                "LOCKED / LOST"
            selected.status == TrackStatus.TENTATIVE -> "LOCKED / TENTATIVE"
            else -> "LOCKED"
        }
        val observedNow = framesFresh &&
            selected != null &&
            selected.status == TrackStatus.CONFIRMED &&
            !selected.cameraStale &&
            selected.isOverlayVisible
        val predictedNow = framesFresh &&
            selected != null &&
            selected.isPredicted &&
            selected.isOverlayVisible
        val durationMs = if (selected != null) {
            (nowMs - selected.firstSeenMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val observedAgeMs = if (selected != null) {
            (nowMs - selected.lastObservationMs).coerceAtLeast(0L)
        } else {
            0L
        }

        return SkyTelemetry(
            active = mode == ObservationMode.SKY,
            confirmedTargets = observed.size,
            airplaneCount = airplane,
            birdCount = bird,
            unknownMovingCount = unknown,
            otherConfirmedCount = other,
            predictedTargets = predicted.size,
            unclassifiedMotionCount = if (framesFresh) unclassifiedMotion.size else 0,
            selectedTrackId = selectedTrackId,
            selectedStatus = status,
            selectedObserved = observedNow,
            selectedPredicted = predictedNow,
            selectedLabel = selected?.label,
            selectedClassStable = selected?.classStable == true,
            selectedConfidence = selected?.confidence ?: 0f,
            selectedDirectionDegrees = selected?.directionDegrees,
            selectedDurationMs = durationMs,
            selectedLastObservedAgeMs = observedAgeMs
        )
    }

    /** Screen-relative movement direction. 0 degrees is right, 90 is down. */
    fun formatDirection(degrees: Float?): String {
        if (degrees == null || !degrees.isFinite()) return "UNCLEAR"
        val d = ((degrees % 360f) + 360f) % 360f
        return when {
            d < 22.5f || d >= 337.5f -> "RIGHT"
            d < 67.5f -> "DOWN-RIGHT"
            d < 112.5f -> "DOWN"
            d < 157.5f -> "DOWN-LEFT"
            d < 202.5f -> "LEFT"
            d < 247.5f -> "UP-LEFT"
            d < 292.5f -> "UP"
            else -> "UP-RIGHT"
        }
    }

    fun formatSeconds(ms: Long): String =
        String.format(Locale.US, "%.1f s", ms.coerceAtLeast(0L) / 1000f)
}
