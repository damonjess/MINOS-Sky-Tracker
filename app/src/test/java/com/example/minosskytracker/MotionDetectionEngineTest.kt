package com.example.minosskytracker

import com.example.minosskytracker.motion.GrayFrame
import com.example.minosskytracker.motion.MotionDetectionEngine
import com.example.minosskytracker.motion.MotionSensitivity
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionDetectionEngineTest {

    private val w = 120
    private val h = 160

    /** Non-repeating textured background so global motion estimation has unique features. */
    private fun background(x: Int, y: Int): Int {
        val hash = (x * 73856093) xor (y * 19349663) xor (-0x61c88647)
        val fine = (hash xor (hash ushr 13)) and 0x3F
        val broad = ((x * 7 + y * 11) and 0x3F) / 2
        return 55 + fine + broad
    }

    private fun frame(shiftSceneX: Int = 0, shiftSceneY: Int = 0): IntArray {
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sx = (x - shiftSceneX).coerceIn(0, w - 1)
                val sy = (y - shiftSceneY).coerceIn(0, h - 1)
                pixels[y * w + x] = background(sx, sy)
            }
        }
        return pixels
    }

    private fun drawSquare(pixels: IntArray, cx: Int, cy: Int, size: Int, delta: Int) {
        val half = size / 2
        for (y in (cy - half).coerceAtLeast(0)..(cy + half).coerceAtMost(h - 1)) {
            for (x in (cx - half).coerceAtLeast(0)..(cx + half).coerceAtMost(w - 1)) {
                pixels[y * w + x] = (pixels[y * w + x] + delta).coerceIn(0, 255)
            }
        }
    }

    @Test
    fun stationarySceneHasNoDetections() {
        val engine = MotionDetectionEngine()
        val pixels = frame()
        engine.analyze(GrayFrame(pixels, w, h), 1L)
        val result = engine.analyze(GrayFrame(pixels, w, h), 2L)
        assertTrue(result.detections.isEmpty())
        assertTrue(result.stabilizationReliable)
        assertEquals(0f, result.motionLevelPercent, 0.01f)
    }

    @Test
    fun movingRegionIsDetectedWithNormalisedCoordinates() {
        val engine = MotionDetectionEngine()
        val first = frame()
        drawSquare(first, 40, 80, 20, 90)
        engine.analyze(GrayFrame(first, w, h), 100L)

        val second = first.copyOf()
        // Clear previous square location and draw at a new position.
        for (y in 68..92) for (x in 28..52) second[y * w + x] = background(x, y)
        drawSquare(second, 62, 80, 20, 90)

        val result = engine.analyze(GrayFrame(second, w, h), 200L)
        assertTrue(result.lowConfidence.not())
        assertNotNull(result.detections.firstOrNull())

        val det = result.detections.maxByOrNull { it.areaPx }!!
        assertTrue(det.reliable)
        assertTrue(det.areaPx >= MotionSensitivity.MEDIUM.minAreaPx)
        // Moving bright square creates two lobes; centre lies between old and new positions.
        assertTrue(det.centerX in 0.3f..0.7f)
        assertTrue(det.centerY in 0.35f..0.65f)
        assertTrue(det.widthNorm > 0.05f && det.widthNorm <= 1f)
        assertTrue(det.heightNorm > 0.05f && det.heightNorm <= 1f)
        assertTrue(det.confidence > 0f && det.confidence <= 1f)
        assertEquals(200L, det.timestampMs)
        assertTrue(det.id > 0L)
    }

    @Test
    fun sensitivityChangesDetectionThreshold() {
        val makeFrames = {
            val a = frame()
            val b = a.copyOf()
            // Low contrast change: above HIGH threshold (13), below LOW threshold (34).
            drawSquare(b, 60, 80, 22, 24)
            Pair(a, b)
        }

        val highEngine = MotionDetectionEngine()
        val highA = makeFrames()
        highEngine.analyze(GrayFrame(highA.first.copyOf(), w, h), 1L)
        val high = highEngine.analyze(GrayFrame(highA.second.copyOf(), w, h), 2L, MotionSensitivity.HIGH)

        val lowEngine = MotionDetectionEngine()
        val lowA = makeFrames()
        lowEngine.analyze(GrayFrame(lowA.first.copyOf(), w, h), 1L)
        val low = lowEngine.analyze(GrayFrame(lowA.second.copyOf(), w, h), 2L, MotionSensitivity.LOW)

        assertTrue(high.detections.isNotEmpty())
        assertTrue(low.detections.isEmpty())
        assertTrue(high.thresholdUsed < low.thresholdUsed)
    }

    @Test
    fun gentleCameraShiftIsCompensated() {
        val engine = MotionDetectionEngine()
        val a = frame()
        // Scene content moves right 2 px and down 1 px: curr(x, y) = prev(x - 2, y - 1).
        val b = frame(shiftSceneX = 2, shiftSceneY = 1)
        engine.analyze(GrayFrame(a, w, h), 1L)
        val result = engine.analyze(GrayFrame(b, w, h), 2L)

        assertTrue(result.stabilizationReliable)
        assertFalse(result.excessiveMotion)
        assertTrue(result.lowConfidence.not())
        assertTrue(result.shiftApplied)
        assertTrue(abs(result.appliedShiftX) > 0f || abs(result.appliedShiftY) > 0f)
        // Whole-scene shift must not be reported as many independent targets.
        assertTrue(result.detections.isEmpty())
    }

    @Test
    fun excessiveCameraMovementMarksLowConfidenceAndSuppressesTargets() {
        val engine = MotionDetectionEngine()
        val a = frame()
        val b = frame(shiftSceneX = 14, shiftSceneY = 0)
        engine.analyze(GrayFrame(a, w, h), 1L)
        val result = engine.analyze(GrayFrame(b, w, h), 2L)

        assertTrue(result.lowConfidence)
        assertTrue(result.excessiveMotion || !result.stabilizationReliable)
        assertTrue(result.detections.isEmpty())
    }

    @Test
    fun globalLightingChangeIsRejected() {
        val engine = MotionDetectionEngine()
        val a = frame()
        val b = IntArray(w * h) { (a[it] + 60).coerceAtMost(255) }
        engine.analyze(GrayFrame(a, w, h), 1L)
        val result = engine.analyze(GrayFrame(b, w, h), 2L)

        assertTrue(result.lowConfidence)
        assertTrue(result.detections.isEmpty())
    }

    @Test
    fun flatSkySceneIsMarkedLowConfidence() {
        val engine = MotionDetectionEngine()
        val sky = IntArray(w * h) { 170 }
        engine.analyze(GrayFrame(sky, w, h), 1L)
        val result = engine.analyze(GrayFrame(sky, w, h), 2L)

        assertFalse(result.stabilizationReliable)
        assertTrue(result.lowConfidence)
    }
}
