package com.example.minosskytracker

import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackedObject
import com.example.minosskytracker.ui.TrackOverlayStyle
import com.example.minosskytracker.ui.formatTrackOverlayLabel
import com.example.minosskytracker.ui.overlayStyle
import com.example.minosskytracker.ui.planCameraOverlays
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 2C.1 tests for separating AI track overlays from Phase 2A motion diagnostics. */
class OverlayPolicyTest {

    private fun track(
        id: Long,
        status: TrackStatus = TrackStatus.CONFIRMED,
        cx: Float = 0.50f,
        cy: Float = 0.50f,
        w: Float = 0.20f,
        h: Float = 0.20f,
        confidence: Float = 0.85f,
        classId: Int? = 2,
        label: String? = "CAR"
    ) = TrackedObject(
        id = id,
        status = status,
        centerX = cx,
        centerY = cy,
        previousCenterX = cx,
        previousCenterY = cy,
        widthNorm = w,
        heightNorm = h,
        velocityX = 0f,
        velocityY = 0f,
        directionDegrees = null,
        lastObservationMs = 0L,
        firstSeenMs = 0L,
        observationCount = 3,
        missedObservations = 0,
        consecutiveMissed = 0,
        confidence = confidence,
        classId = classId,
        label = label,
        trail = emptyList(),
        lastObservedCenterX = cx,
        lastObservedCenterY = cy,
        lastObservedWidthNorm = w,
        lastObservedHeightNorm = h
    )

    private fun motion(
        id: Long,
        cx: Float = 0.20f,
        cy: Float = 0.20f,
        w: Float = 0.10f,
        h: Float = 0.10f
    ) = MotionDetection(
        id = id,
        centerX = cx,
        centerY = cy,
        widthNorm = w,
        heightNorm = h,
        areaPx = 100,
        motionMagnitude = 30f,
        directionDegrees = null,
        confidence = 0.7f,
        timestampMs = 0L,
        reliable = true
    )

    @Test
    fun diagnosticsOffHidesMotionBoxesAndKeepsAiTracks() {
        val plan = planCameraOverlays(
            tracks = listOf(
                track(1, TrackStatus.CONFIRMED),
                track(2, TrackStatus.COASTING, cx = 0.8f)
            ),
            unclassifiedMotion = listOf(motion(10)),
            showMotionDiagnostics = false
        )
        assertEquals(listOf(1L, 2L), plan.aiTracks.map { it.id })
        assertTrue("Phase 2A boxes are hidden by default", plan.diagnosticMotion.isEmpty())
    }

    @Test
    fun diagnosticsOnRestoresOnlyTheSeparateMotionLayer() {
        val tracks = listOf(
            track(1, TrackStatus.CONFIRMED),
            track(2, TrackStatus.COASTING, cx = 0.8f)
        )
        val off = planCameraOverlays(tracks, listOf(motion(10, 0.2f, 0.2f)), false)
        val on = planCameraOverlays(tracks, listOf(motion(10, 0.2f, 0.2f)), true)

        assertEquals("AI tracks are unchanged by the toggle", off.aiTracks, on.aiTracks)
        assertEquals("diagnostics OFF has no motion layer", emptyList<Long>(), off.diagnosticMotion.map { it.id })
        assertEquals("diagnostics ON adds the motion layer only", listOf(10L), on.diagnosticMotion.map { it.id })
        assertTrue("AI track layer stays labelled and confirmed/coasting", on.aiTracks.all { it.isAiTrack })
    }

    @Test
    fun motionOnlyTrackIsNeverDrawnAsAnAiTarget() {
        val plan = planCameraOverlays(
            tracks = listOf(
                track(1, status = TrackStatus.CONFIRMED, classId = null, label = null),
                track(2, status = TrackStatus.CONFIRMED, classId = 2, label = " ")
            ),
            unclassifiedMotion = emptyList(),
            showMotionDiagnostics = false
        )
        assertTrue("raw motion tracks must not render as green targets", plan.aiTracks.isEmpty())
    }

    @Test
    fun tentativeAndLostTracksAreNotDrawn() {
        val plan = planCameraOverlays(
            tracks = listOf(
                track(1, TrackStatus.TENTATIVE),
                track(2, TrackStatus.LOST),
                track(3, TrackStatus.EXPIRED),
                track(4, TrackStatus.CONFIRMED)
            ),
            unclassifiedMotion = emptyList(),
            showMotionDiagnostics = false
        )
        assertEquals(listOf(4L), plan.aiTracks.map { it.id })
    }

    @Test
    fun duplicateTrackAndMotionEntriesProduceOneOverlayEach() {
        val car = track(5, TrackStatus.CONFIRMED)
        val plan = planCameraOverlays(
            tracks = listOf(car, car.copy(centerX = 0.55f), track(6)),
            unclassifiedMotion = listOf(motion(10), motion(10, cx = 0.30f), motion(11)),
            showMotionDiagnostics = true
        )
        assertEquals("one box per AI track ID", listOf(5L, 6L), plan.aiTracks.map { it.id })
        assertEquals("one diagnostic box per motion region", listOf(10L, 11L), plan.diagnosticMotion.map { it.id })
    }

    @Test
    fun confirmedAiTrackUsesGreenStyleAndCoastingUsesAmberPredStyle() {
        val confirmed = track(1, TrackStatus.CONFIRMED)
        val coasting = track(2, TrackStatus.COASTING)

        assertEquals(TrackOverlayStyle.AI_CONFIRMED, overlayStyle(confirmed, selected = false))
        assertEquals(TrackOverlayStyle.AI_CONFIRMED_SELECTED, overlayStyle(confirmed, selected = true))
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(coasting, selected = false))
        assertEquals(TrackOverlayStyle.AI_COASTING_PRED, overlayStyle(coasting, selected = true))
        assertNull(overlayStyle(track(3, TrackStatus.TENTATIVE), selected = false))
        assertNull(overlayStyle(track(4, TrackStatus.LOST), selected = false))
        assertNull(
            overlayStyle(track(5, TrackStatus.CONFIRMED, classId = null, label = null), selected = false)
        )
    }

    @Test
    fun coastingLabelsIncludePredAndConfirmedLabelsDoNot() {
        val confirmed = track(1, TrackStatus.CONFIRMED, confidence = 0.91f)
        val coasting = track(2, TrackStatus.COASTING, confidence = 0.51f)

        val confirmedLabel = formatTrackOverlayLabel(confirmed, selected = false)
        assertTrue(confirmedLabel.contains("T01 CAR 91%"))
        assertFalse(confirmedLabel.contains("PRED"))

        val coastingLabel = formatTrackOverlayLabel(coasting, selected = false)
        assertTrue("coasting label must say PRED: $coastingLabel", coastingLabel.endsWith(" PRED"))
        assertTrue(coastingLabel.contains("T02 CAR"))

        val radarLabel = formatTrackOverlayLabel(coasting, selected = false, includeConfidence = false)
        assertTrue("radar coasting label must say PRED: $radarLabel", radarLabel.endsWith(" PRED"))
        assertFalse(radarLabel.contains("%"))

        val lockedLabel = formatTrackOverlayLabel(confirmed, selected = true)
        assertTrue(lockedLabel.startsWith("LOCK T01 CAR"))
    }
}
