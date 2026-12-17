package com.example.minosskytracker

import com.example.minosskytracker.motion.GrayFrame
import com.example.minosskytracker.motion.MotionDetectionEngine
import com.example.minosskytracker.motion.MotionSensitivity
import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TrackDetection
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackingFrameResult
import com.example.minosskytracker.ui.TrackOverlayStyle
import com.example.minosskytracker.ui.formatTrackOverlayLabel
import com.example.minosskytracker.ui.overlayStyle
import com.example.minosskytracker.ui.planCameraOverlays
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2C.4 synthetic tests: stable/UNKNOWN classification and camera-motion aware
 * prediction handling. Tracker-level tests use labelled AI detections; pipeline tests
 * also run the real MotionDetectionEngine on synthetic textured frames.
 */
class Phase2C4StabilityTest {

    private val aspect = 120f / 160f
    private val aiFrameMs = 250L

    private fun aiDet(
        cx: Float,
        cy: Float,
        w: Float = 0.16f,
        h: Float = 0.24f,
        confidence: Float = 0.82f,
        classId: Int = 39,
        label: String = "BOTTLE"
    ) = TrackDetection(
        centerX = cx,
        centerY = cy,
        widthNorm = w,
        heightNorm = h,
        confidence = confidence,
        classId = classId,
        label = label
    )

    private fun update(
        engine: ObjectTrackingEngine,
        detections: List<TrackDetection>,
        timeMs: Long
    ): TrackingFrameResult = engine.update(detections, timeMs, aspect)

    private fun confirm(
        engine: ObjectTrackingEngine,
        classId: Int,
        label: String,
        cx: Float = 0.5f,
        cy: Float = 0.5f,
        confidence: Float = 0.82f,
        startMs: Long = 0L
    ): Long {
        var id = -1L
        for (i in 0 until 3) {
            id = update(
                engine,
                listOf(aiDet(cx, cy, confidence = confidence, classId = classId, label = label)),
                startMs + i * aiFrameMs
            ).tracks.single().id
        }
        return id
    }

    // Scenario 6: repeated inconsistent class predictions never display a confident class.
    @Test
    fun repeatedInconsistentClassPredictionsDisplayUnknown() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        val classes = listOf(62 to "TV", 2 to "CAR")
        for (i in 0 until 6) {
            val (classId, label) = classes[i % 2]
            last = update(
                engine,
                listOf(aiDet(0.50f, 0.50f, confidence = 0.78f, classId = classId, label = label)),
                t
            )
            t += aiFrameMs
        }
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertFalse("inconsistent class must not be stable", track.classStable)
        assertNull("no confident class id", track.classId)
        assertEquals("UNKNOWN", track.label)
        assertTrue("UNKNOWN is still an AI track", track.isAiTrack)
        assertTrue(track.classAgreement < 0.65f)
        assertEquals("latest raw class is kept for diagnostics", 2, track.rawClassId)
        assertEquals("CAR", track.rawLabel)
        assertEquals(0.78f, track.rawConfidence, 1e-4f)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))
        val text = formatTrackOverlayLabel(track, selected = false)
        assertTrue("label must show UNKNOWN: $text", text.contains("T01 UNKNOWN"))
    }

    @Test
    fun stableClassBecomesUnknownWhenRecentPredictionsDisagree() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 3) {
            id = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.85f, classId = 62, label = "TV")), t)
                .tracks.single().id
            t += aiFrameMs
        }
        // One weak inconsistent prediction must not change the label.
        val weak = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.44f, classId = 39, label = "BOTTLE")), t)
        t += aiFrameMs
        val weakTrack = weak.tracks.single { it.id == id }
        assertEquals("TV", weakTrack.label)
        assertEquals(62, weakTrack.classId)
        assertTrue(weakTrack.classStable)
        assertEquals("BOTTLE", weakTrack.rawLabel)
        assertEquals(0.44f, weakTrack.rawConfidence, 1e-4f)

        // Repeated disagreement drops the confident category to UNKNOWN.
        var last: TrackingFrameResult? = null
        val classes = listOf(39 to "BOTTLE", 62 to "TV")
        for (i in 0 until 6) {
            val (classId, label) = classes[i % 2]
            last = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.44f, classId = classId, label = label)), t)
            t += aiFrameMs
        }
        val track = last!!.tracks.single { it.id == id }
        assertEquals("UNKNOWN", track.label)
        assertNull(track.classId)
        assertFalse(track.classStable)
    }

    // Scenario 7: false TV classification must not be shown as a confident TV.
    @Test
    fun falseWeakTvClassificationDisplaysUnknownAndKeepsRawConfidence() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            last = update(
                engine,
                listOf(aiDet(0.50f, 0.50f, confidence = 0.44f, classId = 62, label = "TV")),
                t
            )
            t += aiFrameMs
        }
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("44% confidence is not enough for a stable class", "UNKNOWN", track.label)
        assertNull(track.classId)
        assertFalse(track.classStable)
        assertEquals("raw model class stays available", "TV", track.rawLabel)
        assertEquals(62, track.rawClassId)
        assertEquals(0.44f, track.rawConfidence, 1e-4f)

        // Coasting must not turn the weak raw TV prediction into a confident PRED label.
        val coast = update(engine, emptyList(), t)
        val predicted = coast.tracks.single()
        assertEquals(TrackStatus.COASTING, predicted.status)
        val label = formatTrackOverlayLabel(predicted, selected = false)
        assertTrue("prediction must show UNKNOWN and PRED: $label", label.contains("UNKNOWN") && label.endsWith(" PRED"))
        assertFalse("prediction must not claim TV: $label", label.contains("TV"))
    }

    @Test
    fun strongBottleClassIsNotReplacedBySingleWeakTvPrediction() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 3) {
            id = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.85f, classId = 39, label = "BOTTLE")), t)
                .tracks.single().id
            t += aiFrameMs
        }
        val result = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.44f, classId = 62, label = "TV")), t)
        val track = result.tracks.single { it.id == id }
        assertEquals("BOTTLE", track.label)
        assertEquals(39, track.classId)
        assertTrue(track.classStable)
        assertEquals("TV", track.rawLabel)
        assertEquals(0.44f, track.rawConfidence, 1e-4f)
    }

    @Test
    fun consistentClassAfterInconsistencyBecomesStableAgain() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 3) {
            id = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.82f, classId = 2, label = "CAR")), t)
                .tracks.single().id
            t += aiFrameMs
        }
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            last = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.86f, classId = 0, label = "PERSON")), t)
            t += aiFrameMs
        }
        val track = last!!.tracks.single { it.id == id }
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("PERSON", track.label)
        assertEquals(0, track.classId)
        assertTrue(track.classStable)
        assertEquals(0.86f, track.rawConfidence, 1e-4f)
    }

    // Scenario 5: temporarily obscured object with a stable camera keeps a short prediction.
    @Test
    fun temporarilyObscuredObjectKeepsPredictionWhenCameraIsStable() {
        val engine = ObjectTrackingEngine()
        var id = -1L
        var t = 0L
        for (i in 0 until 3) {
            id = update(engine, listOf(aiDet(0.30f + 0.05f * i, 0.5f)), t).tracks.single().id
            t += aiFrameMs
        }
        // Zero camera shift: the scene is stationary, so coasting is trustworthy.
        val zeroMotion = engine.onCameraMotion(
            shiftXNorm = 0f,
            shiftYNorm = 0f,
            frameAspect = aspect,
            confidence = 0.9f,
            reliable = true,
            excessive = false,
            nowMs = t
        )
        assertFalse(zeroMotion.significant)
        val coast = update(engine, emptyList(), t)
        val predicted = coast.tracks.single()
        assertEquals(id, predicted.id)
        assertEquals(TrackStatus.COASTING, predicted.status)
        assertFalse(predicted.cameraStale)
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(predicted, selected = false))
        assertTrue(planCameraOverlays(listOf(predicted), emptyList(), false).aiTracks.isNotEmpty())
        assertTrue(formatTrackOverlayLabel(predicted, false).endsWith(" PRED"))

        t += aiFrameMs
        val reacquired = update(engine, listOf(aiDet(0.50f, 0.5f)), t)
        val track = reacquired.tracks.single()
        assertEquals(id, track.id)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("BOTTLE", track.label)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))
    }

    // Scenario 3 (tracker level): significant camera motion hides stale amber PRED boxes.
    @Test
    fun significantCameraMotionSuppressesStalePredictionAndAllowsSameIdReacquisition() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 3) {
            id = update(engine, listOf(aiDet(0.30f + 0.08f * i, 0.5f)), t).tracks.single().id
            t += aiFrameMs
        }
        assertEquals(id, engine.requestTargetLock())
        val coast = update(engine, emptyList(), t)
        val beforeMove = coast.tracks.single()
        assertEquals(TrackStatus.COASTING, beforeMove.status)
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(beforeMove, selected = false))

        val shiftX = 0.12f
        val shiftY = 0.02f
        val outcome = engine.onCameraMotion(
            shiftXNorm = shiftX,
            shiftYNorm = shiftY,
            frameAspect = aspect,
            confidence = 0.85f,
            reliable = true,
            excessive = false,
            nowMs = t + 30L
        )
        assertTrue("large camera shift must be significant", outcome.significant)
        assertTrue("reliable shift is compensated", outcome.compensated)

        val afterMove = engine.predictOnly(t + 30L).tracks.single()
        assertEquals("track follows the scene shift", beforeMove.centerX + shiftX, afterMove.centerX, 0.01f)
        assertTrue("old prediction is stale until a fresh AI observation", afterMove.cameraStale)
        assertNull("stale amber prediction must not be drawn", overlayStyle(afterMove, selected = false))
        assertTrue(
            "stale prediction removed from camera overlays",
            planCameraOverlays(listOf(afterMove), emptyList(), false).aiTracks.isEmpty()
        )
        assertEquals("target lock is preserved across brief camera motion", id, engine.selectedTrackId())

        // A fresh detection in the new scene clears the stale flag and keeps the same ID.
        val fresh = update(
            engine,
            listOf(aiDet(afterMove.centerX, afterMove.centerY, confidence = 0.84f, classId = 39, label = "BOTTLE")),
            t + aiFrameMs
        )
        val reacquired = fresh.tracks.single { it.id == id }
        assertEquals(TrackStatus.CONFIRMED, reacquired.status)
        assertFalse(reacquired.cameraStale)
        assertEquals("BOTTLE", reacquired.label)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(reacquired, selected = false))
        assertEquals(id, fresh.selectedTrackId)
    }

    @Test
    fun accumulatedSmallCameraMotionBecomesSignificantAndCompensatesSameId() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 3) {
            id = update(engine, listOf(aiDet(0.40f, 0.50f)), t).tracks.single().id
            t += aiFrameMs
        }
        val shift = 0.018f // ~2.9 px at 160 px height; below single-frame threshold.
        var significantAt = -1
        for (step in 0 until 3) {
            val outcome = engine.onCameraMotion(
                shiftXNorm = shift,
                shiftYNorm = 0f,
                frameAspect = aspect,
                confidence = 0.80f,
                reliable = true,
                excessive = false,
                nowMs = t + step * 80L
            )
            if (outcome.significant) significantAt = step
        }
        assertEquals("accumulated slow pan becomes significant", 2, significantAt)
        val track = engine.predictOnly(t + 240L).tracks.single()
        assertEquals(id, track.id)
        assertTrue(track.cameraStale)
        assertEquals(0.40f + shift * 3, track.centerX, 0.01f)
        assertTrue(planCameraOverlays(listOf(track), emptyList(), false).aiTracks.isEmpty())

        val fresh = update(engine, listOf(aiDet(track.centerX, 0.50f)), t + 250L)
        val reacquired = fresh.tracks.single()
        assertEquals("reliable slow camera motion preserves the track ID", id, reacquired.id)
        assertEquals(TrackStatus.CONFIRMED, reacquired.status)
        assertFalse(reacquired.cameraStale)
    }

    @Test
    fun jitterThatCancelsDoesNotSuppressTrustworthyPrediction() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 3) {
            id = update(engine, listOf(aiDet(0.40f, 0.50f)), t).tracks.single().id
            t += aiFrameMs
        }
        // Alternating small shifts cancel in the accumulation window.
        var sawSignificant = false
        for (step in 0 until 6) {
            val shift = if (step % 2 == 0) 0.010f else -0.010f
            val outcome = engine.onCameraMotion(shift, 0f, aspect, 0.80f, true, false, t + step * 80L)
            if (outcome.significant) sawSignificant = true
        }
        assertFalse("cancelling jitter is not camera motion", sawSignificant)
        val coast = update(engine, emptyList(), t + 500L)
        val track = coast.tracks.single()
        assertEquals(id, track.id)
        assertEquals(TrackStatus.COASTING, track.status)
        assertFalse(track.cameraStale)
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(track, selected = false))
    }

    @Test
    fun cameraMotionDoesNotForceOldIdOntoDifferentClassObject() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var oldId = -1L
        for (i in 0 until 3) {
            oldId = update(engine, listOf(aiDet(0.40f, 0.50f, classId = 39, label = "BOTTLE")), t)
                .tracks.single().id
            t += aiFrameMs
        }
        val outcome = engine.onCameraMotion(0.10f, 0f, aspect, 0.85f, reliable = true, excessive = false, nowMs = t)
        assertTrue(outcome.significant)
        val shifted = engine.predictOnly(t).tracks.single()
        val newX = shifted.centerX
        // A different stable class appears at the shifted location: it must get a new ID.
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            last = update(
                engine,
                listOf(aiDet(newX, 0.50f, confidence = 0.86f, classId = 0, label = "PERSON")),
                t + (i + 1) * aiFrameMs
            )
        }
        val old = last!!.tracks.single { it.id == oldId }
        assertEquals("old ID must not be reassigned to PERSON", "BOTTLE", old.label)
        assertEquals(39, old.classId)
        assertNotEquals(TrackStatus.CONFIRMED, old.status)
        assertTrue("old stale track is not drawn", !old.isOverlayVisible)
        val person = last!!.tracks.single { it.label == "PERSON" && it.id != oldId }
        assertTrue(person.id > oldId)
        assertEquals(TrackStatus.CONFIRMED, person.status)
        assertFalse(person.cameraStale)
    }

    // Scenario 8: substantial camera movement followed by a new stable scene.
    @Test
    fun excessiveCameraMotionResetsOldTracksAndNewStableSceneGetsFreshTracks() {
        val motionEngine = MotionDetectionEngine()
        val tracker = ObjectTrackingEngine()
        val w = 120
        val h = 160
        var t = 0L
        // Old stable scene.
        motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 50, 80), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L
        var oldId = -1L
        for (i in 0 until 3) {
            val motion = motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 50, 80), w, h), t, MotionSensitivity.MEDIUM)
            val result = tracker.update(listOf(aiDet(50f / w, 80f / h, classId = 2, label = "CAR")), t, aspect)
            oldId = result.tracks.single().id
            tracker.onCameraMotion(
                motion.contentShiftX, motion.contentShiftY, aspect,
                motion.globalMotionConfidence, motion.globalMotionReliable, motion.globalMotionExcessive, t
            )
            t += 80L
        }
        assertEquals(oldId, tracker.requestTargetLock())

        // Large unmatchable-by-prediction camera jump: shifted scene 14 px at once.
        motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 50, 80), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L
        val jump = motionEngine.analyze(GrayFrame(scene(w, h, 14, 0, 64, 80), w, h), t, MotionSensitivity.MEDIUM)
        assertTrue(jump.globalMotionReliable)
        assertTrue(jump.globalMotionExcessive)
        val outcome = tracker.onCameraMotion(
            jump.contentShiftX, jump.contentShiftY, aspect,
            jump.globalMotionConfidence, jump.globalMotionReliable, jump.globalMotionExcessive, t
        )
        assertTrue(outcome.significant)
        assertTrue(outcome.tracksReset)
        assertEquals("lock released when camera motion clears the track", oldId, outcome.releasedTrackId)
        assertNull(tracker.selectedTrackId())
        assertTrue(tracker.predictOnly(t + 10L).tracks.isEmpty())
        t += 80L

        // New stable scene: new object, new class, new ID.
        val newX = 0.25f
        val newY = 0.30f
        var newTrackId = -1L
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            val motion = motionEngine.analyze(
                GrayFrame(scene(w, h, 0, 0, null, 0), w, h), t, MotionSensitivity.MEDIUM
            )
            last = tracker.update(listOf(aiDet(newX, newY, classId = 0, label = "PERSON")), t, aspect)
            tracker.onCameraMotion(
                motion.contentShiftX, motion.contentShiftY, aspect,
                motion.globalMotionConfidence, motion.globalMotionReliable, motion.globalMotionExcessive, t
            )
            newTrackId = last.tracks.single().id
            t += aiFrameMs
        }
        val fresh = last!!.tracks.single()
        assertEquals(newTrackId, fresh.id)
        assertNotEquals(oldId, fresh.id)
        assertTrue("new track IDs are created after a new scene", fresh.id > oldId)
        assertEquals(TrackStatus.CONFIRMED, fresh.status)
        assertEquals("PERSON", fresh.label)
        assertTrue(fresh.classStable)
        assertFalse(fresh.cameraStale)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(fresh, selected = false))
    }

    // Scenario 1: stationary camera, stationary scene.
    @Test
    fun stationaryCameraAndStationarySceneKeepsStableTrackAndFreshOverlay() {
        val motionEngine = MotionDetectionEngine()
        val tracker = ObjectTrackingEngine()
        val w = 120
        val h = 160
        var t = 0L
        motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 50, 80), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L
        val ids = mutableSetOf<Long>()
        var last: TrackingFrameResult? = null
        for (i in 0 until 5) {
            val motion = motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 50, 80), w, h), t, MotionSensitivity.MEDIUM)
            assertTrue(motion.globalMotionReliable)
            assertFalse(motion.globalMotionExcessive)
            assertEquals(0f, motion.contentShiftX, 0.01f)
            assertEquals(0f, motion.contentShiftY, 0.01f)
            last = tracker.update(listOf(aiDet(50f / w, 80f / h, classId = 39, label = "BOTTLE")), t, aspect)
            val outcome = tracker.onCameraMotion(
                motion.contentShiftX, motion.contentShiftY, aspect,
                motion.globalMotionConfidence, motion.globalMotionReliable, motion.globalMotionExcessive, t
            )
            assertFalse("stationary scene has no significant camera motion", outcome.significant)
            last.tracks.filter { it.isOverlayVisible }.forEach { ids.add(it.id) }
            t += aiFrameMs
        }
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals(1, ids.size)
        assertEquals("BOTTLE", track.label)
        assertTrue(track.classStable)
        assertFalse(track.cameraStale)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))
    }

    // Scenario 2: stationary camera, moving object.
    @Test
    fun stationaryCameraWithMovingObjectKeepsIdAndClassWithoutCameraSuppression() {
        val motionEngine = MotionDetectionEngine()
        val tracker = ObjectTrackingEngine()
        val w = 120
        val h = 160
        var t = 0L
        motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 24, 80), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L
        val ids = mutableSetOf<Long>()
        var sawSignificant = false
        var last: TrackingFrameResult? = null
        for (step in 1..7) {
            val objectX = 24 + step * 5
            val motion = motionEngine.analyze(
                GrayFrame(scene(w, h, 0, 0, objectX, 80, objectSize = 22), w, h), t, MotionSensitivity.MEDIUM
            )
            assertFalse("moving object must not look like excessive camera motion", motion.globalMotionExcessive)
            assertTrue("background camera estimate is still reliable", motion.globalMotionReliable)
            last = tracker.update(
                listOf(aiDet(objectX.toFloat() / w, 80f / h, w = 0.18f, h = 0.16f, classId = 2, label = "CAR")),
                t,
                aspect
            )
            val outcome = tracker.onCameraMotion(
                motion.contentShiftX, motion.contentShiftY, aspect,
                motion.globalMotionConfidence, motion.globalMotionReliable, motion.globalMotionExcessive, t
            )
            if (outcome.significant) sawSignificant = true
            last.tracks.filter { it.isOverlayVisible }.forEach { ids.add(it.id) }
            t += aiFrameMs
        }
        assertFalse("object motion must not trigger camera-motion suppression", sawSignificant)
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals(1, ids.size)
        assertEquals("CAR", track.label)
        assertTrue(track.classStable)
        assertFalse(track.cameraStale)
        assertTrue(track.centerX > 0.45f)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))
    }

    // Scenario 3: moving camera with a stationary scene, using real motion frames.
    @Test
    fun movingCameraWithStationarySceneHidesStalePredictionsAndKeepsId() {
        val motionEngine = MotionDetectionEngine()
        val tracker = ObjectTrackingEngine()
        val w = 120
        val h = 160
        var t = 0L
        motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 40, 80), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L
        val ids = mutableSetOf<Long>()
        var sawSignificant = false
        var staleWasHidden = true
        var last: TrackingFrameResult? = null
        for (step in 1..8) {
            val shift = step * 2
            val objectX = 40 + shift
            val motion = motionEngine.analyze(
                GrayFrame(scene(w, h, shift, 0, objectX, 80), w, h), t, MotionSensitivity.MEDIUM
            )
            assertTrue("pan measured reliably at step $step", motion.globalMotionReliable)
            assertFalse("2 px/frame pan is not excessive at step $step", motion.globalMotionExcessive)
            assertTrue("content shift is positive at step $step: ${motion.contentShiftX}", motion.contentShiftX > 0.008f)
            val result = tracker.update(
                listOf(aiDet(objectX.toFloat() / w, 80f / h, w = 0.20f, h = 0.15f, classId = 2, label = "CAR")),
                t,
                aspect
            )
            last = result
            val outcome = tracker.onCameraMotion(
                motion.contentShiftX, motion.contentShiftY, aspect,
                motion.globalMotionConfidence, motion.globalMotionReliable, motion.globalMotionExcessive, t
            )
            if (outcome.significant) {
                sawSignificant = true
                val snap = tracker.predictOnly(t)
                if (snap.tracks.any { it.isOverlayVisible }) staleWasHidden = false
                if (planCameraOverlays(snap.tracks, emptyList(), false).aiTracks.isNotEmpty()) {
                    staleWasHidden = false
                }
            }
            result.tracks.filter { it.isOverlayVisible }.forEach { ids.add(it.id) }
            t += 120L
        }
        assertTrue("slow pan accumulates to significant camera movement", sawSignificant)
        assertTrue("old predictions are hidden after significant camera movement", staleWasHidden)
        val track = last!!.tracks.single()
        assertEquals("one persistent ID through the pan", 1, ids.size)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("CAR", track.label)
        assertTrue(track.classStable)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))
    }

    // Scenario 4: moving camera with a moving object.
    @Test
    fun movingCameraWithMovingObjectKeepsTrackIdAndClass() {
        val motionEngine = MotionDetectionEngine()
        val tracker = ObjectTrackingEngine()
        val w = 120
        val h = 160
        var t = 0L
        motionEngine.analyze(GrayFrame(scene(w, h, 0, 0, 40, 80), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L
        val ids = mutableSetOf<Long>()
        var sawSignificant = false
        var last: TrackingFrameResult? = null
        for (step in 1..8) {
            val cameraShift = step * 2
            val objectX = 40 + cameraShift + step * 2
            val motion = motionEngine.analyze(
                GrayFrame(scene(w, h, cameraShift, 0, objectX, 80, objectSize = 22), w, h),
                t,
                MotionSensitivity.MEDIUM
            )
            assertTrue(motion.globalMotionReliable)
            val result = tracker.update(
                listOf(aiDet(objectX.toFloat() / w, 80f / h, w = 0.18f, h = 0.16f, classId = 2, label = "CAR")),
                t,
                aspect
            )
            last = result
            val outcome = tracker.onCameraMotion(
                motion.contentShiftX, motion.contentShiftY, aspect,
                motion.globalMotionConfidence, motion.globalMotionReliable, motion.globalMotionExcessive, t
            )
            if (outcome.significant) sawSignificant = true
            result.tracks.filter { it.isOverlayVisible }.forEach { ids.add(it.id) }
            t += 120L
        }
        assertTrue("camera pan is detected while the object also moves", sawSignificant)
        val track = last!!.tracks.single()
        assertEquals("moving object keeps one ID under camera motion", 1, ids.size)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("CAR", track.label)
        assertTrue(track.classStable)
        assertFalse(track.cameraStale)
        assertTrue("track follows the moving object", track.centerX > 0.55f)
    }

    /** Textured frame with optional scene shift and one bright square. */
    private fun scene(
        w: Int,
        h: Int,
        shiftX: Int,
        shiftY: Int,
        objectX: Int?,
        objectY: Int,
        objectSize: Int = 24
    ): IntArray {
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = textured(x - shiftX, y - shiftY)
            }
        }
        if (objectX != null) {
            val half = objectSize / 2
            for (y in (objectY - half).coerceAtLeast(0)..(objectY + half).coerceAtMost(h - 1)) {
                for (x in (objectX - half).coerceAtLeast(0)..(objectX + half).coerceAtMost(w - 1)) {
                    pixels[y * w + x] = (pixels[y * w + x] + 90).coerceIn(0, 255)
                }
            }
        }
        return pixels
    }

    private fun textured(x: Int, y: Int): Int {
        val hash = (x * 73856093) xor (y * 19349663) xor (-0x61c88647)
        val fine = (hash xor (hash ushr 13)) and 0x3F
        val broad = ((x * 7 + y * 11) and 0x3F) / 2
        return 55 + fine + broad
    }
}
