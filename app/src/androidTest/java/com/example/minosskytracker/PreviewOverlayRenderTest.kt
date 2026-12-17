package com.example.minosskytracker

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackedObject
import com.example.minosskytracker.ui.cropPreviewMapping
import com.example.minosskytracker.ui.planCameraOverlays
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 2C.1 on-device rendering checks. Draws the real preview overlay layer into a
 * bitmap with representative AI tracks and a Phase 2A motion region, then checks the
 * rendered box colours on a black background. No camera or model inference is needed.
 */
@RunWith(AndroidJUnit4::class)
class PreviewOverlayRenderTest {

    private val previewAspect = 0.75f

    private fun track(
        id: Long,
        status: TrackStatus,
        cx: Float,
        cy: Float = 0.5f,
        w: Float = 0.16f,
        h: Float = 0.20f,
        confidence: Float = 0.90f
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
        classId = 2,
        label = "CAR",
        trail = emptyList(),
        lastObservedCenterX = cx,
        lastObservedCenterY = cy,
        lastObservedWidthNorm = w,
        lastObservedHeightNorm = h
    )

    private fun motion(cx: Float) = MotionDetection(
        id = 10L,
        centerX = cx,
        centerY = 0.5f,
        widthNorm = 0.12f,
        heightNorm = 0.16f,
        areaPx = 100,
        motionMagnitude = 30f,
        directionDegrees = null,
        confidence = 0.7f,
        timestampMs = 0L,
        reliable = true
    )

    private fun render(
        tracks: List<TrackedObject>,
        motion: List<MotionDetection>
    ): Bitmap {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val densityValue = context.resources.displayMetrics.density
        val density = Density(densityValue)
        val widthPx = (320f * densityValue).roundToInt()
        val heightPx = (240f * densityValue).roundToInt()
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(AndroidColor.BLACK)
        val textMeasurer = TextMeasurer(
            createFontFamilyResolver(context),
            density,
            LayoutDirection.Ltr,
            8
        )
        CanvasDrawScope().draw(
            density = density,
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(bitmap.asImageBitmap()),
            size = Size(widthPx.toFloat(), heightPx.toFloat())
        ) {
            drawPreviewOverlay(
                framesFresh = true,
                tracks = tracks,
                diagnosticMotion = motion,
                selectedTrackId = null,
                frameAspect = previewAspect,
                textMeasurer = textMeasurer
            )
        }
        return bitmap
    }

    /** Count pixels near the expected colour along the middle of a box's top edge. */
    private fun countTopEdgePixels(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        expected: Triple<Int, Int, Int>,
        tolerance: Int = 55
    ): Int {
        val map = cropPreviewMapping(
            containerWidth = bitmap.width.toFloat(),
            containerHeight = bitmap.height.toFloat(),
            previewAspect = previewAspect
        )
        val left = map.offsetX + (cx - w / 2f) * map.width
        val top = map.offsetY + (cy - h / 2f) * map.height
        val boxW = w * map.width
        val xStart = (left + boxW * 0.15f).roundToInt().coerceIn(0, bitmap.width - 1)
        val xEnd = (left + boxW * 0.85f).roundToInt().coerceIn(0, bitmap.width - 1)
        val y = top.roundToInt().coerceIn(0, bitmap.height - 1)
        var matches = 0
        for (x in xStart..xEnd) {
            for (dy in -4..4) {
                val yy = (y + dy).coerceIn(0, bitmap.height - 1)
                val pixel = bitmap.getPixel(x, yy)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (abs(r - expected.first) <= tolerance &&
                    abs(g - expected.second) <= tolerance &&
                    abs(b - expected.third) <= tolerance
                ) {
                    matches++
                }
            }
        }
        return matches
    }

    @Test
    fun confirmedTrackingDrawsGreenAndCoastingDrawsAmberWhileDiagnosticsStayHidden() {
        val confirmed = track(1, TrackStatus.CONFIRMED, cx = 0.50f)
        val coasting = track(2, TrackStatus.COASTING, cx = 0.80f, w = 0.14f)
        // Default: diagnostics OFF, so the Phase 2A motion region must not be drawn.
        val plan = planCameraOverlays(
            tracks = listOf(confirmed, coasting),
            unclassifiedMotion = listOf(motion(0.20f)),
            showMotionDiagnostics = false
        )
        val bitmap = render(plan.aiTracks, plan.diagnosticMotion)

        // Confirmed AI box: MinosGreen 0x67FF9A at ~0.955 alpha over black.
        val greenPixels = countTopEdgePixels(
            bitmap, 0.50f, 0.5f, 0.16f, 0.20f, Triple(98, 244, 147)
        )
        assertTrue("confirmed AI track must draw a green box, pixels=$greenPixels", greenPixels > 20)

        // Coasting AI box: WarningAmber 0xFFC66D at 0.85 alpha, dashed.
        val amberPixels = countTopEdgePixels(
            bitmap, 0.80f, 0.5f, 0.14f, 0.20f, Triple(217, 168, 93)
        )
        assertTrue("coasting AI track must draw an amber PRED box, pixels=$amberPixels", amberPixels > 8)

        // Phase 2A motion diagnostic is hidden by default: no cyan box at its position.
        val cyanPixelsHidden = countTopEdgePixels(
            bitmap, 0.20f, 0.5f, 0.12f, 0.16f, Triple(89, 127, 141)
        )
        assertTrue(
            "Phase 2A motion box must be hidden by default, cyan pixels=$cyanPixelsHidden",
            cyanPixelsHidden < 5
        )
    }

    @Test
    fun diagnosticsOnAddsCyanMotionBoxAndKeepsGreenAiBox() {
        val confirmed = track(1, TrackStatus.CONFIRMED, cx = 0.50f)
        val coasting = track(2, TrackStatus.COASTING, cx = 0.80f, w = 0.14f)
        val plan = planCameraOverlays(
            tracks = listOf(confirmed, coasting),
            unclassifiedMotion = listOf(motion(0.20f)),
            showMotionDiagnostics = true
        )
        val bitmap = render(plan.aiTracks, plan.diagnosticMotion)

        val greenPixels = countTopEdgePixels(
            bitmap, 0.50f, 0.5f, 0.16f, 0.20f, Triple(98, 244, 147)
        )
        assertTrue("green AI box must stay drawn with diagnostics ON, pixels=$greenPixels", greenPixels > 20)

        val amberPixels = countTopEdgePixels(
            bitmap, 0.80f, 0.5f, 0.14f, 0.20f, Triple(217, 168, 93)
        )
        assertTrue("amber PRED box must stay drawn with diagnostics ON, pixels=$amberPixels", amberPixels > 8)

        // Diagnostic cyan 0x7FB6C9 at 0.70 alpha, dotted.
        val cyanPixels = countTopEdgePixels(
            bitmap, 0.20f, 0.5f, 0.12f, 0.16f, Triple(89, 127, 141)
        )
        assertTrue(
            "diagnostics ON must restore the separate cyan motion box, pixels=$cyanPixels",
            cyanPixels > 8
        )
    }
}
