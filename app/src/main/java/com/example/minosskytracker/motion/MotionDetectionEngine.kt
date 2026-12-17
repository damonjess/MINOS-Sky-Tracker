package com.example.minosskytracker.motion

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight native Kotlin motion detection engine.
 *
 * Pipeline:
 *  1. 3x3 Gaussian blur (separable) to reduce sensor noise.
 *  2. Global translation estimate by a subsampled frame-offset search (SAD).
 *  3. Compensate the previous frame with the estimated integer shift.
 *  4. Absolute difference against the previous frame and noise-adaptive threshold.
 *  5. Morphological opening (3x3 erode then dilate) to remove isolated noise.
 *  6. 8-connected component labelling for moving regions.
 *  7. Area rejection, bounding box, centre, motion magnitude, direction and confidence.
 *
 * All working arrays are allocated once per frame size. There are no bitmap allocations.
 */
class MotionDetectionEngine {

    private var width = 0
    private var height = 0

    private var prevBlur = IntArray(0)
    private var currBlur = IntArray(0)
    private var temp = IntArray(0)
    private var diff = IntArray(0)
    private var signed = IntArray(0)
    private var mask = ByteArray(0)
    private var morph = ByteArray(0)
    private var stack = IntArray(0)

    private val histogram = IntArray(256)
    private val sadBuffer = IntArray(1024)

    private var prevValid = false
    private var nextId = 1L

    /** Forget the previous frame, for example after a pause or camera restart. */
    fun resetPrevious() {
        prevValid = false
    }

    fun analyze(
        frame: GrayFrame,
        timestampMs: Long,
        sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM
    ): MotionFrameResult {
        val fw = frame.width
        val fh = frame.height
        if (fw < 8 || fh < 8 || frame.luma.size < fw * fh) {
            return MotionFrameResult(frameWidth = fw, frameHeight = fh)
        }
        if (fw != width || fh != height) {
            allocate(fw, fh)
            prevValid = false
        }
        val count = width * height
        blur(frame.luma, currBlur, temp, width, height)

        if (!prevValid) {
            System.arraycopy(currBlur, 0, prevBlur, 0, count)
            prevValid = true
            return MotionFrameResult(
                frameWidth = width,
                frameHeight = height,
                lowConfidence = false,
                stabilizationReliable = true,
                thresholdUsed = sensitivity.threshold
            )
        }

        try {
            val motion = estimateGlobalMotion(width, height)
            val shiftXNorm = if (motion.reliable) motion.dx / width else 0f
            val shiftYNorm = if (motion.reliable) motion.dy / height else 0f
            val contentShiftX = if (motion.reliable) -shiftXNorm else 0f
            val contentShiftY = if (motion.reliable) -shiftYNorm else 0f

            var dxI = 0
            var dyI = 0
            var shiftApplied = false
            if (motion.reliable && !motion.excessive) {
                dxI = motion.dx.roundToInt()
                dyI = motion.dy.roundToInt()
                shiftApplied = dxI != 0 || dyI != 0
            }

            // Signed difference: current minus previous (shifted by the global motion).
            for (y in 0 until height) {
                val row = y * width
                val srcY = y + dyI
                if (srcY < 0 || srcY >= height) {
                    for (x in 0 until width) {
                        signed[row + x] = 0
                        diff[row + x] = 0
                    }
                    continue
                }
                val srcRow = srcY * width
                for (x in 0 until width) {
                    val srcX = x + dxI
                    if (srcX < 0 || srcX >= width) {
                        signed[row + x] = 0
                        diff[row + x] = 0
                    } else {
                        val d = currBlur[row + x] - prevBlur[srcRow + srcX]
                        signed[row + x] = d
                        diff[row + x] = abs(d)
                    }
                }
            }

            // Noise floor from the median difference value.
            histogram.fill(0)
            for (i in 0 until count) histogram[diff[i]]++
            var cumulative = 0
            val half = count / 2
            var noiseMedian = 0
            for (v in 0..255) {
                cumulative += histogram[v]
                if (cumulative >= half) {
                    noiseMedian = v
                    break
                }
            }
            val threshold = max(sensitivity.threshold, noiseMedian * 3 + 2)

            for (i in 0 until count) {
                mask[i] = if (diff[i] > threshold) 1 else 0
            }

            // Morphological opening removes isolated noise pixels.
            erode(mask, morph, width, height)
            dilate(morph, mask, width, height)

            var maskedPixels = 0
            for (i in 0 until count) if (mask[i].toInt() != 0) maskedPixels++
            val motionPercent = (maskedPixels * 100f / count).coerceIn(0f, 100f)

            val lightingDisturbance = maskedPixels > count * 0.40f
            val lowConfidence = !motion.reliable ||
                motion.excessive ||
                lightingDisturbance ||
                noiseMedian > 12

            if (motion.excessive || lightingDisturbance) {
                return MotionFrameResult(
                    detections = emptyList(),
                    motionLevelPercent = motionPercent,
                    stabilizationConfidence = motion.confidence,
                    stabilizationReliable = false,
                    excessiveMotion = motion.excessive,
                    lightingDisturbance = lightingDisturbance,
                    lowConfidence = true,
                    thresholdUsed = threshold,
                    noiseFloor = noiseMedian,
                    appliedShiftX = shiftXNorm,
                    appliedShiftY = shiftYNorm,
                    shiftApplied = shiftApplied,
                    globalMotionReliable = motion.reliable,
                    globalMotionConfidence = motion.confidence,
                    globalMotionExcessive = motion.excessive,
                    contentShiftX = contentShiftX,
                    contentShiftY = contentShiftY,
                    frameWidth = width,
                    frameHeight = height
                )
            }

            val detections = mutableListOf<MotionDetection>()
            val minArea = sensitivity.minAreaPx
            val frameReliable = motion.reliable
            val halfThreshold = threshold * 0.5f

            // Connected components (8-connectivity). Mask pixels are cleared as visited.
            for (start in 0 until count) {
                if (mask[start].toInt() == 0) continue
                mask[start] = 0
                var sp = 0
                stack[sp++] = start

                var area = 0
                var minX = width
                var maxX = -1
                var minY = height
                var maxY = -1
                var sumDiff = 0L
                var posW = 0.0
                var posX = 0.0
                var posY = 0.0
                var negW = 0.0
                var negX = 0.0
                var negY = 0.0

                while (sp > 0) {
                    val p = stack[--sp]
                    val py = p / width
                    val px = p - py * width
                    area++
                    sumDiff += diff[p]
                    if (px < minX) minX = px
                    if (px > maxX) maxX = px
                    if (py < minY) minY = py
                    if (py > maxY) maxY = py

                    val sd = signed[p]
                    if (sd > halfThreshold) {
                        val wt = sd.toDouble()
                        posW += wt
                        posX += px * wt
                        posY += py * wt
                    } else if (sd < -halfThreshold) {
                        val wt = -sd.toDouble()
                        negW += wt
                        negX += px * wt
                        negY += py * wt
                    }

                    val y0 = max(0, py - 1)
                    val y1 = min(height - 1, py + 1)
                    val x0 = max(0, px - 1)
                    val x1 = min(width - 1, px + 1)
                    for (ny in y0..y1) {
                        val nrow = ny * width
                        for (nx in x0..x1) {
                            val q = nrow + nx
                            if (mask[q].toInt() != 0) {
                                mask[q] = 0
                                stack[sp++] = q
                            }
                        }
                    }
                }

                if (area < minArea) continue
                val boxW = maxX - minX + 1
                val boxH = maxY - minY + 1
                // A region covering almost the whole frame is not a single target.
                if (boxW > width * 0.85f && boxH > height * 0.85f) continue

                val meanDiff = sumDiff.toFloat() / area
                val cx = (minX + maxX + 1) * 0.5f
                val cy = (minY + maxY + 1) * 0.5f

                val direction = if (posW > 0.0 && negW > 0.0) {
                    val vx = posX / posW - negX / negW
                    val vy = posY / posW - negY / negW
                    if (hypot(vx, vy) < 0.5) {
                        null
                    } else {
                        ((Math.toDegrees(atan2(vy, vx)) + 360.0) % 360.0).toFloat()
                    }
                } else {
                    null
                }

                val sizeScore = (area.toFloat() / (minArea * 4f)).coerceIn(0f, 1f)
                val motionScore = (meanDiff / (threshold * 3f)).coerceIn(0f, 1f)
                val fillScore = (area.toFloat() / (boxW * boxH)).coerceIn(0f, 1f)
                val stabScore = if (motion.reliable) motion.confidence else 0.5f
                var confidence = 0.40f * motionScore +
                    0.30f * sizeScore +
                    0.15f * fillScore +
                    0.15f * stabScore
                if (!frameReliable) confidence *= 0.55f
                confidence = confidence.coerceIn(0.02f, 1f)

                detections.add(
                    MotionDetection(
                        id = nextId++,
                        centerX = cx / width,
                        centerY = cy / height,
                        widthNorm = boxW.toFloat() / width,
                        heightNorm = boxH.toFloat() / height,
                        areaPx = area,
                        motionMagnitude = meanDiff,
                        directionDegrees = direction,
                        confidence = confidence,
                        timestampMs = timestampMs,
                        reliable = frameReliable
                    )
                )
            }

            detections.sortByDescending { it.areaPx }
            val limited = if (detections.size > 24) detections.subList(0, 24) else detections

            return MotionFrameResult(
                detections = limited,
                motionLevelPercent = motionPercent,
                stabilizationConfidence = motion.confidence,
                stabilizationReliable = motion.reliable,
                excessiveMotion = false,
                lightingDisturbance = false,
                lowConfidence = lowConfidence,
                thresholdUsed = threshold,
                noiseFloor = noiseMedian,
                appliedShiftX = shiftXNorm,
                appliedShiftY = shiftYNorm,
                shiftApplied = shiftApplied,
                globalMotionReliable = motion.reliable,
                globalMotionConfidence = motion.confidence,
                globalMotionExcessive = motion.excessive,
                contentShiftX = contentShiftX,
                contentShiftY = contentShiftY,
                frameWidth = width,
                frameHeight = height
            )
        } finally {
            System.arraycopy(currBlur, 0, prevBlur, 0, count)
        }
    }

    private fun allocate(w: Int, h: Int) {
        width = w
        height = h
        val count = w * h
        prevBlur = IntArray(count)
        currBlur = IntArray(count)
        temp = IntArray(count)
        diff = IntArray(count)
        signed = IntArray(count)
        mask = ByteArray(count)
        morph = ByteArray(count)
        stack = IntArray(count)
    }

    /** Separable 3x3 Gaussian blur with [1, 2, 1] / 4 kernel and replicated borders. */
    private fun blur(src: IntArray, dst: IntArray, tmp: IntArray, w: Int, h: Int) {
        for (y in 0 until h) {
            val row = y * w
            tmp[row] = (3 * src[row] + src[row + 1] + 2) shr 2
            for (x in 1 until w - 1) {
                tmp[row + x] = (src[row + x - 1] + 2 * src[row + x] + src[row + x + 1] + 2) shr 2
            }
            tmp[row + w - 1] = (src[row + w - 2] + 3 * src[row + w - 1] + 2) shr 2
        }
        for (x in 0 until w) {
            dst[x] = (3 * tmp[x] + tmp[w + x] + 2) shr 2
            for (y in 1 until h - 1) {
                dst[y * w + x] = (tmp[(y - 1) * w + x] + 2 * tmp[y * w + x] + tmp[(y + 1) * w + x] + 2) shr 2
            }
            dst[(h - 1) * w + x] = (tmp[(h - 2) * w + x] + 3 * tmp[(h - 1) * w + x] + 2) shr 2
        }
    }

    private fun erode(src: ByteArray, dst: ByteArray, w: Int, h: Int) {
        dst.fill(0)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                if (src[i].toInt() == 0) continue
                if (src[i - 1].toInt() == 0 || src[i + 1].toInt() == 0 ||
                    src[i - w - 1].toInt() == 0 || src[i - w].toInt() == 0 || src[i - w + 1].toInt() == 0 ||
                    src[i + w - 1].toInt() == 0 || src[i + w].toInt() == 0 || src[i + w + 1].toInt() == 0
                ) continue
                dst[i] = 1
            }
        }
    }

    private fun dilate(src: ByteArray, dst: ByteArray, w: Int, h: Int) {
        dst.fill(0)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (src[row + x].toInt() == 0) continue
                val y0 = max(0, y - 1)
                val y1 = min(h - 1, y + 1)
                val x0 = max(0, x - 1)
                val x1 = min(w - 1, x + 1)
                for (yy in y0..y1) {
                    val r = yy * w
                    for (xx in x0..x1) dst[r + xx] = 1
                }
            }
        }
    }

    private data class GlobalMotion(
        val dx: Float,
        val dy: Float,
        val confidence: Float,
        val reliable: Boolean,
        val excessive: Boolean
    )

    /**
     * Estimate global camera translation by minimising the mean absolute luma
     * difference over a subsampled grid.
     * Returns the shift (dx, dy) such that prev(x + dx, y + dy) matches curr(x, y).
     * Confidence measures how clearly the best offset wins over the next offset.
     *
     * A full ±5 px local search handles normal hand and camera movement exactly.
     * When no reliable local match exists, a wider coarse search (±12% of the smaller
     * side) detects large camera jumps so the tracker can reset instead of guessing.
     */
    private fun estimateGlobalMotion(w: Int, h: Int): GlobalMotion {
        // Scene texture: mean absolute gradient of the previous blurred frame.
        var gradientSum = 0L
        var gradientCount = 0
        var gy = 0
        while (gy < h - 1) {
            val row = gy * w
            var gx = 0
            while (gx < w - 1) {
                val v = prevBlur[row + gx]
                gradientSum += abs(v - prevBlur[row + gx + 1]) + abs(v - prevBlur[row + gx + w])
                gradientCount += 2
                gx += 2
            }
            gy += 2
        }
        val texture = if (gradientCount == 0) 0f else gradientSum.toFloat() / gradientCount
        if (texture < 0.8f) {
            return GlobalMotion(0f, 0f, 0f, false, false)
        }

        val sampleStep = 2
        val maxSamples = ((w + sampleStep - 1) / sampleStep) * ((h + sampleStep - 1) / sampleStep)
        val minSamples = max(1, (maxSamples * 0.50f).toInt())
        val maxShift = max(3f, min(w, h) * 0.035f)

        fun sadMilli(dx: Int, dy: Int): Int {
            val xStart = max(0, -dx)
            val xEnd = min(w - 1, w - 1 - dx)
            val yStart = max(0, -dy)
            val yEnd = min(h - 1, h - 1 - dy)
            var sum = 0L
            var count = 0
            var y = yStart
            while (y <= yEnd) {
                val cRow = y * w
                val pRow = (y + dy) * w + dx
                var x = xStart
                while (x <= xEnd) {
                    sum += abs(currBlur[cRow + x] - prevBlur[pRow + x])
                    count++
                    x += sampleStep
                }
                y += sampleStep
            }
            return if (count < minSamples) Int.MAX_VALUE else ((sum * 1000L) / count).toInt()
        }

        // Stage 1: exact local search (±5 px).
        val localRadius = 5
        var localBestMilli = Int.MAX_VALUE
        var localDx = 0
        var localDy = 0
        var bufIdx = 0
        for (dy in -localRadius..localRadius) {
            for (dx in -localRadius..localRadius) {
                val value = sadMilli(dx, dy)
                sadBuffer[bufIdx++] = value
                if (value < localBestMilli) {
                    localBestMilli = value
                    localDx = dx
                    localDy = dy
                }
            }
        }
        if (localBestMilli != Int.MAX_VALUE) {
            var localSecond = Int.MAX_VALUE
            bufIdx = 0
            for (dy in -localRadius..localRadius) {
                for (dx in -localRadius..localRadius) {
                    val value = sadBuffer[bufIdx++]
                    if ((abs(dx - localDx) >= 2 || abs(dy - localDy) >= 2) && value < localSecond) {
                        localSecond = value
                    }
                }
            }
            val bestAvg = localBestMilli / 1000f
            val secondAvg = if (localSecond == Int.MAX_VALUE) bestAvg else localSecond / 1000f
            val contrast = (secondAvg - bestAvg).coerceAtLeast(0f)
            val confidence = if (secondAvg <= 0.01f) {
                0f
            } else {
                (contrast / (secondAvg + 0.25f)).coerceIn(0f, 1f)
            }
            val measurable = bestAvg <= 16f && contrast >= 0.4f && confidence >= 0.18f
            if (measurable) {
                val dx = localDx.toFloat()
                val dy = localDy.toFloat()
                val saturated = abs(localDx) >= localRadius || abs(localDy) >= localRadius
                val excessive = saturated || hypot(dx, dy) >= maxShift
                return GlobalMotion(dx, dy, confidence, reliable = true, excessive = excessive)
            }
        }

        // Stage 2: wide coarse-to-fine search for large camera jumps.
        val radius = (min(w, h) * 0.12f).roundToInt().coerceIn(localRadius + 1, 18)
        val coarseStep = 2
        var coarseBestMilli = Int.MAX_VALUE
        var coarseDx = 0
        var coarseDy = 0
        bufIdx = 0
        for (dy in -radius..radius step coarseStep) {
            for (dx in -radius..radius step coarseStep) {
                val avgMilli = sadMilli(dx, dy)
                sadBuffer[bufIdx++] = avgMilli
                if (avgMilli < coarseBestMilli) {
                    coarseBestMilli = avgMilli
                    coarseDx = dx
                    coarseDy = dy
                }
            }
        }
        if (coarseBestMilli == Int.MAX_VALUE) {
            return GlobalMotion(0f, 0f, 0f, false, false)
        }

        var bestMilli = coarseBestMilli
        var bestDx = coarseDx
        var bestDy = coarseDy
        for (dy in (coarseDy - 1)..(coarseDy + 1)) {
            if (abs(dy) > radius) continue
            for (dx in (coarseDx - 1)..(coarseDx + 1)) {
                if (abs(dx) > radius) continue
                if (dx == coarseDx && dy == coarseDy) continue
                val avgMilli = sadMilli(dx, dy)
                if (avgMilli < bestMilli) {
                    bestMilli = avgMilli
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        var secondMilli = Int.MAX_VALUE
        bufIdx = 0
        for (dy in -radius..radius step coarseStep) {
            for (dx in -radius..radius step coarseStep) {
                val value = sadBuffer[bufIdx++]
                if ((abs(dx - bestDx) >= 2 || abs(dy - bestDy) >= 2) && value < secondMilli) {
                    secondMilli = value
                }
            }
        }

        val bestAvg = bestMilli / 1000f
        val secondAvg = if (secondMilli == Int.MAX_VALUE) bestAvg else secondMilli / 1000f
        val contrast = (secondAvg - bestAvg).coerceAtLeast(0f)
        val confidence = if (secondAvg <= 0.01f) {
            0f
        } else {
            (contrast / (secondAvg + 0.25f)).coerceIn(0f, 1f)
        }
        val measurable = bestAvg <= 16f && contrast >= 0.4f && confidence >= 0.18f
        val dx = bestDx.toFloat()
        val dy = bestDy.toFloat()
        if (!measurable) {
            return GlobalMotion(dx, dy, confidence, reliable = false, excessive = false)
        }
        val saturated = abs(bestDx) >= radius || abs(bestDy) >= radius
        val excessive = saturated || hypot(dx, dy) >= maxShift
        return GlobalMotion(dx, dy, confidence, reliable = true, excessive = excessive)
    }
}
