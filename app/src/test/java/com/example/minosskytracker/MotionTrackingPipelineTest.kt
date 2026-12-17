package com.example.minosskytracker

import com.example.minosskytracker.motion.GrayFrame
import com.example.minosskytracker.motion.MotionDetectionEngine
import com.example.minosskytracker.motion.MotionSensitivity
import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TrackStatus
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end JVM tests: synthetic textured camera scenes go through the REAL Phase 2A
 * MotionDetectionEngine and then the Phase 2B ObjectTrackingEngine, so the persistent
 * tracker is exercised with real frame-difference detections, not hand-written boxes.
 */
class MotionTrackingPipelineTest {

    private val w = 120
    private val h = 160
    private val aspect = w.toFloat() / h
    private val frameMs = 80L

    /** Non-repeating textured background so stabilisation and detection behave as on device. */
    private fun background(x: Int, y: Int): Int {
        val hash = (x * 73856093) xor (y * 19349663) xor (-0x61c88647)
        val fine = (hash xor (hash ushr 13)) and 0x3F
        val broad = ((x * 7 + y * 11) and 0x3F) / 2
        return 55 + fine + broad
    }

    /** Textured scene with a bright 20x20 square at (cx, cy). */
    private fun scene(cx: Int, cy: Int): IntArray {
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) pixels[y * w + x] = background(x, y)
        val half = 10
        for (y in (cy - half).coerceAtLeast(0)..(cy + half).coerceAtMost(h - 1)) {
            for (x in (cx - half).coerceAtLeast(0)..(cx + half).coerceAtMost(w - 1)) {
                pixels[y * w + x] = (pixels[y * w + x] + 90).coerceIn(0, 255)
            }
        }
        return pixels
    }

    @Test
    fun realDetectionsFollowMovingObjectWithPersistentIds() {
        val motion = MotionDetectionEngine()
        val tracker = ObjectTrackingEngine()
        motion.analyze(GrayFrame(scene(20, 80), w, h), 0L, MotionSensitivity.MEDIUM)

        val ids = mutableSetOf<Long>()
        var t = frameMs
        var firstX: Float? = null
        var lastX = 0f
        var previousX1 = Float.NaN
        var previousX2 = Float.NaN
        for (k in 1..18) {
            // Bright square moves right 3 analysis pixels (2.5% of width) per frame.
            val objectX = 20 + k * 3
            val motionResult = motion.analyze(
                GrayFrame(scene(objectX, 80), w, h),
                t,
                MotionSensitivity.MEDIUM
            )
            assertTrue("frame $k must produce real detections", motionResult.detections.isNotEmpty())
            val tracking = tracker.update(motionResult.detections, t, aspect)
            t += frameMs

            if (k >= 3) {
                val displayable = tracking.tracks.filter { it.isDisplayable }
                assertEquals("frame $k: two edge tracks follow the moving square", 2, displayable.size)
                assertTrue("frame $k: all tracks stay CONFIRMED", displayable.all { it.status == TrackStatus.CONFIRMED })
                assertEquals("frame $k: both counted as targets", 2, tracking.confirmedTargetCount)
                assertEquals("frame $k: no tentative leftovers", 0, tracking.tentativeCount)
                displayable.forEach { ids.add(it.id) }

                // Each smoothed track centre stays on a real detection from this frame and
                // advances to the right, following the moving object's edge blobs.
                val sorted = displayable.sortedBy { it.centerX }
                val lower = sorted[0]
                val upper = sorted[1]
                val nearestLower = motionResult.detections.minByOrNull { abs(it.centerX - lower.centerX) }!!
                val nearestUpper = motionResult.detections.minByOrNull { abs(it.centerX - upper.centerX) }!!
                assertTrue(
                    "frame $k: box follows real detection (track=${lower.centerX}, det=${nearestLower.centerX})",
                    abs(lower.centerX - nearestLower.centerX) < 0.03f
                )
                assertTrue(
                    "frame $k: box follows real detection (track=${upper.centerX}, det=${nearestUpper.centerX})",
                    abs(upper.centerX - nearestUpper.centerX) < 0.03f
                )
                assertTrue("frame $k: box height positive", lower.heightNorm > 0.03f && upper.heightNorm > 0.03f)
                if (!previousX1.isNaN()) {
                    assertTrue("frame $k: lower track advances right", lower.centerX > previousX1)
                    assertTrue("frame $k: upper track advances right", upper.centerX > previousX2)
                }
                previousX1 = lower.centerX
                previousX2 = upper.centerX
                if (firstX == null) firstX = upper.centerX
                lastX = upper.centerX
            }
        }
        assertEquals("exactly two persistent IDs for the whole crossing", 2, ids.size)
        assertTrue("tracks move with the object across the image", lastX - firstX!! > 0.25f)
    }

    @Test
    fun realDetectionsCoastAndReacquireSameIdsWhenSomeFramesMiss() {
        val motion = MotionDetectionEngine()
        val tracker = ObjectTrackingEngine()
        motion.analyze(GrayFrame(scene(20, 80), w, h), 0L, MotionSensitivity.MEDIUM)

        val ids = mutableSetOf<Long>()
        var t = frameMs
        var sawCoasting = false
        var displayableFrameCount = 0
        var totalMisses = 0
        var firstUpperX: Float? = null
        var lastUpperX = 0f
        // 2 px per frame keeps the difference blobs close to the MEDIUM area threshold, so
        // the Phase 2A detector genuinely misses some frames (as it does on real video).
        for (k in 1..20) {
            val motionResult = motion.analyze(
                GrayFrame(scene(20 + k * 2, 80), w, h),
                t,
                MotionSensitivity.MEDIUM
            )
            val tracking = tracker.update(motionResult.detections, t, aspect)
            t += frameMs
            val displayable = tracking.tracks.filter { it.isDisplayable }
            if (k >= 4) {
                assertEquals("frame $k: both tracks stay alive", 2, displayable.size)
                assertTrue(
                    "frame $k: only confirmed/coasting statuses",
                    displayable.all { it.status == TrackStatus.CONFIRMED || it.status == TrackStatus.COASTING }
                )
                displayable.forEach { ids.add(it.id) }
                if (displayable.any { it.status == TrackStatus.COASTING }) sawCoasting = true
                displayableFrameCount++
                val upper = displayable.maxByOrNull { it.centerX }!!
                assertTrue("frame $k: upper track moves right", upper.centerX > 0f)
                if (firstUpperX == null) firstUpperX = upper.centerX
                lastUpperX = upper.centerX
            }
            if (k == 20) {
                displayable.forEach { totalMisses += it.missedObservations }
                // Reacquired tracks have no active miss streak at the end of the run.
                assertEquals(0, displayable.count { it.consecutiveMissed > 0 })
            }
        }
        assertEquals("no new IDs created while coasting and reacquiring", 2, ids.size)
        assertTrue("some real frames were missed and tracked by prediction", sawCoasting)
        assertTrue("tracker bridged the missed frames", displayableFrameCount >= 15)
        assertTrue("missed frames were recorded on the tracks", totalMisses > 0)
        assertTrue("boxes still follow the object across the run", lastUpperX - firstUpperX!! > 0.2f)
        assertNotNull(firstUpperX)
    }
}
