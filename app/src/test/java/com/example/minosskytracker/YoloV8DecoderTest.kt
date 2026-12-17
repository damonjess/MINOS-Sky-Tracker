package com.example.minosskytracker

import com.example.minosskytracker.ai.CocoLabels
import com.example.minosskytracker.ai.LetterboxTransform
import com.example.minosskytracker.ai.YoloV8Decoder
import com.example.minosskytracker.ui.cropPreviewMapping
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YoloV8DecoderTest {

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

    @Test
    fun decodesBoxWithClassConfidenceAndNormalizedCoordinates() {
        val decoder = YoloV8Decoder()
        val output = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.90f)
        )
        val detections = decoder.decode(output, portraitTransform)
        assertEquals(1, detections.size)
        val d = detections.single()
        assertEquals(39, d.classId)
        assertEquals("BOTTLE", d.label)
        assertEquals(0.90f, d.confidence, 1e-4f)
        // Input box (220,270)-(420,370) -> source (140,270)-(340,370) -> normalised.
        assertEquals(140f / 480f, d.left, 1e-4f)
        assertEquals(340f / 480f, d.right, 1e-4f)
        assertEquals(270f / 640f, d.top, 1e-4f)
        assertEquals(370f / 640f, d.bottom, 1e-4f)
    }

    @Test
    fun confidenceFilteringDropsScoresBelowThreshold() {
        val decoder = YoloV8Decoder(confidenceThreshold = 0.35f)
        val low = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.34f)
        )
        assertTrue(decoder.decode(low, portraitTransform).isEmpty())

        val atThreshold = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.35f)
        )
        assertEquals(1, decoder.decode(atThreshold, portraitTransform).size)

        val custom = YoloV8Decoder(confidenceThreshold = 0.60f)
        val mid = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.55f)
        )
        assertTrue(custom.decode(mid, portraitTransform).isEmpty())
    }

    @Test
    fun duplicateSameClassDetectionsAreSuppressedByNms() {
        val decoder = YoloV8Decoder(iouThreshold = 0.45f)
        val output = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.90f),
            BoxSpec(anchor = 1, xc = 325f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.80f)
        )
        val detections = decoder.decode(output, portraitTransform)
        assertEquals(1, detections.size)
        assertEquals(0.90f, detections.single().confidence, 1e-4f)
    }

    @Test
    fun separateSameClassObjectsAreBothKept() {
        val decoder = YoloV8Decoder(iouThreshold = 0.45f)
        val output = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.90f),
            BoxSpec(anchor = 1, xc = 500f, yc = 320f, w = 100f, h = 100f, classId = 39, score = 0.80f)
        )
        val detections = decoder.decode(output, portraitTransform)
        assertEquals(2, detections.size)
        assertEquals(setOf(0.90f, 0.80f), detections.map { it.confidence }.toSet())
    }

    @Test
    fun differentClassesOverlapModeratelyButNearIdenticalBoxesAreSuppressed() {
        val decoder = YoloV8Decoder(iouThreshold = 0.45f, crossClassIouThreshold = 0.85f)
        val moderate = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 0, score = 0.90f),
            BoxSpec(anchor = 1, xc = 420f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.80f)
        )
        val moderateDetections = decoder.decode(moderate, portraitTransform)
        assertEquals(2, moderateDetections.size)
        assertEquals(setOf("PERSON", "BOTTLE"), moderateDetections.map { it.label }.toSet())

        val identical = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 200f, h = 100f, classId = 0, score = 0.90f),
            BoxSpec(anchor = 1, xc = 321f, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.80f)
        )
        val identicalDetections = decoder.decode(identical, portraitTransform)
        assertEquals(1, identicalDetections.size)
        assertEquals("PERSON", identicalDetections.single().label)
    }

    @Test
    fun invalidOutputAndInvalidBoxesAreIgnored() {
        val decoder = YoloV8Decoder()
        assertTrue(decoder.decode(FloatArray(10), portraitTransform).isEmpty())

        val nan = outputWith(
            BoxSpec(anchor = 0, xc = Float.NaN, yc = 320f, w = 200f, h = 100f, classId = 39, score = 0.9f)
        )
        assertTrue(decoder.decode(nan, portraitTransform).isEmpty())

        val zero = outputWith(
            BoxSpec(anchor = 0, xc = 320f, yc = 320f, w = 0f, h = 100f, classId = 39, score = 0.9f)
        )
        assertTrue(decoder.decode(zero, portraitTransform).isEmpty())
    }

    @Test
    fun cocoClassLabelsMapToRequiredCategoriesAndUnknown() {
        assertEquals(80, CocoLabels.names.size)
        assertEquals("PERSON", CocoLabels.displayName(0))
        assertEquals("CAR", CocoLabels.displayName(2))
        assertEquals("AIRPLANE", CocoLabels.displayName(4))
        assertEquals("BOAT", CocoLabels.displayName(8))
        assertEquals("BIRD", CocoLabels.displayName(14))
        assertEquals("BOTTLE", CocoLabels.displayName(39))
        assertEquals("TV", CocoLabels.displayName(62))
        assertEquals("LAPTOP", CocoLabels.displayName(63))
        assertEquals("CELL PHONE", CocoLabels.displayName(67))
        assertEquals("TOOTHBRUSH", CocoLabels.displayName(79))
        assertEquals("UNKNOWN", CocoLabels.displayName(-1))
        assertEquals("UNKNOWN", CocoLabels.displayName(80))
        for (id in 0 until 80) {
            val label = CocoLabels.displayName(id)
            assertTrue("class $id has a label", label.isNotBlank())
            assertTrue("class $id is not UNKNOWN", label != CocoLabels.UNKNOWN)
        }
    }

    @Test
    fun letterboxMappingHandlesPortraitLandscapeAndScaledFrames() {
        val portrait = portraitTransform
        val full = portrait.mapBoxToSourceNormalized(80f, 0f, 560f, 640f)
        assertNotNull(full)
        assertEquals(0f, full!!.left, 1e-4f)
        assertEquals(0f, full.top, 1e-4f)
        assertEquals(1f, full.right, 1e-4f)
        assertEquals(1f, full.bottom, 1e-4f)

        val quarter = portrait.mapBoxToSourceNormalized(200f, 160f, 440f, 480f)!!
        assertEquals(0.25f, quarter.left, 1e-4f)
        assertEquals(0.25f, quarter.top, 1e-4f)
        assertEquals(0.75f, quarter.right, 1e-4f)
        assertEquals(0.75f, quarter.bottom, 1e-4f)

        // Box entirely in the left padding is rejected.
        assertNull(portrait.mapBoxToSourceNormalized(0f, 0f, 50f, 50f))

        // Landscape 640x480: scale 1, padX 0, padY 80.
        val landscape = LetterboxTransform(1f, 0f, 80f, 640, 480, 640)
        val landscapeFull = landscape.mapBoxToSourceNormalized(0f, 80f, 640f, 560f)!!
        assertEquals(0f, landscapeFull.left, 1e-4f)
        assertEquals(0f, landscapeFull.top, 1e-4f)
        assertEquals(1f, landscapeFull.right, 1e-4f)
        assertEquals(1f, landscapeFull.bottom, 1e-4f)

        // 1080x1920 upright frame: scale 640/1920, scaled width 360, padX 140.
        val tall = LetterboxTransform(640f / 1920f, 140f, 0f, 1080, 1920, 640)
        val tallFull = tall.mapBoxToSourceNormalized(140f, 0f, 500f, 640f)!!
        assertEquals(0f, tallFull.left, 1e-3f)
        assertEquals(0f, tallFull.top, 1e-3f)
        assertEquals(1f, tallFull.right, 1e-3f)
        assertEquals(1f, tallFull.bottom, 1e-3f)
    }

    @Test
    fun modelBoxMapsCorrectlyThroughLetterboxAndPreviewCrop() {
        // Model box (200,160)-(440,480) in 640 input -> source normalised (0.25,0.25)-(0.75,0.75).
        val source = portraitTransform.mapBoxToSourceNormalized(200f, 160f, 440f, 480f)!!
        val preview = cropPreviewMapping(992f, 728f, 0.75f)
        // On the 992x728 panel the 4:3 preview is cropped vertically: y band 0.2248..0.7752.
        assertEquals(248f, preview.mapX(source.left), 0.1f)
        assertEquals(744f, preview.mapX(source.right), 0.1f)
        assertEquals(33.333f, preview.mapY(source.top), 0.1f)
        assertEquals(694.667f, preview.mapY(source.bottom), 0.1f)
        // Model input centre (320,320) maps to the panel centre.
        val centre = portraitTransform.mapBoxToSourceNormalized(319f, 319f, 321f, 321f)!!
        assertEquals(496f, preview.mapX(centre.centerX), 0.1f)
        assertEquals(364f, preview.mapY(centre.centerY), 0.1f)
        assertTrue(abs(preview.mapX(0.5f) - 496f) < 0.01f)
    }
}
