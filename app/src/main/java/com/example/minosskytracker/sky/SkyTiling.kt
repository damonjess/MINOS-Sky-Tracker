package com.example.minosskytracker.sky

import com.example.minosskytracker.ai.AiDetection
import kotlin.math.max
import kotlin.math.min

/** One tile of the upright frame, in normalised full-frame coordinates. */
data class SkyTile(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

/**
 * Geometry and merge rules for a 2x2 overlapping tile layout.
 *
 * This is a tested evaluation aid, NOT part of the live detection pipeline:
 *  - the YOLOv8n ONNX model input is fixed at 640x640, so tiled detection needs one
 *    model pass per tile (four passes for 2x2);
 *  - on the test phone a single pass measured about 123 ms inference, 40 ms decode
 *    and 43 ms preparation at 2.5-2.9 AI FPS. Four passes would multiply AI work by
 *    about four and lower the AI cadence;
 *  - no real-sky comparison showed a detection gain that justifies that cost.
 *
 * Sky mode therefore keeps one 640x640 pass per AI slot.
 */
object SkyTiling {
    const val GRID = 2
    /** Interior overlap as a fraction of the base tile (a quarter of 0.5 = 0.125). */
    const val DEFAULT_OVERLAP_FRACTION = 0.25f

    /** Build the GRID x GRID tile list. Only interior edges overlap. */
    fun plan(overlapFraction: Float = DEFAULT_OVERLAP_FRACTION): List<SkyTile> {
        val base = 1f / GRID
        val overlap = base * overlapFraction.coerceIn(0f, 0.45f)
        val tiles = ArrayList<SkyTile>(GRID * GRID)
        for (row in 0 until GRID) {
            for (col in 0 until GRID) {
                val left = (col * base - if (col > 0) overlap else 0f).coerceAtLeast(0f)
                val top = (row * base - if (row > 0) overlap else 0f).coerceAtLeast(0f)
                val right = ((col + 1) * base + if (col < GRID - 1) overlap else 0f)
                    .coerceAtMost(1f)
                val bottom = ((row + 1) * base + if (row < GRID - 1) overlap else 0f)
                    .coerceAtMost(1f)
                tiles.add(SkyTile(left, top, right, bottom))
            }
        }
        return tiles
    }

    /** Map tile-normalised detections (as decoded for one tile) back to the full frame. */
    fun mapDetections(tile: SkyTile, detections: List<AiDetection>): List<AiDetection> {
        if (detections.isEmpty()) return emptyList()
        return detections.map { d ->
            AiDetection(
                classId = d.classId,
                label = d.label,
                confidence = d.confidence,
                left = (tile.left + d.left * tile.width).coerceIn(0f, 1f),
                top = (tile.top + d.top * tile.height).coerceIn(0f, 1f),
                right = (tile.left + d.right * tile.width).coerceIn(0f, 1f),
                bottom = (tile.top + d.bottom * tile.height).coerceIn(0f, 1f)
            )
        }
    }

    /**
     * Merge full-frame detections from overlapping tiles. Higher-priority and
     * higher-confidence boxes win; near-duplicates inside an overlap zone are removed
     * with the same rules as the single-pass Sky decoder.
     */
    fun mergeDetections(
        detections: List<AiDetection>,
        frameAspect: Float,
        profile: DetectionProfile = SkyObservationPolicy.SKY_PROFILE
    ): List<AiDetection> {
        if (detections.isEmpty()) return emptyList()
        val sorted = detections.sortedWith(
            compareByDescending<AiDetection> {
                it.confidence +
                    if (it.classId in profile.priorityClassIds) profile.priorityScoreBonus else 0f
            }.thenByDescending { it.confidence }
        )
        val kept = ArrayList<AiDetection>(min(sorted.size, profile.maxDetections))
        for (candidate in sorted) {
            var duplicate = false
            for (k in kept) {
                val overlap = iou(candidate, k)
                if (candidate.classId == k.classId) {
                    if (overlap > profile.iouThreshold) {
                        duplicate = true
                        break
                    }
                } else if (overlap > profile.crossClassIouThreshold) {
                    duplicate = true
                    break
                }
                val priorityPair = profile.mergePriorityCrossClassDuplicates &&
                    candidate.classId in profile.priorityClassIds &&
                    k.classId in profile.priorityClassIds
                if (SkyDuplicatePolicy.areDuplicateBoxes(
                        classIdA = candidate.classId,
                        centerAX = candidate.centerX,
                        centerAY = candidate.centerY,
                        widthA = candidate.widthNorm,
                        heightA = candidate.heightNorm,
                        classIdB = k.classId,
                        centerBX = k.centerX,
                        centerBY = k.centerY,
                        widthB = k.widthNorm,
                        heightB = k.heightNorm,
                        frameAspect = frameAspect,
                        centerFactor = profile.duplicateCenterFactor,
                        maxDistanceNorm = profile.duplicateMaxDistanceNorm,
                        sizeRatioLimit = profile.duplicateSizeRatioLimit,
                        allowCrossClass = priorityPair
                    )
                ) {
                    duplicate = true
                    break
                }
            }
            if (!duplicate) {
                kept.add(candidate)
                if (kept.size >= profile.maxDetections) break
            }
        }
        return kept
    }

    private fun iou(a: AiDetection, b: AiDetection): Float {
        val x1 = max(a.left, b.left)
        val y1 = max(a.top, b.top)
        val x2 = min(a.right, b.right)
        val y2 = min(a.bottom, b.bottom)
        val iw = x2 - x1
        val ih = y2 - y1
        if (iw <= 0f || ih <= 0f) return 0f
        val intersection = iw * ih
        val union = a.widthNorm * a.heightNorm + b.widthNorm * b.heightNorm - intersection
        return if (union <= 1e-9f) 0f else (intersection / union).coerceIn(0f, 1f)
    }
}
