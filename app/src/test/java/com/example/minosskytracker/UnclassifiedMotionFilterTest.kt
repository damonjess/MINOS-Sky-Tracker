package com.example.minosskytracker

import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.motion.UnclassifiedMotionFilter
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackedObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 2C tests for separating UNCLASSIFIED MOTION from recognised AI tracks. */
class UnclassifiedMotionFilterTest {

    private fun motion(
        id: Long,
        cx: Float,
        cy: Float,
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

    private fun track(
        id: Long,
        status: TrackStatus,
        cx: Float = 0.50f,
        cy: Float = 0.50f,
        w: Float = 0.40f,
        h: Float = 0.40f,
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
        confidence = 0.8f,
        classId = classId,
        label = label,
        trail = emptyList(),
        lastObservedCenterX = cx,
        lastObservedCenterY = cy,
        lastObservedWidthNorm = w,
        lastObservedHeightNorm = h
    )

    @Test
    fun motionInsideDisplayableTrackIsRemoved() {
        val result = UnclassifiedMotionFilter.filter(
            listOf(motion(1, 0.50f, 0.50f)),
            listOf(track(10, TrackStatus.CONFIRMED))
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun motionOutsideDisplayableTrackIsKept() {
        val result = UnclassifiedMotionFilter.filter(
            listOf(motion(1, 0.10f, 0.10f)),
            listOf(track(10, TrackStatus.CONFIRMED))
        )
        assertEquals(1, result.size)
        assertEquals(1L, result.single().id)
    }

    @Test
    fun coastingTrackStillFiltersMotion() {
        val result = UnclassifiedMotionFilter.filter(
            listOf(motion(1, 0.50f, 0.50f)),
            listOf(track(10, TrackStatus.COASTING))
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun tentativeAndLostTracksDoNotFilterMotion() {
        val result = UnclassifiedMotionFilter.filter(
            listOf(motion(1, 0.50f, 0.50f)),
            listOf(
                track(10, TrackStatus.TENTATIVE),
                track(11, TrackStatus.LOST)
            )
        )
        assertEquals(1, result.size)
    }

    @Test
    fun resultIsLimitedToMaxRegions() {
        val motions = (1L..12L).map { motion(it, 0.05f, 0.05f, 0.02f, 0.02f) }
        val result = UnclassifiedMotionFilter.filter(motions, emptyList())
        assertEquals(UnclassifiedMotionFilter.MAX_REGIONS, result.size)
    }

    @Test
    fun motionRegionsRemainAvailableWithoutAiTracks() {
        // AI loading or unavailable: tracker has no tracks, diagnostics still get regions.
        val result = UnclassifiedMotionFilter.filter(listOf(motion(1, 0.30f, 0.30f)), emptyList())
        assertEquals(1, result.size)
        assertEquals(1L, result.single().id)
    }

    @Test
    fun motionOnlyDisplayableTrackDoesNotSuppressMotion() {
        // A legacy motion-only track has no AI class; it must not hide diagnostic motion.
        val result = UnclassifiedMotionFilter.filter(
            listOf(motion(1, 0.50f, 0.50f)),
            listOf(track(10, TrackStatus.CONFIRMED, classId = null, label = null))
        )
        assertEquals(1, result.size)
        assertEquals(1L, result.single().id)
    }

    @Test
    fun emptyMotionReturnsEmpty() {
        assertTrue(UnclassifiedMotionFilter.filter(emptyList(), emptyList()).isEmpty())
    }
}
