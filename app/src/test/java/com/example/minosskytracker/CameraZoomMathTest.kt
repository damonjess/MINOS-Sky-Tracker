package com.example.minosskytracker

import com.example.minosskytracker.camera.canZoomIn
import com.example.minosskytracker.camera.canZoomOut
import com.example.minosskytracker.camera.formatZoomRatio
import com.example.minosskytracker.camera.nextZoomIn
import com.example.minosskytracker.camera.nextZoomOut
import com.example.minosskytracker.camera.resetZoomRatio
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraZoomMathTest {

    @Test
    fun zoomRatioFormattingShowsAppliedValue() {
        assertEquals("1.0x", formatZoomRatio(1.0f))
        assertEquals("1.25x", formatZoomRatio(1.25f))
        assertEquals("1.5x", formatZoomRatio(1.5f))
        assertEquals("2.0x", formatZoomRatio(2.0f))
        assertEquals("10.0x", formatZoomRatio(10.0f))
        assertEquals("1.56x", formatZoomRatio(1.5625f))
    }

    @Test
    fun zoomStepsRespectCameraMinimumAndMaximum() {
        assertEquals(1.25f, nextZoomIn(1.0f, 1.0f, 10.0f), 1e-5f)
        assertEquals(10.0f, nextZoomIn(9.0f, 1.0f, 10.0f), 1e-5f)
        assertEquals(1.0f, nextZoomOut(1.0f, 1.0f, 10.0f), 1e-5f)
        assertEquals(1.6f, nextZoomOut(2.0f, 1.0f, 10.0f), 1e-5f)
        assertEquals(1.0f, resetZoomRatio(1.0f, 10.0f), 1e-5f)
        assertEquals(2.0f, resetZoomRatio(2.0f, 10.0f), 1e-5f)
    }

    @Test
    fun zoomButtonsDisableAtCameraLimits() {
        assertEquals(false, canZoomOut(1.0f, 1.0f, 10.0f))
        assertEquals(true, canZoomIn(1.0f, 1.0f, 10.0f))
        assertEquals(true, canZoomOut(5.0f, 1.0f, 10.0f))
        assertEquals(true, canZoomIn(5.0f, 1.0f, 10.0f))
        assertEquals(true, canZoomOut(10.0f, 1.0f, 10.0f))
        assertEquals(false, canZoomIn(10.0f, 1.0f, 10.0f))
    }

    @Test
    fun zoomButtonsDisableWhenCameraHasNoZoomRange() {
        assertEquals(false, canZoomIn(1.0f, 1.0f, 1.0f))
        assertEquals(false, canZoomOut(1.0f, 1.0f, 1.0f))
    }
}
