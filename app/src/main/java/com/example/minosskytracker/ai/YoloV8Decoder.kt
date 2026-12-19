package com.example.minosskytracker.ai

import com.example.minosskytracker.sky.DetectionProfile
import com.example.minosskytracker.sky.SkyDuplicatePolicy
import kotlin.math.max
import kotlin.math.min

/**
 * Decoder for the Ultralytics YOLOv8 detection head.
 *
 * Output layout: [1, 4 + numClasses, anchors] in row-major order.
 * Rows 0..3 are xc, yc, w, h in model-input pixels; rows 4.. are class scores.
 * The decoder filters by confidence, maps boxes through the letterbox transform,
 * and applies class-aware non-maximum suppression (plus high-overlap cross-class
 * suppression to remove duplicate boxes with different labels).
 *
 * A [DetectionProfile] can change thresholds per observation mode without reloading
 * the model. The no-profile overload keeps the original Phase 2C decoding behaviour.
 */
class YoloV8Decoder(
    private val inputSize: Int = 640,
    private val numClasses: Int = CocoLabels.names.size,
    private val confidenceThreshold: Float = 0.35f,
    private val iouThreshold: Float = 0.45f,
    private val crossClassIouThreshold: Float = 0.85f,
    private val minBoxSizeNorm: Float = 0.006f,
    private val maxDetections: Int = 20
) {
    private val rows = 4 + numClasses
    private val anchors = anchorsFor(inputSize)
    private val defaultProfile = DetectionProfile(
        confidenceThreshold = confidenceThreshold,
        priorityConfidenceThreshold = confidenceThreshold,
        minBoxSizeNorm = minBoxSizeNorm,
        iouThreshold = iouThreshold,
        crossClassIouThreshold = crossClassIouThreshold,
        maxDetections = maxDetections
    )

    private data class Candidate(
        val classId: Int,
        val confidence: Float,
        val box: NormalizedBox,
        val sortScore: Float
    )

    fun decode(output: FloatArray, transform: LetterboxTransform): List<AiDetection> =
        decode(output, transform, defaultProfile)

    fun decode(
        output: FloatArray,
        transform: LetterboxTransform,
        profile: DetectionProfile
    ): List<AiDetection> {
        if (output.size < rows * anchors) return emptyList()
        val candidates = ArrayList<Candidate>(32)
        val inputSizeF = inputSize.toFloat()
        for (c in 0 until anchors) {
            var bestScore = 0f
            var bestSortScore = 0f
            var bestClass = -1
            for (r in 4 until rows) {
                val score = output[r * anchors + c]
                if (!score.isFinite() || score <= 0f) continue
                val classId = r - 4
                val priority = classId in profile.priorityClassIds
                val threshold = if (priority) {
                    profile.priorityConfidenceThreshold
                } else {
                    profile.confidenceThreshold
                }
                if (score < threshold) continue
                val sortScore = score + if (priority) profile.priorityScoreBonus else 0f
                if (sortScore > bestSortScore ||
                    (sortScore == bestSortScore && score > bestScore)
                ) {
                    bestScore = score
                    bestSortScore = sortScore
                    bestClass = classId
                }
            }
            if (bestClass < 0) continue
            val xc = output[c]
            val yc = output[anchors + c]
            val w = output[2 * anchors + c]
            val h = output[3 * anchors + c]
            if (!xc.isFinite() || !yc.isFinite() || !w.isFinite() || !h.isFinite()) continue
            if (w <= 0f || h <= 0f) continue
            val x1 = (xc - w * 0.5f).coerceIn(0f, inputSizeF)
            val y1 = (yc - h * 0.5f).coerceIn(0f, inputSizeF)
            val x2 = (xc + w * 0.5f).coerceIn(0f, inputSizeF)
            val y2 = (yc + h * 0.5f).coerceIn(0f, inputSizeF)
            if (x2 <= x1 || y2 <= y1) continue
            val box = transform.mapBoxToSourceNormalized(x1, y1, x2, y2) ?: continue
            if (box.width < profile.minBoxSizeNorm || box.height < profile.minBoxSizeNorm) continue
            candidates.add(Candidate(bestClass, bestScore, box, bestSortScore))
        }
        if (candidates.isEmpty()) return emptyList()

        candidates.sortWith(
            compareByDescending<Candidate> { it.sortScore }
                .thenByDescending { it.confidence }
        )
        val aspect = if (transform.srcHeight > 0) {
            transform.srcWidth.toFloat() / transform.srcHeight
        } else {
            1f
        }
        val kept = ArrayList<Candidate>(min(profile.maxDetections, candidates.size))
        for (candidate in candidates) {
            var suppressed = false
            for (k in kept) {
                val overlap = iou(candidate.box, k.box)
                if (candidate.classId == k.classId) {
                    if (overlap > profile.iouThreshold) {
                        suppressed = true
                        break
                    }
                } else if (overlap > profile.crossClassIouThreshold) {
                    suppressed = true
                    break
                }
                // In Sky mode an AIRPLANE/BIRD label pair can describe one small object.
                val priorityPair = profile.mergePriorityCrossClassDuplicates &&
                    candidate.classId in profile.priorityClassIds &&
                    k.classId in profile.priorityClassIds
                if (SkyDuplicatePolicy.areDuplicateBoxes(
                        classIdA = candidate.classId,
                        centerAX = candidate.box.centerX,
                        centerAY = candidate.box.centerY,
                        widthA = candidate.box.width,
                        heightA = candidate.box.height,
                        classIdB = k.classId,
                        centerBX = k.box.centerX,
                        centerBY = k.box.centerY,
                        widthB = k.box.width,
                        heightB = k.box.height,
                        frameAspect = aspect,
                        centerFactor = profile.duplicateCenterFactor,
                        maxDistanceNorm = profile.duplicateMaxDistanceNorm,
                        sizeRatioLimit = profile.duplicateSizeRatioLimit,
                        allowCrossClass = priorityPair
                    )
                ) {
                    suppressed = true
                    break
                }
            }
            if (!suppressed) {
                kept.add(candidate)
                if (kept.size >= profile.maxDetections) break
            }
        }
        return kept.map { c ->
            AiDetection(
                classId = c.classId,
                label = CocoLabels.displayName(c.classId),
                confidence = c.confidence,
                left = c.box.left,
                top = c.box.top,
                right = c.box.right,
                bottom = c.box.bottom
            )
        }
    }

    private fun iou(a: NormalizedBox, b: NormalizedBox): Float {
        val x1 = max(a.left, b.left)
        val y1 = max(a.top, b.top)
        val x2 = min(a.right, b.right)
        val y2 = min(a.bottom, b.bottom)
        val iw = x2 - x1
        val ih = y2 - y1
        if (iw <= 0f || ih <= 0f) return 0f
        val intersection = iw * ih
        val union = a.width * a.height + b.width * b.height - intersection
        return if (union <= 1e-9f) 0f else (intersection / union).coerceIn(0f, 1f)
    }

    companion object {
        fun anchorsFor(inputSize: Int): Int {
            val s8 = inputSize / 8
            val s16 = inputSize / 16
            val s32 = inputSize / 32
            return s8 * s8 + s16 * s16 + s32 * s32
        }
    }
}
