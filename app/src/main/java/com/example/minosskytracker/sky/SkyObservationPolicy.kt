package com.example.minosskytracker.sky

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Selectable observation profile. GENERAL preserves the existing Phase 2C behaviour. */
enum class ObservationMode(val label: String) {
    GENERAL("GENERAL"),
    SKY("SKY")
}

/**
 * Decoder settings for one observation mode. GENERAL uses the original Phase 2C values.
 * SKY keeps the same YOLOv8n model but accepts smaller boxes and lower scores for
 * AIRPLANE/BIRD, prioritises those two classes, and suppresses near-duplicate boxes.
 */
data class DetectionProfile(
    val confidenceThreshold: Float = 0.35f,
    val priorityClassIds: Set<Int> = emptySet(),
    val priorityConfidenceThreshold: Float = 0.35f,
    val priorityScoreBonus: Float = 0f,
    val minBoxSizeNorm: Float = 0.006f,
    val iouThreshold: Float = 0.45f,
    val crossClassIouThreshold: Float = 0.85f,
    val duplicateCenterFactor: Float = 0f,
    val duplicateMaxDistanceNorm: Float = 0f,
    val duplicateSizeRatioLimit: Float = 2.5f,
    val maxDetections: Int = 20
)

/**
 * Sky Observation mode policy. It never replaces or reloads the YOLOv8n model.
 *
 * Tiled 2x2 inference was investigated for tiny objects, but the ONNX input is fixed
 * at 640x640 and four tiles need four extra model passes. It is NOT enabled: no
 * physical phone was available to measure that cost, and the policy keeps one
 * inference per AI slot so the preview and tracking cadence stay unchanged.
 */
object SkyObservationPolicy {
    const val AIRPLANE_CLASS_ID = 4
    const val BIRD_CLASS_ID = 14
    val PRIORITY_CLASS_IDS: Set<Int> = setOf(AIRPLANE_CLASS_ID, BIRD_CLASS_ID)

    const val SKY_PRIORITY_CONFIDENCE_THRESHOLD = 0.20f
    const val SKY_PRIORITY_SCORE_BONUS = 0.10f
    const val SKY_MIN_BOX_SIZE_NORM = 0.0025f
    const val SKY_CROSS_CLASS_IOU_THRESHOLD = 0.80f
    const val SKY_MAX_DETECTIONS = 24

    const val SKY_DUPLICATE_CENTER_FACTOR = 0.80f
    const val SKY_DUPLICATE_MAX_DISTANCE_NORM = 0.015f
    const val SKY_DUPLICATE_SIZE_RATIO = 2.5f

    /** Lower class-stability confidence for AIRPLANE/BIRD only; other classes stay at 0.50. */
    const val SKY_PRIORITY_MIN_CLASS_CONFIDENCE = 0.30f
    const val SKY_PRIORITY_CLASS_ESTABLISH_OBSERVATIONS = 3
    const val SKY_PRIORITY_CLASS_SWITCH_OBSERVATIONS = 4

    /** Noise limits for separate motion-only regions in Sky mode. */
    const val SKY_MIN_MOTION_CONFIDENCE = 0.20f
    const val SKY_MIN_MOTION_MAGNITUDE = 10f

    val GENERAL_PROFILE = DetectionProfile()

    val SKY_PROFILE = DetectionProfile(
        confidenceThreshold = 0.35f,
        priorityClassIds = PRIORITY_CLASS_IDS,
        priorityConfidenceThreshold = SKY_PRIORITY_CONFIDENCE_THRESHOLD,
        priorityScoreBonus = SKY_PRIORITY_SCORE_BONUS,
        minBoxSizeNorm = SKY_MIN_BOX_SIZE_NORM,
        iouThreshold = 0.45f,
        crossClassIouThreshold = SKY_CROSS_CLASS_IOU_THRESHOLD,
        duplicateCenterFactor = SKY_DUPLICATE_CENTER_FACTOR,
        duplicateMaxDistanceNorm = SKY_DUPLICATE_MAX_DISTANCE_NORM,
        duplicateSizeRatioLimit = SKY_DUPLICATE_SIZE_RATIO,
        maxDetections = SKY_MAX_DETECTIONS
    )

    fun profileFor(mode: ObservationMode): DetectionProfile = when (mode) {
        ObservationMode.GENERAL -> GENERAL_PROFILE
        ObservationMode.SKY -> SKY_PROFILE
    }

    fun isPriorityClass(classId: Int?): Boolean = classId != null && classId in PRIORITY_CLASS_IDS

    /**
     * Minimum mean confidence needed to establish or keep a class label. Sky mode
     * lowers it only for AIRPLANE and BIRD, so weak non-sky labels still become UNKNOWN.
     */
    fun minStableClassConfidence(
        mode: ObservationMode,
        classId: Int?,
        generalThreshold: Float
    ): Float {
        return if (mode == ObservationMode.SKY && isPriorityClass(classId)) {
            SKY_PRIORITY_MIN_CLASS_CONFIDENCE
        } else {
            generalThreshold
        }
    }
}

/**
 * Shared near-duplicate check for small sky detections. Two boxes of the same class
 * that sit almost on top of each other and have similar size describe one object.
 * The radius uses frame-height units so it is independent of image width.
 */
object SkyDuplicatePolicy {
    fun areDuplicateBoxes(
        classIdA: Int?,
        centerAX: Float,
        centerAY: Float,
        widthA: Float,
        heightA: Float,
        classIdB: Int?,
        centerBX: Float,
        centerBY: Float,
        widthB: Float,
        heightB: Float,
        frameAspect: Float,
        centerFactor: Float,
        maxDistanceNorm: Float,
        sizeRatioLimit: Float
    ): Boolean {
        if (centerFactor <= 0f && maxDistanceNorm <= 0f) return false
        if (classIdA == null || classIdB == null || classIdA != classIdB) return false
        val aspect = if (frameAspect.isFinite() && frameAspect > 0f) frameAspect else 1f
        val maxA = max(widthA * aspect, heightA)
        val maxB = max(widthB * aspect, heightB)
        val minDim = min(maxA, maxB)
        if (minDim <= 1e-6f) return false
        val ratio = max(maxA, maxB) / minDim
        if (ratio > sizeRatioLimit) return false
        val radius = max(maxDistanceNorm, centerFactor * max(maxA, maxB))
        val dx = (centerAX - centerBX) * aspect
        val dy = centerAY - centerBY
        return hypot(dx, dy) <= radius
    }
}
