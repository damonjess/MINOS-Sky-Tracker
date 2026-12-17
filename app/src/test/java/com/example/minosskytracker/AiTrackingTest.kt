package com.example.minosskytracker

import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TrackDetection
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackingFrameResult
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 2C tracker tests using labelled AI detections (COCO class ids and labels). */
class AiTrackingTest {

    private val aspect = 0.75f
    private val aiFrameMs = 250L

    private fun aiDet(
        cx: Float,
        cy: Float,
        w: Float = 0.16f,
        h: Float = 0.24f,
        confidence: Float = 0.80f,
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

    @Test
    fun aiDetectionRetainsSameIdLabelAndBoxAcrossSuccessiveFrames() {
        val engine = ObjectTrackingEngine()
        val ids = mutableSetOf<Long>()
        var t = 0L
        var last: TrackingFrameResult? = null
        for (i in 0 until 10) {
            val x = 0.20f + 0.06f * i
            val result = update(engine, listOf(aiDet(x, 0.5f)), t)
            t += aiFrameMs
            last = result
            result.tracks.filter { it.isDisplayable }.forEach { ids.add(it.id) }
            if (i >= 2) {
                val track = result.tracks.single()
                assertEquals("frame $i status", TrackStatus.CONFIRMED, track.status)
                assertEquals("BOTTLE", track.label)
                assertEquals(39, track.classId)
                assertEquals(1, result.confirmedTargetCount)
                assertTrue(
                    "frame $i box follows detection: track=${track.centerX}, det=$x",
                    abs(track.centerX - x) < 0.08f
                )
                assertTrue(track.widthNorm > 0.10f && track.heightNorm > 0.15f)
            }
        }
        assertEquals("one persistent ID for the whole movement", 1, ids.size)
        val track = last!!.tracks.single()
        assertEquals(10, track.observationCount)
        assertEquals(0, track.missedObservations)
    }

    @Test
    fun predictOnlyProjectsBetweenAiFramesWithoutChangingObservations() {
        val engine = ObjectTrackingEngine()
        update(engine, listOf(aiDet(0.20f, 0.5f)), 0L)
        update(engine, listOf(aiDet(0.26f, 0.5f)), 250L)
        val confirmed = update(engine, listOf(aiDet(0.32f, 0.5f)), 500L)
        val track = confirmed.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        val id = track.id
        val xAtUpdate = track.centerX

        val projected = engine.predictOnly(750L)
        val projectedTrack = projected.tracks.single()
        assertEquals(id, projectedTrack.id)
        assertEquals(TrackStatus.CONFIRMED, projectedTrack.status)
        assertEquals("projection is not an observation", 3, projectedTrack.observationCount)
        assertTrue("projected box moves forward", projectedTrack.centerX > xAtUpdate)

        // A long projection must not expire or miss the track.
        val far = engine.predictOnly(10_000L)
        assertEquals(TrackStatus.CONFIRMED, far.tracks.single().status)
        assertEquals(3, far.tracks.single().observationCount)

        // The next real AI observation keeps the same ID.
        val next = update(engine, listOf(aiDet(0.38f, 0.5f)), 750L)
        assertEquals(id, next.tracks.single().id)
        assertEquals(TrackStatus.CONFIRMED, next.tracks.single().status)
        assertEquals(4, next.tracks.single().observationCount)
    }

    @Test
    fun multipleSeparateAiObjectsKeepSeparateIdsAndLabels() {
        val engine = ObjectTrackingEngine()
        val ids = mutableSetOf<Long>()
        var t = 0L
        for (i in 0 until 8) {
            val bottleX = 0.22f + 0.03f * i
            val personX = 0.78f - 0.03f * i
            val result = update(
                engine,
                listOf(
                    aiDet(bottleX, 0.55f, w = 0.14f, h = 0.24f, classId = 39, label = "BOTTLE"),
                    aiDet(personX, 0.45f, w = 0.18f, h = 0.32f, classId = 0, label = "PERSON")
                ),
                t
            )
            t += aiFrameMs
            if (i >= 2) {
                val displayable = result.tracks.filter { it.isDisplayable }
                assertEquals("frame $i two separate objects", 2, displayable.size)
                assertEquals(2, result.confirmedTargetCount)
                displayable.forEach { ids.add(it.id) }
                val bottle = displayable.single { it.label == "BOTTLE" }
                val person = displayable.single { it.label == "PERSON" }
                assertTrue(abs(bottle.centerX - bottleX) < 0.08f)
                assertTrue(abs(person.centerX - personX) < 0.08f)
                assertTrue(bottle.centerX < person.centerX)
            }
        }
        assertEquals("two persistent IDs", 2, ids.size)
    }

    @Test
    fun missingAiDetectionsCoastThenReacquireSameId() {
        val engine = ObjectTrackingEngine()
        update(engine, listOf(aiDet(0.30f, 0.5f)), 0L)
        update(engine, listOf(aiDet(0.35f, 0.5f)), 250L)
        val confirmed = update(engine, listOf(aiDet(0.40f, 0.5f)), 500L)
        val id = confirmed.tracks.single().id

        val coast1 = update(engine, emptyList(), 750L)
        assertEquals(TrackStatus.COASTING, coast1.tracks.single().status)
        assertEquals(id, coast1.tracks.single().id)
        val coast2 = update(engine, emptyList(), 1000L)
        assertEquals(TrackStatus.COASTING, coast2.tracks.single().status)
        assertEquals(id, coast2.tracks.single().id)

        // Reappears near the predicted position after two missed AI frames.
        val reacquired = update(engine, listOf(aiDet(0.50f, 0.5f)), 1250L)
        val track = reacquired.tracks.single()
        assertEquals(id, track.id)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("BOTTLE", track.label)
        assertEquals(4, track.observationCount)

        // Miss long enough to become LOST, then reacquire the same ID before expiry.
        update(engine, emptyList(), 1500L)
        update(engine, emptyList(), 2000L)
        val lost = update(engine, emptyList(), 2500L)
        assertEquals(TrackStatus.LOST, lost.tracks.single().status)
        assertEquals(id, lost.tracks.single().id)
        assertEquals(0, lost.confirmedTargetCount)

        val fromLost = update(engine, listOf(aiDet(0.65f, 0.5f)), 2750L)
        assertEquals(id, fromLost.tracks.single().id)
        assertEquals(TrackStatus.CONFIRMED, fromLost.tracks.single().status)
        assertEquals("BOTTLE", fromLost.tracks.single().label)
    }

    @Test
    fun longObstructionWithinExpiryReacquiresSameId() {
        val engine = ObjectTrackingEngine()
        update(engine, listOf(aiDet(0.50f, 0.5f)), 0L)
        update(engine, listOf(aiDet(0.50f, 0.5f)), 250L)
        val confirmed = update(engine, listOf(aiDet(0.50f, 0.5f)), 500L)
        val id = confirmed.tracks.single().id

        // 1.5 s without a detection: the track is LOST but not yet expired.
        val lost = update(engine, emptyList(), 2000L)
        assertEquals(TrackStatus.LOST, lost.tracks.single().status)
        assertEquals(id, lost.tracks.single().id)

        // Reappears 2.2 s after the last observation, inside the 2.6 s expiry.
        val reacquired = update(engine, listOf(aiDet(0.50f, 0.5f)), 2700L)
        assertEquals(id, reacquired.tracks.single().id)
        assertEquals(TrackStatus.CONFIRMED, reacquired.tracks.single().status)
        assertEquals("BOTTLE", reacquired.tracks.single().label)
    }

    @Test
    fun classConsistencyPrefersSameClassAndKeepsStableLabel() {
        val engine = ObjectTrackingEngine()
        update(engine, listOf(aiDet(0.50f, 0.5f)), 0L)
        update(engine, listOf(aiDet(0.50f, 0.5f)), 250L)
        val confirmed = update(engine, listOf(aiDet(0.50f, 0.5f)), 500L)
        val id = confirmed.tracks.single().id

        // A cup is closer, but the bottle detection is the same class as the track.
        val result = update(
            engine,
            listOf(
                aiDet(0.53f, 0.5f, classId = 41, label = "CUP"),
                aiDet(0.57f, 0.5f, classId = 39, label = "BOTTLE")
            ),
            750L
        )
        val bottle = result.tracks.single { it.id == id }
        assertEquals("BOTTLE", bottle.label)
        assertEquals(39, bottle.classId)
        assertTrue("track follows the same-class detection", bottle.centerX > 0.55f)
        assertNotNull(result.tracks.firstOrNull { it.label == "CUP" && it.id != id })

        // A lower-confidence different class must not rename the track.
        val relabel = update(
            engine,
            listOf(aiDet(bottle.centerX, 0.5f, confidence = 0.45f, classId = 41, label = "CUP")),
            1000L
        )
        val stillBottle = relabel.tracks.single { it.id == id }
        assertEquals("BOTTLE", stillBottle.label)
        assertEquals(39, stillBottle.classId)
    }

    @Test
    fun lowConfidenceAiDetectionDoesNotStartATrack() {
        val engine = ObjectTrackingEngine()
        val result = update(engine, listOf(aiDet(0.5f, 0.5f, confidence = 0.05f)), 0L)
        assertTrue(result.tracks.isEmpty())
        assertEquals(0, result.confirmedTargetCount)
    }
}
