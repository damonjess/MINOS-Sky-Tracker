package com.example.minosskytracker

import com.example.minosskytracker.ai.AiDetection
import com.example.minosskytracker.ai.LetterboxTransform
import com.example.minosskytracker.ai.YoloV8Decoder
import com.example.minosskytracker.motion.GrayFrame
import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.motion.MotionDetectionEngine
import com.example.minosskytracker.motion.MotionSensitivity
import com.example.minosskytracker.motion.UnclassifiedMotionFilter
import com.example.minosskytracker.sky.ObservationMode
import com.example.minosskytracker.sky.SkyObservationPolicy
import com.example.minosskytracker.sky.SkyObservationTelemetry
import com.example.minosskytracker.sky.SkyTiling
import com.example.minosskytracker.tracking.FRESH_OBSERVATION_MS
import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TrackDetection
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackingConfig
import com.example.minosskytracker.tracking.TrackingFrameResult
import com.example.minosskytracker.ui.TrackOverlayStyle
import com.example.minosskytracker.ui.formatTrackOverlayLabel
import com.example.minosskytracker.ui.overlayStyle
import com.example.minosskytracker.ui.planCameraOverlays
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2D synthetic tests. These tests run on the JVM with synthetic model outputs,
 * synthetic frames and tracker detections. They are NOT physical-camera tests.
 */
class Phase2DSkyObservationTest {

    private val aspect = 120f / 160f
    private val aiFrameMs = 250L
    private val anchors = 8400
    private val rows = 84

    private data class BoxSpec(
        val anchor: Int,
        val xc: Float,
        val yc: Float,
        val w: Float,
        val h: Float,
        val classId: Int,
        val score: Float
    )

    private fun outputWith(vararg boxes: BoxSpec): FloatArray {
        val out = FloatArray(rows * anchors)
        for (b in boxes) {
            out[b.anchor] = b.xc
            out[anchors + b.anchor] = b.yc
            out[2 * anchors + b.anchor] = b.w
            out[3 * anchors + b.anchor] = b.h
            out[(4 + b.classId) * anchors + b.anchor] = b.score
        }
        return out
    }

    /** 480x640 upright frame letterboxed into 640x640: scale 1, padX 80, padY 0. */
    private val portraitTransform = LetterboxTransform(
        scale = 1f,
        padX = 80f,
        padY = 0f,
        srcWidth = 480,
        srcHeight = 640,
        inputSize = 640
    )

    private fun aiDet(
        cx: Float,
        cy: Float,
        w: Float = 0.03f,
        h: Float = 0.03f,
        confidence: Float = 0.36f,
        classId: Int = 4,
        label: String = "AIRPLANE"
    ) = TrackDetection(
        centerX = cx,
        centerY = cy,
        widthNorm = w,
        heightNorm = h,
        confidence = confidence,
        classId = classId,
        label = label
    )

    private fun skyEngine(): ObjectTrackingEngine =
        ObjectTrackingEngine().apply { setObservationMode(ObservationMode.SKY) }

    private fun update(
        engine: ObjectTrackingEngine,
        detections: List<TrackDetection>,
        timeMs: Long
    ): TrackingFrameResult = engine.update(detections, timeMs, aspect)

    // 1. Small aircraft detections.
    @Test
    fun skyModeDecodesSmallLowConfidenceAircraftThatGeneralModeMisses() {
        val decoder = YoloV8Decoder()
        val output = outputWith(
            // 4x4 model pixels = 0.0083 x 0.00625 of the frame, still above the old size limit.
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 4f, h = 4f, classId = 4, score = 0.24f)
        )
        assertTrue("general mode rejects 0.24 confidence", decoder.decode(output, portraitTransform).isEmpty())
        val detections = decoder.decode(
            output,
            portraitTransform,
            SkyObservationPolicy.SKY_PROFILE
        )
        assertEquals(1, detections.size)
        val aircraft = detections.single()
        assertEquals(4, aircraft.classId)
        assertEquals("AIRPLANE", aircraft.label)
        assertEquals(0.24f, aircraft.confidence, 1e-4f)
        assertTrue(aircraft.widthNorm < 0.02f && aircraft.heightNorm < 0.02f)
    }

    @Test
    fun skyModePrioritisesAirplaneAndBirdOverOtherClassesButRejectsWeakOtherClasses() {
        val decoder = YoloV8Decoder()
        val output = outputWith(
            BoxSpec(anchor = 0, xc = 250f, yc = 320f, w = 4f, h = 4f, classId = 39, score = 0.42f),
            BoxSpec(anchor = 1, xc = 430f, yc = 320f, w = 4f, h = 4f, classId = 4, score = 0.36f)
        )
        val general = decoder.decode(output, portraitTransform)
        assertEquals("BOTTLE", general.first().label)
        val sky = decoder.decode(output, portraitTransform, SkyObservationPolicy.SKY_PROFILE)
        assertEquals("AIRPLANE", sky.first().label)
        assertTrue(sky.any { it.label == "BOTTLE" })

        val weakNonSky = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 4f, h = 4f, classId = 2, score = 0.25f)
        )
        assertTrue(
            "sky mode does not relax non-priority class thresholds",
            decoder.decode(weakNonSky, portraitTransform, SkyObservationPolicy.SKY_PROFILE).isEmpty()
        )
    }

    @Test
    fun skyModeAcceptsVerySmallBoxesRejectedByTheGeneralMinimumSize() {
        val decoder = YoloV8Decoder()
        val output = outputWith(
            // 2x2 model pixels = 0.00417 x 0.00313, below the general 0.006 minimum.
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 2f, h = 2f, classId = 14, score = 0.70f)
        )
        assertTrue(decoder.decode(output, portraitTransform).isEmpty())
        val sky = decoder.decode(output, portraitTransform, SkyObservationPolicy.SKY_PROFILE)
        assertEquals(1, sky.size)
        assertEquals("BIRD", sky.single().label)
    }

    // 2. Small bird detections.
    @Test
    fun skyModeDecodesSmallLowConfidenceBirdAndKeepsStableSkyClassAtLowerConfidence() {
        val decoder = YoloV8Decoder()
        val output = outputWith(
            BoxSpec(anchor = 0, xc = 300f, yc = 360f, w = 3f, h = 3f, classId = 14, score = 0.26f)
        )
        assertTrue(decoder.decode(output, portraitTransform).isEmpty())
        val bird = decoder.decode(output, portraitTransform, SkyObservationPolicy.SKY_PROFILE).single()
        assertEquals(14, bird.classId)
        assertEquals("BIRD", bird.label)

        val general = ObjectTrackingEngine()
        val sky = skyEngine()
        var generalResult: TrackingFrameResult? = null
        var skyResult: TrackingFrameResult? = null
        var t = 0L
        for (i in 0 until 3) {
            // A real sky target moves; Sky mode requires motion evidence to confirm.
            val det = aiDet(0.50f + i * 0.008f, 0.50f, w = 0.02f, h = 0.02f, confidence = 0.34f, classId = 14, label = "BIRD")
            generalResult = update(general, listOf(det), t)
            skyResult = update(sky, listOf(det), t)
            t += aiFrameMs
        }
        val generalTrack = generalResult!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, generalTrack.status)
        assertEquals("UNKNOWN", generalTrack.label)
        assertFalse(generalTrack.classStable)

        val skyTrack = skyResult!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, skyTrack.status)
        assertEquals("BIRD", skyTrack.label)
        assertEquals(14, skyTrack.classId)
        assertTrue(skyTrack.classStable)
        assertEquals(0.34f, skyTrack.rawConfidence, 1e-4f)
    }

    // 3. Moving objects against a static sky background.
    @Test
    fun movingTargetAgainstStaticSkyBackgroundIsTrackedWithOneIdAndObservedState() {
        val motion = MotionDetectionEngine()
        val tracker = skyEngine()
        val w = 120
        val h = 160
        val sky = lowTextureSky(w, h)
        var t = 0L
        motion.analyze(GrayFrame(sky.copyOf(), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L

        val ids = mutableSetOf<Long>()
        var last: TrackingFrameResult? = null
        for (step in 1..5) {
            val objectX = 35 + step * 6
            val frame = withBrightSquare(sky, w, h, objectX, 80, size = 8, delta = 70)
            val motionResult = motion.analyze(GrayFrame(frame, w, h), t, MotionSensitivity.MEDIUM)
            if (step == 1) {
                // Very low texture can make global stabilisation unreliable, but the local
                // moving region is still retained by the Sky mode noise filter.
                val kept = UnclassifiedMotionFilter.filter(
                    motionResult.detections,
                    emptyList(),
                    ObservationMode.SKY
                )
                assertTrue("moving object on low-texture sky is recorded", kept.isNotEmpty())
                assertTrue(
                    kept.all {
                        it.confidence >= SkyObservationPolicy.SKY_MIN_MOTION_CONFIDENCE &&
                            it.motionMagnitude >= SkyObservationPolicy.SKY_MIN_MOTION_MAGNITUDE
                    }
                )
            }
            last = update(
                tracker,
                listOf(
                    aiDet(
                        objectX.toFloat() / w,
                        80f / h,
                        w = 0.03f,
                        h = 0.025f,
                        confidence = 0.35f,
                        classId = 14,
                        label = "BIRD"
                    )
                ),
                t
            )
            assertTrue(currentFrameOverlay(tracker, t))
            if (step >= 3) {
                last.tracks.filter { it.isDisplayable }.forEach { ids.add(it.id) }
            }
            t += aiFrameMs
        }
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("BIRD", track.label)
        assertTrue(track.classStable)
        assertFalse(track.cameraStale)
        assertEquals("one persistent ID", 1, ids.size)
        assertTrue(track.isObserved)
        assertFalse(track.isPredicted)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))
        assertFalse(formatTrackOverlayLabel(track, selected = false).endsWith(" PRED"))
    }

    private fun currentFrameOverlay(engine: ObjectTrackingEngine, nowMs: Long): Boolean {
        val snap = engine.predictOnly(nowMs)
        return snap.tracks.filter { it.isOverlayVisible }.all { it.isObserved }
    }

    // 4. Camera movement.
    @Test
    fun cameraMovementKeepsSkyModeCompensationAndHidesStalePredictions() {
        val motion = MotionDetectionEngine()
        val tracker = skyEngine()
        val w = 120
        val h = 160
        var t = 0L
        motion.analyze(GrayFrame(texturedScene(w, h, 0, 0, 40, 80), w, h), t, MotionSensitivity.MEDIUM)
        t += 80L
        val ids = mutableSetOf<Long>()
        var sawSignificant = false
        var last: TrackingFrameResult? = null
        for (step in 1..8) {
            val shift = step * 2
            // The bird moves across the frame on its own, in addition to camera pan.
            val objectX = 40 + shift + step * 3
            val frame = texturedScene(w, h, shift, 0, objectX, 80, objectSize = 18)
            val motionResult = motion.analyze(
                GrayFrame(frame, w, h),
                t,
                MotionSensitivity.MEDIUM
            )
            val result = update(
                tracker,
                listOf(
                    aiDet(
                        objectX.toFloat() / w,
                        80f / h,
                        w = 0.05f,
                        h = 0.05f,
                        confidence = 0.36f,
                        classId = 14,
                        label = "BIRD"
                    )
                ),
                t
            )
            last = result
            val outcome = tracker.onCameraMotion(
                motionResult.contentShiftX,
                motionResult.contentShiftY,
                aspect,
                motionResult.globalMotionConfidence,
                motionResult.globalMotionReliable,
                motionResult.globalMotionExcessive,
                t
            )
            if (outcome.significant) {
                sawSignificant = true
                val staleSnap = tracker.predictOnly(t)
                assertTrue(
                    "stale predictions are hidden after substantial camera motion",
                    staleSnap.tracks.none { it.isOverlayVisible }
                )
                assertTrue(
                    planCameraOverlays(staleSnap.tracks, emptyList(), false).aiTracks.isEmpty()
                )
            }
            result.tracks.filter { it.isOverlayVisible }.forEach { ids.add(it.id) }
            t += 120L
        }
        assertTrue("camera pan becomes significant in Sky mode", sawSignificant)
        val track = last!!.tracks.single()
        assertEquals("one persistent ID through camera pan", 1, ids.size)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("BIRD", track.label)
        assertFalse(track.cameraStale)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))
    }

    // 5. Multiple moving targets.
    @Test
    fun multipleSkyTargetsKeepSeparateIdsAndSkyTelemetryCounts() {
        val engine = skyEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        val ids = mutableSetOf<Long>()
        for (i in 0 until 5) {
            val dx = i * 0.004f
            last = update(
                engine,
                listOf(
                    aiDet(0.25f + dx, 0.25f, w = 0.03f, h = 0.03f, confidence = 0.36f, classId = 4, label = "AIRPLANE"),
                    aiDet(0.55f + dx, 0.50f, w = 0.025f, h = 0.025f, confidence = 0.34f, classId = 14, label = "BIRD"),
                    aiDet(0.30f - dx, 0.75f, w = 0.04f, h = 0.04f, confidence = 0.44f, classId = 62, label = "TV")
                ),
                t
            )
            if (i >= 2) last.tracks.filter { it.isDisplayable }.forEach { ids.add(it.id) }
            t += aiFrameMs
        }
        assertEquals("three separate persistent IDs", 3, ids.size)
        val displayable = last!!.tracks.filter { it.isDisplayable }
        assertEquals(3, displayable.size)
        assertTrue(displayable.any { it.label == "AIRPLANE" && it.classStable })
        assertTrue(displayable.any { it.label == "BIRD" && it.classStable })
        val unknown = displayable.single { it.label == "UNKNOWN" }
        assertEquals("TV", unknown.rawLabel)
        assertEquals(62, unknown.rawClassId)
        assertEquals(0.44f, unknown.rawConfidence, 1e-4f)
        assertFalse(unknown.classStable)

        val telemetry = SkyObservationTelemetry.summarize(
            mode = ObservationMode.SKY,
            tracks = last.tracks,
            unclassifiedMotion = emptyList(),
            selectedTrackId = null,
            nowMs = t,
            framesFresh = true
        )
        assertTrue(telemetry.active)
        assertEquals(3, telemetry.confirmedTargets)
        assertEquals(1, telemetry.airplaneCount)
        assertEquals(1, telemetry.birdCount)
        assertEquals(1, telemetry.unknownMovingCount)
        assertEquals(0, telemetry.predictedTargets)
        assertEquals(0, telemetry.unclassifiedMotionCount)
        assertEquals("IDLE", telemetry.selectedStatus)
        assertNull(telemetry.selectedTrackId)
    }

    // 6. Temporary target disappearance and reacquisition.
    @Test
    fun temporaryDisappearanceReacquiresSameSkyIdAndLabelsPredictionNotFresh() {
        val engine = skyEngine()
        var t = 0L
        var id = -1L
        for (i in 0 until 3) {
            val x = 0.48f + 0.02f * i
            val result = update(
                engine,
                listOf(
                    aiDet(x, 0.50f, w = 0.025f, h = 0.025f, confidence = 0.34f, classId = 14, label = "BIRD")
                ),
                t
            )
            id = result.tracks.single().id
            t += aiFrameMs
        }
        assertEquals(id, engine.requestTargetLock())
        val predictedBeforeMiss = engine.predictOnly(750L).tracks.single()
        assertEquals(750L, predictedBeforeMiss.ageMs)
        assertEquals(500L, predictedBeforeMiss.lastObservationMs)
        assertEquals(3, predictedBeforeMiss.observationCount)

        engine.onCameraMotion(
            shiftXNorm = 0f,
            shiftYNorm = 0f,
            frameAspect = aspect,
            confidence = 0.9f,
            reliable = true,
            excessive = false,
            nowMs = 750L
        )
        val coast = update(engine, emptyList(), 750L)
        val predicted = coast.tracks.single()
        assertEquals(id, predicted.id)
        assertEquals(TrackStatus.COASTING, predicted.status)
        assertTrue(predicted.isPredicted)
        assertFalse(predicted.isObserved)
        assertFalse(predicted.cameraStale)
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(predicted, selected = false))
        assertTrue(formatTrackOverlayLabel(predicted, selected = false).endsWith(" PRED"))
        assertTrue(planCameraOverlays(listOf(predicted), emptyList(), false).aiTracks.isNotEmpty())

        val coastTelemetry = SkyObservationTelemetry.summarize(
            mode = ObservationMode.SKY,
            tracks = coast.tracks,
            unclassifiedMotion = emptyList(),
            selectedTrackId = id,
            nowMs = 750L,
            framesFresh = true
        )
        assertEquals(0, coastTelemetry.confirmedTargets)
        assertEquals(1, coastTelemetry.predictedTargets)
        assertFalse(coastTelemetry.selectedObserved)
        assertTrue(coastTelemetry.selectedPredicted)
        assertEquals("LOCKED / PREDICTED", coastTelemetry.selectedStatus)
        assertEquals(250L, coastTelemetry.selectedLastObservedAgeMs)
        assertTrue(coastTelemetry.selectedDurationMs > 0L)

        val reacquireX = predicted.centerX + 0.015f
        val reacquired = update(
            engine,
            listOf(
                aiDet(reacquireX, 0.50f, w = 0.025f, h = 0.025f, confidence = 0.35f, classId = 14, label = "BIRD")
            ),
            1000L
        )
        val track = reacquired.tracks.single()
        assertEquals(id, track.id)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("BIRD", track.label)
        assertTrue(track.isObserved)
        assertFalse(track.isPredicted)
        assertEquals(1000L, track.lastObservationMs)
        assertTrue(track.ageMs > 0L)
        val direction = track.directionDegrees
        assertNotNull(direction)
        assertTrue("sky mode reports rightward movement: $direction", direction!! < 45f || direction > 315f)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))

        val reacquiredTelemetry = SkyObservationTelemetry.summarize(
            mode = ObservationMode.SKY,
            tracks = reacquired.tracks,
            unclassifiedMotion = emptyList(),
            selectedTrackId = id,
            nowMs = 1000L,
            framesFresh = true
        )
        assertEquals(1, reacquiredTelemetry.confirmedTargets)
        assertEquals(1, reacquiredTelemetry.birdCount)
        assertEquals(0, reacquiredTelemetry.predictedTargets)
        assertTrue(reacquiredTelemetry.selectedObserved)
        assertFalse(reacquiredTelemetry.selectedPredicted)
        assertEquals("LOCKED / OBSERVED", reacquiredTelemetry.selectedStatus)
    }

    // 7. Classification instability.
    @Test
    fun skyModeKeepsInconsistentOrWeakNonSkyClassesUnknown() {
        val sky = skyEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        val classes = listOf(62 to "TV", 2 to "CAR")
        for (i in 0 until 6) {
            val (classId, label) = classes[i % 2]
            last = update(
                sky,
                listOf(
                    aiDet(
                        0.50f + i * 0.008f,
                        0.50f,
                        w = 0.04f,
                        h = 0.04f,
                        confidence = 0.44f,
                        classId = classId,
                        label = label
                    )
                ),
                t
            )
            t += aiFrameMs
        }
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("UNKNOWN", track.label)
        assertNull(track.classId)
        assertFalse(track.classStable)
        assertEquals("CAR", track.rawLabel)
        assertEquals(0.44f, track.rawConfidence, 1e-4f)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(track, selected = false))

        // Alternating weak AIRPLANE/BIRD in Sky mode also stays UNKNOWN.
        val priorityEngine = skyEngine()
        var lastPriority: TrackingFrameResult? = null
        t = 0L
        for (i in 0 until 6) {
            val isAirplane = i % 2 == 0
            lastPriority = update(
                priorityEngine,
                listOf(
                    aiDet(
                        0.50f + i * 0.008f,
                        0.50f,
                        w = 0.03f,
                        h = 0.03f,
                        confidence = 0.40f,
                        classId = if (isAirplane) 4 else 14,
                        label = if (isAirplane) "AIRPLANE" else "BIRD"
                    )
                ),
                t
            )
            t += aiFrameMs
        }
        val unstable = lastPriority!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, unstable.status)
        assertEquals("UNKNOWN", unstable.label)
        assertFalse(unstable.classStable)
        assertTrue(unstable.classAgreement < 0.65f)
    }

    // 8. Duplicate detections.
    @Test
    fun duplicateSmallSkyBoxesProduceOneDetectionAndOneTrack() {
        val decoder = YoloV8Decoder()
        val output = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 4f, h = 4f, classId = 4, score = 0.40f),
            BoxSpec(anchor = 1, xc = 322f, yc = 320f, w = 4f, h = 4f, classId = 4, score = 0.38f)
        )
        val general = decoder.decode(output, portraitTransform)
        assertEquals("general NMS leaves two slightly offset small boxes", 2, general.size)
        val sky = decoder.decode(output, portraitTransform, SkyObservationPolicy.SKY_PROFILE)
        assertEquals("sky duplicate suppression merges the pair", 1, sky.size)
        assertEquals("AIRPLANE", sky.single().label)

        val engine = skyEngine()
        var last: TrackingFrameResult? = null
        var t = 0L
        for (i in 0 until 4) {
            val dx = i * 0.008f
            last = update(
                engine,
                listOf(
                    aiDet(0.50f + dx, 0.50f, w = 0.02f, h = 0.015f, confidence = 0.34f, classId = 14, label = "BIRD"),
                    aiDet(0.504f + dx, 0.50f, w = 0.02f, h = 0.015f, confidence = 0.33f, classId = 14, label = "BIRD")
                ),
                t
            )
            t += aiFrameMs
        }
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("BIRD", track.label)
        assertEquals(1, last.confirmedTargetCount)
        assertEquals(1, last.tracks.count { it.isDisplayable })
    }

    @Test
    fun separateSkyTargetsAreNotMergedByDuplicateSuppression() {
        val engine = skyEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            val dx = i * 0.008f
            last = update(
                engine,
                listOf(
                    aiDet(0.20f + dx, 0.30f, w = 0.02f, h = 0.02f, confidence = 0.34f, classId = 14, label = "BIRD"),
                    aiDet(0.80f - dx, 0.70f, w = 0.02f, h = 0.02f, confidence = 0.34f, classId = 14, label = "BIRD")
                ),
                t
            )
            t += aiFrameMs
        }
        assertEquals(2, last!!.tracks.count { it.isDisplayable })
        assertEquals(2, last!!.confirmedTargetCount)
    }

    // 9. Low-texture sky scenes and stationary noise.
    @Test
    fun lowTextureStationarySkyHasNoDetectionsAndSkyFilterDropsWeakNoise() {
        val motion = MotionDetectionEngine()
        val w = 120
        val h = 160
        val sky = lowTextureSky(w, h)
        motion.analyze(GrayFrame(sky.copyOf(), w, h), 0L, MotionSensitivity.MEDIUM)
        val stationary = motion.analyze(GrayFrame(sky.copyOf(), w, h), 80L, MotionSensitivity.MEDIUM)
        assertFalse("low-texture sky cannot be globally stabilised", stationary.stabilizationReliable)
        assertTrue(stationary.detections.isEmpty())
        assertTrue(
            UnclassifiedMotionFilter.filter(
                stationary.detections,
                emptyList(),
                ObservationMode.SKY
            ).isEmpty()
        )

        fun motionDet(id: Long, magnitude: Float, confidence: Float, reliable: Boolean) =
            MotionDetection(
                id = id,
                centerX = 0.2f,
                centerY = 0.2f,
                widthNorm = 0.05f,
                heightNorm = 0.05f,
                areaPx = 40,
                motionMagnitude = magnitude,
                directionDegrees = null,
                confidence = confidence,
                timestampMs = 80L,
                reliable = reliable
            )

        val weakMagnitude = motionDet(1, 5f, 0.8f, reliable = true)
        val weakConfidence = motionDet(2, 30f, 0.10f, reliable = true)
        val strongLowTexture = motionDet(3, 25f, 0.40f, reliable = false)
        val filtered = UnclassifiedMotionFilter.filter(
            listOf(weakMagnitude, weakConfidence, strongLowTexture),
            emptyList(),
            ObservationMode.SKY
        )
        assertEquals(listOf(3L), filtered.map { it.id })
        val general = UnclassifiedMotionFilter.filter(
            listOf(weakMagnitude, weakConfidence, strongLowTexture),
            emptyList(),
            ObservationMode.GENERAL
        )
        assertEquals("general mode filter is unchanged", 3, general.size)
    }

    @Test
    fun stationaryLowTextureSkyDoesNotRecordMovingObjects() {
        val motion = MotionDetectionEngine()
        val w = 120
        val h = 160
        val sky = lowTextureSky(w, h)
        motion.analyze(GrayFrame(sky.copyOf(), w, h), 0L, MotionSensitivity.MEDIUM)
        val still = motion.analyze(GrayFrame(sky.copyOf(), w, h), 80L, MotionSensitivity.MEDIUM)
        assertTrue(still.detections.isEmpty())

        val moving = withBrightSquare(sky, w, h, 50, 80, size = 16, delta = 75)
        val firstMoving = motion.analyze(GrayFrame(sky.copyOf(), w, h), 160L, MotionSensitivity.MEDIUM)
        assertTrue(firstMoving.detections.isEmpty())
        val secondMoving = motion.analyze(GrayFrame(moving, w, h), 240L, MotionSensitivity.MEDIUM)
        assertTrue(secondMoving.detections.isNotEmpty())
        assertTrue(
            UnclassifiedMotionFilter.filter(
                secondMoving.detections,
                emptyList(),
                ObservationMode.SKY
            ).isNotEmpty()
        )
    }

    // 10. Performance under sustained operation.
    @Test
    fun sustainedSkyOperationKeepsStateBoundedAndReportsWorkTime() {
        val engine = skyEngine()
        val motion = MotionDetectionEngine()
        val w = 120
        val h = 160
        val sky = lowTextureSky(w, h)
        var skylight = sky.copyOf()
        motion.analyze(GrayFrame(skylight.copyOf(), w, h), 0L, MotionSensitivity.MEDIUM)
        val ids = mutableSetOf<Long>()
        var maxTracks = 0
        var maxTrail = 0
        var maxPredictions = 0
        val frames = 400
        val startNs = System.nanoTime()
        var t = 0L
        for (i in 0 until frames) {
            val missed = i % 7 == 6
            val detections = if (missed) {
                emptyList()
            } else {
                // Show real motion first so the Sky stationary gate confirms the targets,
                // then keep a slow drift for the rest of the sustained run.
                val lead = minOf(i, 3) * 0.008f
                listOf(
                    aiDet(
                        0.20f + lead + 0.0002f * i,
                        0.25f,
                        w = 0.025f,
                        h = 0.025f,
                        confidence = 0.36f,
                        classId = 4,
                        label = "AIRPLANE"
                    ),
                    aiDet(
                        0.80f - lead - 0.0002f * i,
                        0.50f,
                        w = 0.020f,
                        h = 0.020f,
                        confidence = 0.34f,
                        classId = 14,
                        label = "BIRD"
                    ),
                    aiDet(
                        0.30f + lead + 0.00015f * i,
                        0.75f,
                        w = 0.04f,
                        h = 0.04f,
                        confidence = 0.44f,
                        classId = 62,
                        label = "TV"
                    )
                )
            }
            val result = engine.update(detections, t, aspect)
            result.tracks.filter { it.isOverlayVisible && it.isObserved }.forEach { ids.add(it.id) }
            val telemetry = SkyObservationTelemetry.summarize(
                mode = ObservationMode.SKY,
                tracks = result.tracks,
                unclassifiedMotion = emptyList(),
                selectedTrackId = result.selectedTrackId,
                nowMs = t,
                framesFresh = true
            )
            maxTracks = maxOf(maxTracks, result.tracks.size)
            maxPredictions = maxOf(maxPredictions, telemetry.predictedTargets)
            result.tracks.forEach { maxTrail = maxOf(maxTrail, it.trail.size) }

            if (i % 4 == 0) {
                val objectX = 24 + ((i / 4) % 60)
                skylight = withBrightSquare(sky, w, h, objectX, 80, size = 10, delta = 65)
                val motionResult = motion.analyze(
                    GrayFrame(skylight, w, h),
                    t,
                    MotionSensitivity.HIGH
                )
                UnclassifiedMotionFilter.filter(
                    motionResult.detections,
                    result.tracks,
                    ObservationMode.SKY
                )
            }
            t += 80L
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        println(
            "MINOS Phase 2D sustained test (synthetic JVM, not phone): " +
                "frames=$frames elapsedMs=${"%.1f".format(elapsedMs)} maxTracks=$maxTracks " +
                "maxTrail=$maxTrail maxPredicted=$maxPredictions"
        )
        assertTrue("sustained synthetic work stays fast on JVM: $elapsedMs ms", elapsedMs < 10_000.0)
        assertEquals("no duplicate tracks accumulate", 3, ids.size)
        assertEquals(3, maxTracks)
        assertTrue(maxTrail <= TrackingConfig().maxTrailPoints)
        assertTrue(maxPredictions <= 3)
    }

    // 11. Image tiling and overlapping regions (evaluation geometry, not enabled live).
    @Test
    fun overlappingTilingPlanMapsAndMergesSeamDuplicates() {
        val tiles = SkyTiling.plan()
        assertEquals("2x2 tile grid", 4, tiles.size)
        assertEquals(0f, tiles.minOf { it.left }, 1e-5f)
        assertEquals(0f, tiles.minOf { it.top }, 1e-5f)
        assertEquals(1f, tiles.maxOf { it.right }, 1e-5f)
        assertEquals(1f, tiles.maxOf { it.bottom }, 1e-5f)
        val topLeft = tiles[0]
        val topRight = tiles[1]
        val bottomLeft = tiles[2]
        val bottomRight = tiles[3]
        val horizontalOverlap = topLeft.right - topRight.left
        val verticalOverlap = topLeft.bottom - bottomLeft.top
        assertTrue("adjacent tiles overlap horizontally: $horizontalOverlap", horizontalOverlap >= 0.1f)
        assertTrue("adjacent tiles overlap vertically: $verticalOverlap", verticalOverlap >= 0.1f)
        assertTrue(horizontalOverlap / topLeft.width >= 0.15f)
        assertTrue(verticalOverlap / topLeft.height >= 0.15f)

        // Tiny AIRPLANE box across the vertical seam: it appears in both top tiles.
        val frameBox = AiDetection(
            classId = 4,
            label = "AIRPLANE",
            confidence = 0.31f,
            left = 0.48f,
            top = 0.28f,
            right = 0.52f,
            bottom = 0.32f
        )
        val seamDetections = ArrayList<AiDetection>()
        for (tile in tiles) {
            if (!tile.contains(0.50f, 0.30f)) continue
            val local = AiDetection(
                classId = frameBox.classId,
                label = frameBox.label,
                confidence = frameBox.confidence,
                left = (frameBox.left - tile.left) / tile.width,
                top = (frameBox.top - tile.top) / tile.height,
                right = (frameBox.right - tile.left) / tile.width,
                bottom = (frameBox.bottom - tile.top) / tile.height
            )
            seamDetections.addAll(SkyTiling.mapDetections(tile, listOf(local)))
        }
        assertEquals("seam box is seen by both overlapping tiles", 2, seamDetections.size)
        // Simulate small detector differences in the overlap zone.
        val shiftedSeam = seamDetections[1].copy(
            classId = 14,
            label = "BIRD",
            confidence = 0.30f,
            left = seamDetections[1].left + 0.004f,
            right = seamDetections[1].right + 0.004f
        )
        val merged = SkyTiling.mergeDetections(
            listOf(seamDetections[0], shiftedSeam),
            aspect
        )
        assertEquals("tile duplicates merge into one detection", 1, merged.size)
        assertEquals("stronger AIRPLANE label wins", 4, merged.single().classId)
        assertEquals(0.48f, merged.single().left, 0.002f)
        assertEquals(0.52f, merged.single().right, 0.002f)

        // A distinct object in another tile is not merged.
        val otherLocal = AiDetection(
            classId = 14,
            label = "BIRD",
            confidence = 0.33f,
            left = 0.20f,
            top = 0.20f,
            right = 0.24f,
            bottom = 0.24f
        )
        val all = seamDetections + shiftedSeam +
            SkyTiling.mapDetections(bottomRight, listOf(otherLocal))
        val mergedAll = SkyTiling.mergeDetections(all, aspect)
        assertEquals(2, mergedAll.size)
        assertTrue(mergedAll.any { it.classId == 14 })
    }

    @Test
    fun nearDuplicatePriorityBoxesWithDifferentSkyClassesDoNotCreateTwoIds() {
        val decoder = YoloV8Decoder()
        val output = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 4f, h = 4f, classId = 4, score = 0.38f),
            BoxSpec(anchor = 1, xc = 322f, yc = 320f, w = 4f, h = 4f, classId = 14, score = 0.36f)
        )
        assertEquals(
            "general NMS keeps the two different-class boxes",
            2,
            decoder.decode(output, portraitTransform).size
        )
        val skyDetections = decoder.decode(
            output,
            portraitTransform,
            SkyObservationPolicy.SKY_PROFILE
        )
        assertEquals("sky mode merges the AIRPLANE/BIRD pair", 1, skyDetections.size)
        assertEquals("AIRPLANE", skyDetections.single().label)

        val engine = skyEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            val dx = i * 0.008f
            last = update(
                engine,
                listOf(
                    aiDet(0.50f + dx, 0.50f, w = 0.02f, h = 0.02f, confidence = 0.38f, classId = 4, label = "AIRPLANE"),
                    aiDet(0.506f + dx, 0.50f, w = 0.02f, h = 0.02f, confidence = 0.34f, classId = 14, label = "BIRD")
                ),
                t
            )
            t += aiFrameMs
        }
        assertEquals("one physical object must have one ID", 1, last!!.tracks.size)
        val track = last!!.tracks.single()
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("AIRPLANE", track.label)
        assertEquals(1, last!!.confirmedTargetCount)
    }

    @Test
    fun duplicateRadiusRuleDoesNotMergeSeparateLargeSkyObjects() {
        val engine = skyEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            val dx = i * 0.008f
            last = update(
                engine,
                listOf(
                    aiDet(0.36f + dx, 0.50f, w = 0.16f, h = 0.16f, confidence = 0.60f, classId = 14, label = "BIRD"),
                    aiDet(0.46f + dx, 0.50f, w = 0.16f, h = 0.16f, confidence = 0.60f, classId = 14, label = "BIRD")
                ),
                t
            )
            t += aiFrameMs
        }
        val displayable = last!!.tracks.filter { it.isDisplayable }
        assertEquals("two separate large birds keep two IDs", 2, displayable.size)
        assertEquals(2, last!!.confirmedTargetCount)
    }

    @Test
    fun stationarySkyAiClutterNeverConfirmsAndIsDroppedButGeneralModeUnchanged() {
        val sky = skyEngine()
        val general = ObjectTrackingEngine()
        var t = 0L
        var lastSky: TrackingFrameResult? = null
        var lastGeneral: TrackingFrameResult? = null
        for (i in 0 until 11) {
            val det = aiDet(
                0.50f,
                0.42f,
                w = 0.03f,
                h = 0.03f,
                confidence = 0.60f,
                classId = 4,
                label = "AIRPLANE"
            )
            lastSky = update(sky, listOf(det), t)
            lastGeneral = update(general, listOf(det), t)
            assertEquals("sky clutter must not confirm at frame $i", 0, lastSky.confirmedTargetCount)
            assertTrue(lastSky.tracks.none { it.isOverlayVisible })
            t += aiFrameMs
        }
        assertTrue("stationary sky candidate is dropped", lastSky!!.tracks.isEmpty())
        assertEquals(0, lastSky.confirmedTargetCount)
        val telemetry = SkyObservationTelemetry.summarize(
            mode = ObservationMode.SKY,
            tracks = lastSky.tracks,
            unclassifiedMotion = emptyList(),
            selectedTrackId = null,
            nowMs = t,
            framesFresh = true
        )
        assertEquals(0, telemetry.confirmedTargets)
        assertEquals(0, telemetry.airplaneCount)
        assertEquals(0, telemetry.predictedTargets)

        val generalTrack = lastGeneral!!.tracks.single()
        assertEquals(
            "general mode keeps its original confirmation",
            TrackStatus.CONFIRMED,
            generalTrack.status
        )
        assertEquals("AIRPLANE", generalTrack.label)
        assertEquals(1, lastGeneral!!.confirmedTargetCount)
    }

    @Test
    fun stationarySkyAiTrackStaysTentativeUntilItShowsMotion() {
        val engine = skyEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        for (i in 0 until 4) {
            last = update(
                engine,
                listOf(
                    aiDet(0.45f, 0.50f, w = 0.03f, h = 0.03f, confidence = 0.36f, classId = 14, label = "BIRD")
                ),
                t
            )
            assertEquals(0, last.confirmedTargetCount)
            assertTrue(last.tracks.none { it.status == TrackStatus.CONFIRMED })
            t += aiFrameMs
        }
        val trackId = last!!.tracks.single().id
        assertEquals(TrackStatus.TENTATIVE, last!!.tracks.single().status)
        for (i in 1..3) {
            last = update(
                engine,
                listOf(
                    aiDet(0.45f + i * 0.015f, 0.50f, w = 0.03f, h = 0.03f, confidence = 0.36f, classId = 14, label = "BIRD")
                ),
                t
            )
            t += aiFrameMs
        }
        val track = last!!.tracks.single()
        assertEquals(trackId, track.id)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertEquals("BIRD", track.label)
        assertTrue(track.isObserved)
        assertEquals(1, last!!.confirmedTargetCount)
    }

    @Test
    fun staleConfirmedSkyTrackIsReportedAsPredictedNotAsFreshObservation() {
        val engine = skyEngine()
        var t = 0L
        var last: TrackingFrameResult? = null
        for (i in 0 until 3) {
            last = update(
                engine,
                listOf(
                    aiDet(
                        0.48f + i * 0.01f,
                        0.50f,
                        w = 0.025f,
                        h = 0.025f,
                        confidence = 0.34f,
                        classId = 14,
                        label = "BIRD"
                    )
                ),
                t
            )
            t += aiFrameMs
        }
        val fresh = last!!.tracks.single()
        val id = fresh.id
        assertEquals(TrackStatus.CONFIRMED, fresh.status)
        assertTrue(fresh.isObserved)
        assertFalse(fresh.isPredicted)
        assertEquals(id, engine.requestTargetLock())

        // AI results stop. Between AI frames only the Kalman projection advances.
        val staleAt = 500L + FRESH_OBSERVATION_MS + 1L
        val staleSnap = engine.predictOnly(staleAt).tracks.single()
        assertEquals(id, staleSnap.id)
        assertEquals(
            "projection must not change tracker status",
            TrackStatus.CONFIRMED,
            staleSnap.status
        )
        assertTrue(staleSnap.lastObservationAgeMs > FRESH_OBSERVATION_MS)
        assertFalse("stale projection is not a fresh observation", staleSnap.isObserved)
        assertTrue(staleSnap.isPredicted)
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(staleSnap, selected = false))
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(staleSnap, selected = true))
        assertTrue(formatTrackOverlayLabel(staleSnap, selected = false).endsWith(" PRED"))

        val telemetry = SkyObservationTelemetry.summarize(
            mode = ObservationMode.SKY,
            tracks = listOf(staleSnap),
            unclassifiedMotion = emptyList(),
            selectedTrackId = id,
            nowMs = staleAt,
            framesFresh = true
        )
        assertEquals(0, telemetry.confirmedTargets)
        assertEquals(0, telemetry.birdCount)
        assertEquals(1, telemetry.predictedTargets)
        assertFalse(telemetry.selectedObserved)
        assertTrue(telemetry.selectedPredicted)
        assertEquals("LOCKED / PREDICTED", telemetry.selectedStatus)

        val staleFrames = SkyObservationTelemetry.summarize(
            mode = ObservationMode.SKY,
            tracks = listOf(staleSnap),
            unclassifiedMotion = emptyList(),
            selectedTrackId = id,
            nowMs = staleAt,
            framesFresh = false
        )
        assertEquals("LOCKED / STALE", staleFrames.selectedStatus)
        assertFalse(staleFrames.selectedObserved)
        assertFalse(staleFrames.selectedPredicted)
        assertEquals(0, staleFrames.confirmedTargets)
        assertEquals(0, staleFrames.predictedTargets)

        // A fresh AI detection renews the same track ID and observed state.
        val renewed = update(
            engine,
            listOf(
                aiDet(0.55f, 0.50f, w = 0.025f, h = 0.025f, confidence = 0.35f, classId = 14, label = "BIRD")
            ),
            staleAt + 50L
        )
        val track = renewed.tracks.single()
        assertEquals(id, track.id)
        assertEquals(TrackStatus.CONFIRMED, track.status)
        assertTrue(track.isObserved)
        assertFalse(track.isPredicted)
        assertEquals(TrackOverlayStyle.AI_CONFIRMED_SELECTED, overlayStyle(track, selected = true))
    }

    @Test
    fun generalModeStillUsesOriginalDecoderProfile() {
        assertEquals(0.35f, SkyObservationPolicy.GENERAL_PROFILE.confidenceThreshold, 1e-6f)
        assertTrue(SkyObservationPolicy.GENERAL_PROFILE.priorityClassIds.isEmpty())
        assertEquals(0.006f, SkyObservationPolicy.GENERAL_PROFILE.minBoxSizeNorm, 1e-6f)
        assertEquals(0f, SkyObservationPolicy.GENERAL_PROFILE.duplicateCenterFactor, 1e-6f)
        assertEquals(
            ObservationMode.GENERAL,
            ObjectTrackingEngine().observationMode()
        )
    }

    private fun lowTextureSky(w: Int, h: Int): IntArray {
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val v = 165 + (y * 12 / h)
            for (x in 0 until w) pixels[y * w + x] = v
        }
        return pixels
    }

    private fun withBrightSquare(
        base: IntArray,
        w: Int,
        h: Int,
        cx: Int,
        cy: Int,
        size: Int,
        delta: Int
    ): IntArray {
        val pixels = base.copyOf()
        val half = size / 2
        for (y in (cy - half).coerceAtLeast(0)..(cy + half).coerceAtMost(h - 1)) {
            for (x in (cx - half).coerceAtLeast(0)..(cx + half).coerceAtMost(w - 1)) {
                pixels[y * w + x] = (base[y * w + x] + delta).coerceIn(0, 255)
            }
        }
        return pixels
    }

    /** Textured frame with optional scene shift and one bright square. */
    private fun texturedScene(
        w: Int,
        h: Int,
        shiftX: Int,
        shiftY: Int,
        objectX: Int?,
        objectY: Int,
        objectSize: Int = 18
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
                    pixels[y * w + x] = (pixels[y * w + x] + 75).coerceIn(0, 255)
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
