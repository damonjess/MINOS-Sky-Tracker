package com.example.minosskytracker.tracking

import com.example.minosskytracker.sky.SkyObservationPolicy
import kotlin.math.hypot

/** Displayed class when a detection does not have a stable, consistent class. */
const val UNKNOWN_CLASS_LABEL = "UNKNOWN"

/**
 * Maximum age of the last real detection for a track to count as freshly observed.
 * It matches the coast window: after this age a projected box is shown as a prediction.
 */
const val FRESH_OBSERVATION_MS = 1200L

/** Common view of a detection that the tracker can associate with a track. */
interface TrackObservation {
    val centerX: Float
    val centerY: Float
    val widthNorm: Float
    val heightNorm: Float
    val confidence: Float
    /** COCO class id for AI detections, or null for motion-only detections. */
    val classId: Int?
    /** Display label for AI detections, or null for motion-only detections. */
    val label: String?
}

/** One AI object detection ready for the tracker. */
data class TrackDetection(
    override val centerX: Float,
    override val centerY: Float,
    override val widthNorm: Float,
    override val heightNorm: Float,
    override val confidence: Float,
    override val classId: Int? = null,
    override val label: String? = null
) : TrackObservation

/** Lifecycle states of a persistent track. */
enum class TrackStatus {
    /** Newly detected, not yet confirmed. Never drawn as a target. */
    TENTATIVE,

    /** Confirmed and observed in the latest frame. Drawn as a solid box. */
    CONFIRMED,

    /** Temporarily missed, still predicted by the Kalman filter. Drawn as a dashed box. */
    COASTING,

    /** Missing for too long; no longer drawn, kept until the expiry timeout. */
    LOST,

    /** Removed from active tracking. */
    EXPIRED
}

/** One point of a target's observed movement history (normalised frame coordinates). */
data class TrackPoint(val x: Float, val y: Float)

/** Structured tracker event for the local Phase 2E field-test log. */
enum class TrackingEventType(val csvName: String) {
    CREATED("created"),
    CONFIRMED("confirmed"),
    DROPPED_TENTATIVE("dropped_tentative"),
    COASTING("coasting"),
    REACQUIRED("reacquired"),
    LOST("lost"),
    EXPIRED("expired"),
    SUPPRESSED_DUPLICATE("suppressed_duplicate"),
    LOCK_ACQUIRED("lock_acquired"),
    LOCK_RELEASED("lock_released"),
    LOCK_LOST("lock_lost"),
    CAMERA_MOTION_SIGNIFICANT("camera_motion_significant"),
    CAMERA_MOTION_SETTLED("camera_motion_settled"),
    CAMERA_MOTION_RESET("camera_motion_reset"),
    TRACKS_RESET("tracks_reset")
}

/** One tracker state change, stamped with tracker elapsed-realtime [nowMs]. */
data class TrackingEvent(
    val type: TrackingEventType,
    val nowMs: Long,
    val trackId: Long? = null,
    val detail: String = ""
)

/**
 * Immutable snapshot of one tracked object for the UI and tests.
 *
 * [centerX]/[centerY] and the box size are the smoothed current estimate. While
 * [status] is [TrackStatus.COASTING] these are predicted values, NOT a fresh
 * observation: use [lastObservedCenterX]/[lastObservedCenterY] and
 * [lastObservationMs] to see the last real detection.
 */
data class TrackedObject(
    val id: Long,
    val status: TrackStatus,
    val centerX: Float,
    val centerY: Float,
    val previousCenterX: Float,
    val previousCenterY: Float,
    val widthNorm: Float,
    val heightNorm: Float,
    /** Estimated velocity in normalised frame widths per second. */
    val velocityX: Float,
    /** Estimated velocity in normalised frame heights per second. */
    val velocityY: Float,
    /** 0 = right, 90 = down in screen coordinates. Null when the motion is unclear. */
    val directionDegrees: Float?,
    /** Elapsed-realtime timestamp of the last real observation. */
    val lastObservationMs: Long,
    val firstSeenMs: Long,
    /** Number of frames where a real detection was associated with this track. */
    val observationCount: Int,
    /** Number of frames where no detection was associated with this track. */
    val missedObservations: Int,
    val consecutiveMissed: Int,
    val confidence: Float,
    /** COCO class id for AI tracks, or null for motion-only tracks. */
    val classId: Int? = null,
    /** Display label for AI tracks (for example BOTTLE), or null for motion-only tracks. */
    val label: String? = null,
    /** History of smoothed positions recorded only on real observations. */
    val trail: List<TrackPoint>,
    val lastObservedCenterX: Float,
    val lastObservedCenterY: Float,
    val lastObservedWidthNorm: Float,
    val lastObservedHeightNorm: Float,
    /** True when this track came from an AI detection, even if its class is UNKNOWN. */
    val aiOrigin: Boolean = classId != null,
    /** True when the displayed class was confirmed by consistent observations. */
    val classStable: Boolean = classId != null && aiOrigin,
    /** Share of recent class observations that agree with the displayed class. */
    val classAgreement: Float = if (classId != null && aiOrigin) 1f else 0f,
    /** Latest raw class id from the model, kept for diagnostics. */
    val rawClassId: Int? = classId,
    /** Latest raw class label from the model, kept for diagnostics. */
    val rawLabel: String? = label,
    /** Latest raw model confidence before smoothing, kept for diagnostics. */
    val rawConfidence: Float = confidence,
    /** True when substantial camera movement invalidated this track's old coordinates. */
    val cameraStale: Boolean = false,
    /** Elapsed time since the track was first seen, filled by tracker snapshots. */
    val ageMs: Long = 0L,
    /** Elapsed time since [lastObservationMs], filled by tracker snapshots. */
    val lastObservationAgeMs: Long = 0L
) {
    /** Speed in normalised frame units per second (root sum of squares of velocity). */
    val speedPerSecond: Float get() = hypot(velocityX, velocityY)

    /** True when the box is a prediction (coasting or stale), not a fresh observation. */
    val isPredicted: Boolean
        get() = status == TrackStatus.COASTING ||
            (status == TrackStatus.CONFIRMED && !isObserved)

    /**
     * True only when the box is backed by a fresh observation: CONFIRMED, not missing
     * since the last processed frame, not camera-stale, and last seen within
     * [FRESH_OBSERVATION_MS]. A projected box after an AI stall is NOT observed.
     */
    val isObserved: Boolean
        get() = status == TrackStatus.CONFIRMED &&
            consecutiveMissed == 0 &&
            !cameraStale &&
            lastObservationAgeMs <= FRESH_OBSERVATION_MS

    /** True when this track came from an AI detection, not a Phase 2A motion region. */
    val isAiTrack: Boolean
        get() = aiOrigin && !label.isNullOrBlank()

    /** Confirmed AI targets and coasting predictions are shown; tentative and lost are not. */
    val isDisplayable: Boolean
        get() = status == TrackStatus.CONFIRMED || status == TrackStatus.COASTING

    /** Drawable AI overlay: fresh or trustworthy prediction, hidden while camera is moving. */
    val isOverlayVisible: Boolean
        get() = isDisplayable && isAiTrack && !cameraStale
}

/** Tunable thresholds for confirmation, association, coasting, expiry and target lock. */
data class TrackingConfig(
    // Confirmation: 3 observations inside the first 5 processed frames.
    val confirmHits: Int = 3,
    val confirmWindowFrames: Int = 5,
    val maxTentativeMisses: Int = 2,
    // Coasting (~1.2 s) and expiry (~2.6 s) without a fresh observation.
    // The coast window covers at least one missed AI frame, so the box stays visible
    // as a dashed prediction. The longer expiry lets a track survive a short
    // obstruction between AI frames and reacquire with the same ID.
    val coastMaxMs: Long = 1200L,
    val expireMs: Long = 2600L,
    // Association gates and costs, measured in frame-height units.
    val baseGateNorm: Float = 0.12f,
    val sizeGateFactor: Float = 0.60f,
    val gateGrowthPerSecond: Float = 0.06f,
    val maxGateNorm: Float = 0.40f,
    val maxAssociationCost: Float = 0.86f,
    val lostReacquirePenalty: Float = 0.22f,
    // Class consistency: a different class costs more, and a label only switches when
    // the new detection is clearly more confident than the track.
    val classMismatchPenalty: Float = 0.30f,
    val classSwitchConfidenceMargin: Float = 0.10f,
    // Class stability: a displayed class needs several consistent observations.
    val classHistorySize: Int = 6,
    val classEstablishObservations: Int = 3,
    val classSwitchObservations: Int = 4,
    val classMinSupportObservations: Int = 3,
    val classMinSupportRatio: Float = 0.65f,
    val minStableClassConfidence: Float = 0.50f,
    // Sky Observation mode: only AIRPLANE/BIRD use the lower class confidence limit.
    val skyPriorityMinClassConfidence: Float =
        SkyObservationPolicy.SKY_PRIORITY_MIN_CLASS_CONFIDENCE,
    // Sky Observation mode duplicate-track suppression (same class, close small boxes).
    val skyDuplicateCenterFactor: Float = SkyObservationPolicy.SKY_DUPLICATE_CENTER_FACTOR,
    val skyDuplicateMaxDistanceNorm: Float =
        SkyObservationPolicy.SKY_DUPLICATE_MAX_DISTANCE_NORM,
    val skyDuplicateSizeRatioLimit: Float = SkyObservationPolicy.SKY_DUPLICATE_SIZE_RATIO,
    // Sky Observation mode stationary-clutter gate before confirmation.
    val skyMinTrackMotionNorm: Float = SkyObservationPolicy.SKY_MIN_TRACK_MOTION_NORM,
    val skyStationaryDropMs: Long = SkyObservationPolicy.SKY_STATIONARY_DROP_MS,
    // Camera-motion awareness, in frame-height units per processed motion frame.
    val cameraMotionSingleNorm: Float = 0.022f,
    val cameraMotionAccumNorm: Float = 0.035f,
    val cameraMotionStopNorm: Float = 0.003f,
    val cameraMotionWindowMs: Long = 400L,
    val cameraMotionMinConfidence: Float = 0.20f,
    // Smoothing.
    val sizeSmoothingAlpha: Float = 0.35f,
    val confidenceSmoothingAlpha: Float = 0.35f,
    val minDetectionConfidence: Float = 0.06f,
    // Rendering limits.
    val maxTracks: Int = 24,
    val maxTentativeTracks: Int = 12,
    val maxNewTracksPerFrame: Int = 4,
    val maxTrailPoints: Int = 14,
    val trailMinStepNorm: Float = 0.006f,
    // Target lock around the centre reticle (frame-height units).
    val reticleRadiusNorm: Float = 0.12f,
    val minLockConfidence: Float = 0.12f,
    // Kalman filter.
    val processNoise: Float = KalmanTracker.DEFAULT_PROCESS_NOISE,
    val measurementNoise: Float = KalmanTracker.DEFAULT_MEASUREMENT_NOISE
)

/** Result of the tracker for one processed frame. */
data class TrackingFrameResult(
    /** All active, non-expired tracks (tentative, confirmed, coasting and lost). */
    val tracks: List<TrackedObject> = emptyList(),
    /** Confirmed active targets: CONFIRMED plus COASTING. Shown as TARGETS. */
    val confirmedTargetCount: Int = 0,
    val tentativeCount: Int = 0,
    val coastingCount: Int = 0,
    val lostCount: Int = 0,
    /** Tracks that reached EXPIRED and were removed on this frame. */
    val expiredTrackIds: List<Long> = emptyList(),
    val selectedTrackId: Long? = null,
    /** Set on the frame where an automatic lock release happened because the target was lost. */
    val lockLostTrackId: Long? = null
)

/** Outcome of pressing CAPTURE TARGET / RELEASE TARGET. */
sealed class TargetLockOutcome {
    data class Locked(val trackId: Long) : TargetLockOutcome()
    data class Released(val trackId: Long) : TargetLockOutcome()
    object NoTarget : TargetLockOutcome()
}

/** What the tracker did after one camera-motion measurement. */
data class CameraMotionOutcome(
    /** True when movement was large enough to make old predictions unreliable. */
    val significant: Boolean = false,
    /** True when live tracks were shifted by a reliable camera-shift estimate. */
    val compensated: Boolean = false,
    /** True when movement could not be compensated and all old tracks were cleared. */
    val tracksReset: Boolean = false,
    /** Previously locked track ID released by this reset, or null. */
    val releasedTrackId: Long? = null
)
