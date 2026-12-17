package com.example.minosskytracker

import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.tracking.KalmanTracker
import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackingConfig
import com.example.minosskytracker.tracking.TrackingFrameResult
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObjectTrackingEngineTest {

    private val aspect = 0.75f
    private val frameMs = 80L

    private fun det(
        cx: Float,
        cy: Float,
        w: Float = 0.14f,
        h: Float = 0.14f,
        confidence: Float = 0.7f,
        timestampMs: Long = 0L
    ) = MotionDetection(
        id = 0L,
        centerX = cx,
        centerY = cy,
        widthNorm = w,
        heightNorm = h,
        areaPx = 200,
        motionMagnitude = 40f,
        directionDegrees = null,
        confidence = confidence,
        timestampMs = timestampMs,
        reliable = true
    )

    private fun update(
        engine: ObjectTrackingEngine,
        detections: List<MotionDetection>,
        timeMs: Long
    ): TrackingFrameResult = engine.update(detections, timeMs, aspect)

    // 1. A moving object retains the same ID across multiple frames.
    @Test
    fun movingObjectRetainsSameIdAcrossFrames() {
        val engine = ObjectTrackingEngine()
        val ids = mutableSetOf<Long>()
        var last: TrackingFrameResult? = null
        var t = 0L
        for (i in 0 until 12) {
            val x = 0.18f + 0.05f * i
            val result = update(engine, listOf(det(x, 0.5f)), t)
            t += frameMs
            last = result
            result.tracks.filter { it.isDisplayable }.forEach { ids.add(it.id) }
            if (i >= 2) {
                val track = result.tracks.single()
                assertEquals("frame $i", TrackStatus.CONFIRMED, track.status)
                assertTrue(
                    "box must follow the object at frame $i: cx=${track.centerX}, x=$x",
                    abs(track.centerX - x) < 0.06f
                )
                assertTrue(abs(track.centerY - 0.5f) < 0.05f)
                assertTrue(track.widthNorm > 0.05f && track.heightNorm > 0.05f)
                assertEquals(1, result.confirmedTargetCount)
                assertEquals(0, result.tentativeCount)
            }
        }
        assertEquals("one persistent ID for the whole movement", 1, ids.size)
        val track = last!!.tracks.single()
        assertEquals(12, track.observationCount)
        assertEquals(0, track.missedObservations)
        assertEquals(0, track.consecutiveMissed)
        assertTrue(track.lastObservationMs == t - frameMs)
        assertTrue(track.confidence > 0.2f)
    }

    // 2. A target moving steadily across the image keeps the box without flicker.
    @Test
    fun steadyTargetMovesAcrossImageWithoutFlicker() {
        val engine = ObjectTrackingEngine()
        val ids = mutableListOf<Long>()
        val centres = mutableListOf<Float>()
        var t = 0L
        for (i in 0 until 28) {
            val x = 0.14f + 0.026f * i
            val result = update(engine, listOf(det(x, 0.5f)), t)
            t += frameMs
            if (i >= 2) {
                val displayable = result.tracks.filter { it.isDisplayable }
                assertEquals("frame $i: one visible track", 1, displayable.size)
                val track = result.tracks.single()
                assertEquals("frame $i: stays confirmed", TrackStatus.CONFIRMED, track.status)
                assertEquals("frame $i: hit every frame", i + 1, track.observationCount)
                assertTrue(
                    "frame $i: box follows object (cx=${track.centerX}, x=$x)",
                    abs(track.centerX - x) < 0.06f
                )
                ids.add(track.id)
                centres.add(track.centerX)
            }
        }
        assertEquals("ID never changes", 1, ids.toSet().size)
        for (i in 1 until centres.size) {
            val step = centres[i] - centres[i - 1]
            assertTrue("centre advances at step $i (step=$step)", step > 0f)
            assertTrue("no jump at step $i (step=$step)", step < 0.06f)
        }
    }

    // 3. Small variations in detected coordinates are smoothed.
    @Test
    fun smallCoordinateVariationsAreSmoothed() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var rawYErrorSum = 0f
        var smoothYErrorSum = 0f
        var rawStepSum = 0f
        var smoothStepSum = 0f
        var previousRawY = 0f
        var previousSmoothY = 0f
        var errorFrames = 0
        for (i in 0 until 36) {
            val trueX = 0.2f + 0.012f * i
            val trueY = 0.5f
            // High-frequency measurement jitter around the true track.
            val jitterY = if (i % 2 == 0) 0.016f else -0.016f
            val jitterX = if (i % 2 == 0) 0.006f else -0.006f
            val measuredY = trueY + jitterY
            val result = update(engine, listOf(det(trueX + jitterX, measuredY)), t)
            t += frameMs
            if (i >= 10) {
                val track = result.tracks.single()
                assertEquals(TrackStatus.CONFIRMED, track.status)
                rawYErrorSum += abs(measuredY - trueY)
                smoothYErrorSum += abs(track.centerY - trueY)
                rawStepSum += abs(measuredY - previousRawY)
                smoothStepSum += abs(track.centerY - previousSmoothY)
                errorFrames++
            }
            previousRawY = measuredY
            previousSmoothY = result.tracks.single().centerY
        }
        assertTrue("test needs samples", errorFrames > 20)
        assertTrue(
            "smoothed y error ($smoothYErrorSum) must be lower than raw ($rawYErrorSum)",
            smoothYErrorSum < rawYErrorSum * 0.75f
        )
        assertTrue(
            "smoothed steps ($smoothStepSum) must be smaller than raw steps ($rawStepSum)",
            smoothStepSum < rawStepSum * 0.60f
        )
    }

    // 4. Temporary missed detections preserve the track and show a prediction.
    @Test
    fun missedDetectionsKeepTrackCoastingWithPrediction() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var trackId = -1L
        var lastObservedAt = 0L
        for (i in 0 until 8) {
            val result = update(engine, listOf(det(0.2f + 0.05f * i, 0.5f)), t)
            if (i >= 2) {
                trackId = result.tracks.single().id
                lastObservedAt = t
            }
            t += frameMs
        }
        var last: TrackingFrameResult? = null
        repeat(3) {
            last = update(engine, emptyList(), t)
            t += frameMs
        }
        val result = last!!
        val coasting = result.tracks.single()
        assertEquals(trackId, coasting.id)
        assertEquals(TrackStatus.COASTING, coasting.status)
        assertTrue(coasting.isPredicted)
        assertTrue(coasting.isDisplayable)
        assertEquals(8, coasting.observationCount)
        assertEquals(3, coasting.missedObservations)
        assertEquals(3, coasting.consecutiveMissed)
        assertEquals(lastObservedAt, coasting.lastObservationMs)
        // The predicted centre moves forward, but the last observed centre is unchanged.
        assertEquals(0.55f, coasting.lastObservedCenterX, 1e-4f)
        assertEquals(0.5f, coasting.lastObservedCenterY, 1e-4f)
        assertTrue(
            "prediction must continue along the motion path",
            coasting.centerX > coasting.lastObservedCenterX
        )
        assertEquals("prediction adds no trail points", 8, coasting.trail.size)
        assertEquals(1, result.confirmedTargetCount)
        assertEquals(1, result.coastingCount)
    }

    // 5. Reacquisition after a brief interruption keeps the same ID.
    @Test
    fun briefInterruptionReacquiresSameTrackId() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        var lastX = 0f
        for (i in 0 until 8) {
            lastX = 0.2f + 0.05f * i
            val result = update(engine, listOf(det(lastX, 0.5f)), t)
            if (i >= 2) id = result.tracks.single().id
            t += frameMs
        }
        var coasting: TrackingFrameResult? = null
        repeat(3) {
            coasting = update(engine, emptyList(), t)
            t += frameMs
        }
        assertEquals(TrackStatus.COASTING, coasting!!.tracks.single().status)

        // The object reappears four frames after its last observation.
        val reappearX = lastX + 0.05f * 4
        val result = update(engine, listOf(det(reappearX, 0.5f)), t)
        t += frameMs
        val track = result.tracks.single()
        assertEquals(id, track.id)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals(9, track.observationCount)
        assertEquals(0, track.consecutiveMissed)
        assertEquals(3, track.missedObservations)
        assertEquals(t - frameMs, track.lastObservationMs)
        assertEquals(1, result.confirmedTargetCount)
        assertEquals(0, result.tentativeCount)
        assertTrue(
            "box snaps back onto the reacquired detection",
            abs(track.centerX - reappearX) < 0.06f
        )
    }

    // 6. A genuinely disappeared target becomes LOST and eventually expires.
    @Test
    fun disappearedTargetCoastsThenIsLostAndExpires() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 6) {
            val result = update(engine, listOf(det(0.4f, 0.5f)), t)
            id = result.tracks.single().id
            t += frameMs
        }
        val lastObservedAt = 5 * frameMs
        var sawCoasting = false
        var sawLost = false
        var removed = false
        var expiredAtMs = -1L
        var finalResult: TrackingFrameResult? = null
        var steps = 0
        while (steps < 40) {
            val result = update(engine, emptyList(), t)
            finalResult = result
            val elapsed = t - lastObservedAt
            val track = result.tracks.firstOrNull { it.id == id }
            if (elapsed <= 1120L) {
                assertNotNull("track must still exist at ${elapsed}ms", track)
                assertEquals("track must still coast at ${elapsed}ms", TrackStatus.COASTING, track!!.status)
                sawCoasting = true
            }
            if (elapsed in 1280L..2480L) {
                assertNotNull("track must be LOST, not expired, at ${elapsed}ms", track)
                assertEquals("track must be LOST at ${elapsed}ms", TrackStatus.LOST, track!!.status)
                assertFalse("LOST track is not displayed", track.isDisplayable)
                sawLost = true
            }
            if (track == null) {
                removed = true
                expiredAtMs = elapsed
                assertTrue("expired ID reported", result.expiredTrackIds.contains(id))
                assertEquals(0, result.confirmedTargetCount)
                break
            }
            assertNotEquals(TrackStatus.EXPIRED, track.status)
            t += frameMs
            steps++
        }
        assertTrue("coasting was observed", sawCoasting)
        assertTrue("LOST state was observed", sawLost)
        assertTrue("track was removed", removed)
        assertTrue("expiry at about 2.4-2.8 s, was ${expiredAtMs}ms", expiredAtMs in 2400L..2800L)
        assertEquals(0, finalResult!!.tracks.size)
    }

    // 7. Two separate targets keep different IDs.
    @Test
    fun twoSeparateTargetsKeepDifferentIds() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var idA = -1L
        var idB = -1L
        for (k in 0 until 10) {
            val aX = 0.18f + 0.02f * k
            val bX = 0.80f - 0.02f * k
            val result = update(engine, listOf(det(aX, 0.28f), det(bX, 0.72f)), t)
            t += frameMs
            val displayable = result.tracks.filter { it.isDisplayable }
            if (k >= 2) {
                assertEquals(2, displayable.size)
                val a = displayable.minByOrNull { it.centerY }!!
                val b = displayable.maxByOrNull { it.centerY }!!
                assertTrue(abs(a.centerY - 0.28f) < 0.06f)
                assertTrue(abs(b.centerY - 0.72f) < 0.06f)
                if (idA < 0L) {
                    idA = a.id
                    idB = b.id
                } else {
                    assertEquals("target A keeps its ID", idA, a.id)
                    assertEquals("target B keeps its ID", idB, b.id)
                }
            }
        }
        assertTrue(idA > 0L && idB > 0L)
        assertNotEquals(idA, idB)
    }

    // 8. Two targets passing near one another do not swap IDs.
    @Test
    fun twoTargetsPassingNearEachOtherDoNotSwapIds() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        val idsA = mutableSetOf<Long>()
        val idsB = mutableSetOf<Long>()
        var prevAX = Float.MAX_VALUE
        var prevBX = -Float.MAX_VALUE
        for (k in 0 until 11) {
            // A moves right on y=0.455, B moves left on y=0.545. They pass at x=0.50.
            val aX = 0.10f + 0.08f * k
            val bX = 0.90f - 0.08f * k
            val result = update(
                engine,
                listOf(
                    det(aX, 0.455f, w = 0.10f, h = 0.10f),
                    det(bX, 0.545f, w = 0.10f, h = 0.10f)
                ),
                t
            )
            t += frameMs
            if (k >= 2) {
                assertEquals(2, result.tracks.count { it.isDisplayable })
                val a = result.tracks.minByOrNull { it.centerY }!!
                val b = result.tracks.maxByOrNull { it.centerY }!!
                assertTrue("A stays on its row at k=$k (y=${a.centerY})", abs(a.centerY - 0.455f) < 0.05f)
                assertTrue("B stays on its row at k=$k (y=${b.centerY})", abs(b.centerY - 0.545f) < 0.05f)
                idsA.add(a.id)
                idsB.add(b.id)
                if (k >= 3) {
                    assertTrue("A keeps moving right at k=$k (x=${a.centerX})", a.centerX > prevAX)
                    assertTrue("B keeps moving left at k=$k (x=${b.centerX})", b.centerX < prevBX)
                }
                prevAX = a.centerX
                prevBX = b.centerX
            }
        }
        assertEquals("target A keeps one ID through the crossing", 1, idsA.size)
        assertEquals("target B keeps one ID through the crossing", 1, idsB.size)
        assertNotEquals(idsA.first(), idsB.first())
        val finalResult = update(
            engine,
            listOf(
                det(0.10f + 0.08f * 11, 0.455f, w = 0.10f, h = 0.10f),
                det(0.90f - 0.08f * 11, 0.545f, w = 0.10f, h = 0.10f)
            ),
            t
        )
        val finalA = finalResult.tracks.minByOrNull { it.centerY }!!
        val finalB = finalResult.tracks.maxByOrNull { it.centerY }!!
        assertTrue(finalA.centerX > 0.90f)
        assertTrue(finalB.centerX < 0.10f)
    }

    // 9. A new unrelated detection receives a new ID.
    @Test
    fun newUnrelatedDetectionGetsNewId() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var existingId = -1L
        repeat(6) {
            val result = update(engine, listOf(det(0.22f, 0.5f)), t)
            existingId = result.tracks.single().id
            t += frameMs
        }
        var newId = -1L
        repeat(5) {
            val result = update(engine, listOf(det(0.22f, 0.5f), det(0.82f, 0.3f)), t)
            t += frameMs
            val original = result.tracks.first { it.id == existingId }
            assertEquals(TrackStatus.CONFIRMED, original.status)
            val other = result.tracks.firstOrNull { it.id != existingId && it.isDisplayable }
            if (other != null) {
                newId = other.id
                assertTrue(abs(other.centerX - 0.82f) < 0.06f)
                assertTrue(abs(other.centerY - 0.3f) < 0.06f)
            }
        }
        assertTrue("new target confirmed", newId > 0L)
        assertNotEquals(existingId, newId)
        val last = update(engine, listOf(det(0.22f, 0.5f), det(0.82f, 0.3f)), t)
        val displayIds = last.tracks.filter { it.isDisplayable }.map { it.id }
        assertTrue(displayIds.containsAll(listOf(existingId, newId)))
        assertEquals(1, last.tracks.count { it.id == existingId })
        assertEquals(1, last.tracks.count { it.id == newId })
    }

    // 10. Capture Target selects the correct (nearest) confirmed target near the reticle.
    @Test
    fun captureTargetSelectsNearestConfirmedTrackNearReticle() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var nearId = -1L
        var midId = -1L
        repeat(5) { frame ->
            val result = update(
                engine,
                listOf(
                    det(0.52f, 0.51f, w = 0.10f, h = 0.10f), // nearest to reticle centre
                    det(0.50f, 0.60f, w = 0.10f, h = 0.10f), // inside reticle radius, farther
                    det(0.20f, 0.25f, w = 0.10f, h = 0.10f)  // far outside
                ),
                t
            )
            t += frameMs
            if (frame == 4) {
                assertEquals(3, result.tracks.size)
                assertTrue(result.tracks.all { it.status == TrackStatus.CONFIRMED })
                nearId = result.tracks.first {
                    abs(it.centerX - 0.52f) < 0.03f && abs(it.centerY - 0.51f) < 0.03f
                }.id
                midId = result.tracks.first {
                    abs(it.centerX - 0.50f) < 0.03f && abs(it.centerY - 0.60f) < 0.03f
                }.id
            }
        }
        val selected = engine.requestTargetLock()
        assertEquals(nearId, selected)
        assertNotEquals(midId, selected)
        assertEquals(nearId, engine.selectedTrackId())
        // Pressing capture again while locked keeps the same selection.
        assertEquals(nearId, engine.requestTargetLock())
    }

    // 11. Capture Target refuses an unsuitable distant target (and tentative targets).
    @Test
    fun captureTargetRefusesDistantOrUnconfirmedTargets() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        repeat(5) {
            update(engine, listOf(det(0.20f, 0.22f, w = 0.12f, h = 0.12f)), t)
            t += frameMs
        }
        assertNull("distant confirmed target must not be locked", engine.requestTargetLock())
        assertNull(engine.selectedTrackId())

        // A single-frame target at the reticle is tentative, so it is not suitable.
        val tentativeEngine = ObjectTrackingEngine()
        tentativeEngine.update(listOf(det(0.50f, 0.50f)), 0L, aspect)
        assertNull("tentative target must not be locked", tentativeEngine.requestTargetLock())

        // No tracks at all also fails safely.
        assertNull(ObjectTrackingEngine().requestTargetLock())
    }

    // 12. Releasing a selected target clears the lock.
    @Test
    fun selectedTargetCanBeReleasedAndLockedAgain() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        repeat(5) {
            val result = update(engine, listOf(det(0.5f, 0.5f, w = 0.10f, h = 0.10f)), t)
            id = result.tracks.single().id
            t += frameMs
        }
        assertEquals(id, engine.requestTargetLock())
        assertEquals(id, engine.releaseTarget())
        assertNull(engine.selectedTrackId())
        assertNull("releasing twice is safe", engine.releaseTarget())

        val result = update(engine, listOf(det(0.51f, 0.5f, w = 0.10f, h = 0.10f)), t)
        t += frameMs
        assertNull(result.selectedTrackId)
        assertEquals("same track can be locked again", id, engine.requestTargetLock())
        val followed = update(engine, listOf(det(0.52f, 0.5f, w = 0.10f, h = 0.10f)), t)
        assertEquals(id, followed.selectedTrackId)
        assertEquals(TrackStatus.CONFIRMED, followed.tracks.first { it.id == id }.status)
    }

    @Test
    fun lockRadiusCanBeMatchedToTheDrawnReticle() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        repeat(5) {
            // (0.50, 0.60) is 0.10 frame-heights from the centre:
            // inside the default 0.12 radius, outside a cropped-preview radius of 0.066.
            update(engine, listOf(det(0.50f, 0.60f, w = 0.10f, h = 0.10f)), t)
            t += frameMs
        }
        assertNull("outside the drawn cropped-preview reticle", engine.requestTargetLock(0.066f))
        assertTrue(engine.requestTargetLock(0.12f) != null)
    }

    @Test
    fun newDetectionReplacesOldestLostTrackWhenAtCapacity() {
        val engine = ObjectTrackingEngine(TrackingConfig(maxTracks = 2, maxTentativeTracks = 2))
        var t = 0L
        var keptId = -1L
        var lostId = -1L
        repeat(3) {
            val result = update(
                engine,
                listOf(
                    det(0.2f, 0.5f, w = 0.10f, h = 0.10f),
                    det(0.8f, 0.8f, w = 0.10f, h = 0.10f)
                ),
                t
            )
            t += frameMs
            if (t == 3 * frameMs) {
                keptId = result.tracks.first { abs(it.centerX - 0.2f) < 0.03f }.id
                lostId = result.tracks.first { abs(it.centerX - 0.8f) < 0.03f }.id
                assertTrue(result.tracks.all { it.status == TrackStatus.CONFIRMED })
            }
        }
        // The second target disappears until it is LOST (~1.3 s after its last hit).
        var last: TrackingFrameResult? = null
        repeat(16) {
            last = update(engine, listOf(det(0.2f, 0.5f, w = 0.10f, h = 0.10f)), t)
            t += frameMs
        }
        assertEquals(TrackStatus.LOST, last!!.tracks.first { it.id == lostId }.status)
        assertEquals(2, last!!.tracks.size)

        // A new, unrelated target appears while the track list is full.
        val result = update(
            engine,
            listOf(
                det(0.2f, 0.5f, w = 0.10f, h = 0.10f),
                det(0.6f, 0.2f, w = 0.10f, h = 0.10f)
            ),
            t
        )
        t += frameMs
        assertTrue("oldest LOST track is evicted for the new target", result.expiredTrackIds.contains(lostId))
        val newTrack = result.tracks.first { it.id != keptId }
        assertTrue(newTrack.id > lostId)
        assertEquals(TrackStatus.TENTATIVE, newTrack.status)
        assertEquals(1, result.tentativeCount)
        assertEquals(keptId, result.tracks.first { it.id == keptId }.id)

        // The new target confirms normally.
        repeat(2) {
            last = update(
                engine,
                listOf(
                    det(0.2f, 0.5f, w = 0.10f, h = 0.10f),
                    det(0.6f, 0.2f, w = 0.10f, h = 0.10f)
                ),
                t
            )
            t += frameMs
        }
        assertEquals(TrackStatus.CONFIRMED, last!!.tracks.first { it.id == newTrack.id }.status)
        assertEquals(2, last!!.confirmedTargetCount)
    }

    @Test
    fun singleFrameDetectionStaysTentativeUntilThreeObservations() {
        val engine = ObjectTrackingEngine()
        val first = update(engine, listOf(det(0.5f, 0.5f)), 0L)
        assertEquals(TrackStatus.TENTATIVE, first.tracks.single().status)
        assertFalse(first.tracks.single().isDisplayable)
        assertEquals(0, first.confirmedTargetCount)
        assertNull(engine.requestTargetLock())

        val second = update(engine, listOf(det(0.5f, 0.5f)), 80L)
        assertEquals(TrackStatus.TENTATIVE, second.tracks.single().status)
        assertFalse(second.tracks.single().isDisplayable)
        assertEquals(0, second.confirmedTargetCount)
        assertNull(engine.requestTargetLock())

        val third = update(engine, listOf(det(0.5f, 0.5f)), 160L)
        val track = third.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertTrue(track.isDisplayable)
        assertEquals(3, track.observationCount)
        assertEquals(1, third.confirmedTargetCount)
    }

    @Test
    fun unconfirmedTentativeTrackExpiresInsideConfirmationWindow() {
        val engine = ObjectTrackingEngine()
        update(engine, listOf(det(0.4f, 0.4f)), 0L)
        update(engine, listOf(det(0.4f, 0.4f)), 80L)
        var last = update(engine, emptyList(), 160L)
        assertEquals(TrackStatus.TENTATIVE, last.tracks.single().status)
        last = update(engine, emptyList(), 240L)
        assertEquals(TrackStatus.TENTATIVE, last.tracks.single().status)
        last = update(engine, emptyList(), 320L)
        assertTrue("tentative track must be dropped", last.tracks.isEmpty())
        assertEquals(0, last.confirmedTargetCount)
    }

    @Test
    fun noisyFrameCannotCreateDozensOfTracks() {
        val engine = ObjectTrackingEngine()
        val detections = (0 until 20).map { i ->
            det(
                0.08f + (i % 5) * 0.2f,
                0.1f + (i / 5) * 0.2f,
                w = 0.05f,
                h = 0.05f
            )
        }
        val result = update(engine, detections, 0L)
        assertEquals(TrackingConfig().maxNewTracksPerFrame, result.tracks.size)
        assertEquals(TrackingConfig().maxNewTracksPerFrame, result.tentativeCount)
        assertEquals(0, result.confirmedTargetCount)
        assertTrue(result.tracks.none { it.isDisplayable })
    }

    @Test
    fun lockSurvivesBriefCoastingButReleasesWhenTargetIsLost() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 8) {
            val result = update(
                engine,
                listOf(det(0.3f + 0.03f * i, 0.5f, w = 0.10f, h = 0.10f)),
                t
            )
            id = result.tracks.single().id
            if (i == 7) {
                assertEquals(TrackStatus.CONFIRMED, result.tracks.single().status)
                assertTrue(result.tracks.single().centerX in 0.45f..0.55f)
            }
            t += frameMs
        }
        assertEquals(id, engine.requestTargetLock())

        // Two missed frames: the track coasts and the lock stays.
        var result = update(engine, emptyList(), t)
        t += frameMs
        result = update(engine, emptyList(), t)
        t += frameMs
        assertEquals(TrackStatus.COASTING, result.tracks.single().status)
        assertEquals(id, result.selectedTrackId)
        assertNull(result.lockLostTrackId)

        // The target reappears: same ID and the lock is still held.
        result = update(engine, listOf(det(0.60f, 0.5f, w = 0.10f, h = 0.10f)), t)
        t += frameMs
        assertEquals(TrackStatus.CONFIRMED, result.tracks.single().status)
        assertEquals(id, result.tracks.single().id)
        assertEquals(id, result.selectedTrackId)
        assertNull(result.lockLostTrackId)

        // Now the target disappears for good. The lock releases at LOST (~1.2 s).
        val lastObservedAt = t - frameMs
        var releasedAtMs = -1L
        repeat(30) {
            result = update(engine, emptyList(), t)
            val elapsed = t - lastObservedAt
            val track = result.tracks.firstOrNull { it.id == id }
            if (elapsed <= 1120L) {
                assertNotNull("track still coasting at ${elapsed}ms", track)
                assertEquals(id, result.selectedTrackId)
                assertNull(result.lockLostTrackId)
            }
            if (releasedAtMs < 0L && track != null && track.status == TrackStatus.LOST) {
                releasedAtMs = elapsed
                assertNull("lock must be released when LOST", result.selectedTrackId)
                assertEquals("lock loss reported once", id, result.lockLostTrackId)
            }
            t += frameMs
        }
        assertTrue("lock released at LOST, was ${releasedAtMs}ms", releasedAtMs in 1200L..1600L)
    }

    @Test
    fun lostTrackIsReacquiredBeforeExpiryWithSameId() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var id = -1L
        repeat(5) {
            id = update(engine, listOf(det(0.5f, 0.5f)), t).tracks.single().id
            t += frameMs
        }
        var sawLost = false
        repeat(16) {
            val result = update(engine, emptyList(), t)
            if (result.tracks.single().status == TrackStatus.LOST) sawLost = true
            t += frameMs
        }
        assertTrue("track must pass through LOST", sawLost)
        val result = update(engine, listOf(det(0.5f, 0.5f)), t)
        val track = result.tracks.single()
        assertEquals(id, track.id)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals(6, track.observationCount)
        assertEquals(0, track.consecutiveMissed)
        assertEquals(1, result.confirmedTargetCount)
        assertEquals(1, track.trail.size)
    }

    @Test
    fun resetClearsTracksAndLockButKeepsIdsUnique() {
        val engine = ObjectTrackingEngine()
        var t = 0L
        var firstId = -1L
        repeat(4) {
            val result = update(engine, listOf(det(0.5f, 0.5f)), t)
            firstId = result.tracks.single().id
            t += frameMs
        }
        assertEquals(firstId, engine.requestTargetLock())
        assertEquals(firstId, engine.reset())
        assertNull(engine.selectedTrackId())

        val result = update(engine, listOf(det(0.5f, 0.5f)), t)
        assertTrue(result.tracks.isNotEmpty())
        assertTrue("IDs are not reused after reset", result.tracks.single().id > firstId)
        assertEquals(TrackStatus.TENTATIVE, result.tracks.single().status)
        assertNull(result.selectedTrackId)
        assertNull(result.lockLostTrackId)
    }

    @Test
    fun kalmanFilterSmoothsNoiseAndEstimatesVelocity() {
        val kalman = KalmanTracker()
        kalman.initialize(0.2f, 0.5f)
        val dt = 0.08f
        repeat(25) { i ->
            kalman.predict(dt)
            val noisyY = 0.5f + if (i % 2 == 0) 0.02f else -0.02f
            val x = 0.2f + 0.05f * (i + 1)
            kalman.update(x, noisyY)
        }
        // Velocity for +0.05 per 0.08 s is +0.625 normalised units/s.
        assertTrue("vx=${kalman.vx}", abs(kalman.vx - 0.625f) < 0.12f)
        assertTrue("vy=${kalman.vy}", abs(kalman.vy) < 0.2f)
        // The alternating y noise (+/-0.02) must not pass fully into the estimate.
        assertTrue("filtered y=${kalman.y}", abs(kalman.y - 0.5f) < 0.02f)

        val beforeX = kalman.x
        val uncertaintyBefore = kalman.positionUncertainty
        repeat(5) { kalman.predict(dt) }
        assertTrue("prediction advances along estimated velocity", kalman.x > beforeX)
        assertTrue(
            "position uncertainty grows while predicting without observations",
            kalman.positionUncertainty > uncertaintyBefore
        )
        val predictedY = kalman.y
        kalman.update(kalman.x, 0.5f)
        val dx = kalman.x - beforeX
        val dy = kalman.y - predictedY
        assertTrue("predicted centre moves", hypot(dx, dy) > 0f)
    }
}
