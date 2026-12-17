package com.example.minosskytracker

import com.example.minosskytracker.ui.RETICLE_RADIUS_FRACTION
import com.example.minosskytracker.ui.computeReticleRadiusNorm
import com.example.minosskytracker.ui.cropPreviewMapping
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewGeometryTest {

    @Test
    fun widePanelCropsTopAndBottomOfPortraitPreview() {
        // Measured Xiaomi camera panel: 992 x 728 px showing a 4:3 portrait preview (0.75).
        val map = cropPreviewMapping(992f, 728f, 0.75f)
        assertEquals(0f, map.offsetX, 0.01f)
        assertEquals(992f, map.width, 0.01f)
        assertEquals(992f / 0.75f, map.height, 0.01f)
        assertTrue("preview is taller than the panel, so it overflows vertically", map.offsetY < 0f)
        assertEquals(728f / 2f, map.mapY(0.5f), 0.01f)
        // The panel shows the middle band of the upright frame, with the full width.
        val topVisible = -map.offsetY / map.height
        val bottomVisible = (728f - map.offsetY) / map.height
        assertEquals(0.2248f, topVisible, 0.002f)
        assertEquals(0.7752f, bottomVisible, 0.002f)
        assertEquals(0f, map.mapX(0f), 0.01f)
        assertEquals(992f, map.mapX(1f), 0.01f)
    }

    @Test
    fun narrowPanelCropsLeftAndRight() {
        val map = cropPreviewMapping(300f, 600f, 1.0f)
        assertEquals(0f, map.offsetY, 0.01f)
        assertEquals(600f, map.height, 0.01f)
        assertEquals(600f, map.width, 0.01f)
        assertEquals(-150f, map.offsetX, 0.01f)
        // The centre of the panel is the centre of the preview (300 / 2 = 150).
        assertEquals(150f, map.mapX(0.5f), 0.01f)
    }

    @Test
    fun reticleRadiusMatchesTheDrawnCircleInTrackerUnits() {
        val aspect = 0.75f
        val panelW = 992
        val panelH = 728
        val radius = computeReticleRadiusNorm(panelW, panelH, aspect)
        assertEquals(0.0661f, radius, 0.001f)

        // The drawn reticle circle has this radius in panel pixels.
        val drawnRadiusPx = RETICLE_RADIUS_FRACTION * minOf(panelW.toFloat(), panelH.toFloat())
        val map = cropPreviewMapping(panelW.toFloat(), panelH.toFloat(), aspect)

        // A point exactly on the drawn circle to the right of centre has tracker distance
        // hypot((x - 0.5) * aspect, 0) = radius. Check its pixel distance equals the circle.
        val pointX = 0.5f + radius / aspect
        val pixelDistance = abs(map.mapX(pointX) - map.mapX(0.5f))
        assertEquals(drawnRadiusPx, pixelDistance, 0.05f)

        // The same holds vertically: tracker distance |y - 0.5| = radius.
        val pixelDistanceY = abs(map.mapY(0.5f + radius) - map.mapY(0.5f))
        assertEquals(drawnRadiusPx, pixelDistanceY, 0.05f)
    }

    @Test
    fun invalidPanelOrAspectFallsBackToDefaults() {
        assertEquals(RETICLE_RADIUS_FRACTION, computeReticleRadiusNorm(0, 0, 0.75f), 1e-6f)
        // An invalid preview aspect falls back to the 4:3 portrait default (0.75).
        assertEquals(0.0661f, computeReticleRadiusNorm(992, 728, 0f), 0.001f)
        assertEquals(0.0661f, computeReticleRadiusNorm(992, 728, Float.NaN), 0.001f)
    }
}
