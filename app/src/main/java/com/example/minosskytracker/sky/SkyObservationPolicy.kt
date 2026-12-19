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
    val maxDetections: Int = 20,
    /** Sky mode merges near-duplicate AIRPLANE/BIRD boxes that describe one object. */
    val mergePriorityCrossClassDuplicates: Boolean = false
)

/**
 * Sky Observation mode policy. It never replaces or reloads the YOLOv8n model.
 *
 * Tiled 2x2 inference was investigated for tiny objects, but the ONNX input is fixed
 * at 640x640, so four tiles need four model passes. On the test phone
 * (Xiaomi 2107113SG) one single pass measured about 123 ms inference, 40 ms decode and
 * 43 ms input preparation at 2.5-2.9 AI FPS. Tiling would roughly quadruple that AI
 * work and no real-sky detection gain was measured, so tiling is NOT enabled. The
 * tile geometry and merge rules are covered by [SkyTiling] and unit tests.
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
    /** The centre-radius duplicate rule applies to small sky boxes only (frame-height units). */
    const val SKY_DUPLICATE_MAX_BOX_DIM_NORM = 0.12f
    const val SKY_DUPLICATE_MAX_RADIUS_NORM = 0.05f

    /** Lower class-stability confidence for AIRPLANE/BIRD only; other classes stay at 0.50. */
    const val SKY_PRIORITY_MIN_CLASS_CONFIDENCE = 0.30f

    /**
     * A Sky mode AI track must move by this many frame-height units before confirmation.
     * This rejects static high-contrast clutter that YOLO keeps labelling.
     */
    const val SKY_MIN_TRACK_MOTION_NORM = 0.008f
    /** A stationary Sky mode tentative track is dropped after this time. */
    const val SKY_STATIONARY_DROP_MS = 2400L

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
        maxDetections = SKY_MAX_DETECTIONS,
        mergePriorityCrossClassDuplicates = true
    )

    fun profileFor(mode: ObservationMode): DetectionProfile = when (mode) {
        ObservationMode.GENERAL -> GENERAL_PROFILE
        ObservationMode.SKY -> SKY_PROFILE
    }

    fun isPriorityClass(classId: Int?): Boolean = classId != null && classId in PRIORITY_CLASS_IDS
}

/**
 * Shared near-duplicate check for small sky detections. Two small boxes with similar
 * size and nearly the same centre describe one object. The radius and box size are in
 * frame-height units, so the check is independent of image width. The centre-radius
 * rule is limited to small boxes with a capped radius, so two separate large objects
 * are left to standard IoU non-maximum suppression.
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
        sizeRatioLimit: Float,
        allowCrossClass: Boolean = false
    ): Boolean {
        if (centerFactor <= 0f && maxDistanceNorm <= 0f) return false
        if (classIdA == null || classIdB == null) return false
        if (!allowCrossClass && classIdA != classIdB) return false
        val aspect = if (frameAspect.isFinite() && frameAspect > 0f) frameAspect else 1f
        val maxA = max(widthA * aspect, heightA)
        val maxB = max(widthB * aspect, heightB)
        val maxDim = max(maxA, maxB)
        val minDim = min(maxA, maxB)
        if (minDim <= 1e-6f) return false
        val ratio = maxDim / minDim
        if (ratio > sizeRatioLimit) return false
        if (maxDim > SkyObservationPolicy.SKY_DUPLICATE_MAX_BOX_DIM_NORM) return false
        val radius = min(
            max(maxDistanceNorm, centerFactor * maxDim),
            SkyObservationPolicy.SKY_DUPLICATE_MAX_RADIUS_NORM
        )
        val dx = (centerAX - centerBX) * aspect
        val dy = centerAY - centerBY
        return hypot(dx, dy) <= radius
    }
}
