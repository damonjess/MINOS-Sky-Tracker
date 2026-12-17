package com.example.minosskytracker

import com.example.minosskytracker.ai.YoloInputPreparer
import com.example.minosskytracker.ai.YuvColor
import com.example.minosskytracker.ai.YuvFrame
import com.example.minosskytracker.ai.YuvGeometry
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YoloInputPreparerTest {

    private fun frame(
        width: Int,
        height: Int,
        y: ByteArray,
        u: ByteArray,
        v: ByteArray,
        rotation: Int = 0
    ): YuvFrame = YuvFrame(
        yBuffer = ByteBuffer.wrap(y),
        uBuffer = ByteBuffer.wrap(u),
        vBuffer = ByteBuffer.wrap(v),
        width = width,
        height = height,
        yRowStride = width,
        yPixelStride = 1,
        uRowStride = (width + 1) / 2,
        uPixelStride = 1,
        vRowStride = (width + 1) / 2,
        vPixelStride = 1,
        rotationDegrees = rotation
    )

    private fun solidFrame(width: Int, height: Int, yVal: Int, uVal: Int, vVal: Int, rotation: Int = 0): YuvFrame {
        val y = ByteArray(width * height) { yVal.toByte() }
        val uvW = (width + 1) / 2
        val uvH = (height + 1) / 2
        val u = ByteArray(uvW * uvH) { uVal.toByte() }
        val v = ByteArray(uvW * uvH) { vVal.toByte() }
        return frame(width, height, y, u, v, rotation)
    }

    @Test
    fun yuvColorConvertsWhiteBlackRedAndGray() {
        assertEquals(0xFFFFFF, YuvColor.yuvToRgb(235, 128, 128))
        assertEquals(0x000000, YuvColor.yuvToRgb(16, 128, 128))
        assertEquals(0xFF0000, YuvColor.yuvToRgb(81, 90, 240))
        assertEquals(0x828282, YuvColor.yuvToRgb(128, 128, 128))
    }

    @Test
    fun solidWhiteFrameFillsRgbTensorWithOnes() {
        val preparer = YoloInputPreparer(inputSize = 8)
        val transform = preparer.prepare(solidFrame(4, 4, 235, 128, 128))
        assertEquals(2f, transform.scale, 1e-5f)
        assertEquals(0f, transform.padX, 1e-5f)
        assertEquals(0f, transform.padY, 1e-5f)
        assertEquals(4, transform.srcWidth)
        assertEquals(4, transform.srcHeight)
        val plane = 8 * 8
        assertEquals(1f, preparer.tensor[0], 1e-3f)
        assertEquals(1f, preparer.tensor[plane], 1e-3f)
        assertEquals(1f, preparer.tensor[2 * plane], 1e-3f)
        assertEquals(1f, preparer.tensor[plane - 1], 1e-3f)
    }

    @Test
    fun redFrameFillsRgbChannelsInCorrectOrder() {
        val preparer = YoloInputPreparer(inputSize = 2)
        preparer.prepare(solidFrame(2, 2, 81, 90, 240))
        val plane = 2 * 2
        assertTrue(preparer.tensor[0] > 0.95f)
        assertTrue(preparer.tensor[plane] < 0.05f)
        assertTrue(preparer.tensor[2 * plane] < 0.05f)
    }

    @Test
    fun portraitFrameIsLetterboxedWithGrayPadding() {
        val preparer = YoloInputPreparer(inputSize = 8)
        val transform = preparer.prepare(solidFrame(4, 8, 235, 128, 128))
        assertEquals(1f, transform.scale, 1e-5f)
        assertEquals(2f, transform.padX, 1e-5f)
        assertEquals(0f, transform.padY, 1e-5f)
        assertEquals(4, transform.srcWidth)
        assertEquals(8, transform.srcHeight)
        // Row 0: x=0,1 are padding; x=2..5 are image; x=6,7 are padding.
        assertEquals(YoloInputPreparer.PADDING_VALUE, preparer.tensor[0], 1e-4f)
        assertEquals(YoloInputPreparer.PADDING_VALUE, preparer.tensor[1], 1e-4f)
        assertEquals(1f, preparer.tensor[2], 1e-3f)
        assertEquals(1f, preparer.tensor[5], 1e-3f)
        assertEquals(YoloInputPreparer.PADDING_VALUE, preparer.tensor[6], 1e-4f)
        assertEquals(YoloInputPreparer.PADDING_VALUE, preparer.tensor[7], 1e-4f)
    }

    @Test
    fun rotation90FrameIsLetterboxedUsingUprightDimensions() {
        val preparer = YoloInputPreparer(inputSize = 8)
        // Source 4x2 rotated 90 degrees -> upright 2x4.
        val transform = preparer.prepare(solidFrame(4, 2, 235, 128, 128, rotation = 90))
        assertEquals(2f, transform.scale, 1e-5f)
        assertEquals(2f, transform.padX, 1e-5f)
        assertEquals(0f, transform.padY, 1e-5f)
        assertEquals(2, transform.srcWidth)
        assertEquals(4, transform.srcHeight)
        assertEquals(YoloInputPreparer.PADDING_VALUE, preparer.tensor[0], 1e-4f)
        assertEquals(1f, preparer.tensor[2], 1e-3f)
    }

    @Test
    fun uprightToSourceMappingMatchesCameraRotation() {
        val out = FloatArray(2)
        // Source 4 wide, 2 high.
        YuvGeometry.mapUprightToSource(1f, 1f, 4, 2, 0, out)
        assertEquals(1f, out[0], 1e-5f)
        assertEquals(1f, out[1], 1e-5f)

        YuvGeometry.mapUprightToSource(1f, 1f, 4, 2, 90, out)
        assertEquals(1f, out[0], 1e-5f)
        assertEquals(1f, out[1], 1e-5f)

        YuvGeometry.mapUprightToSource(1f, 1f, 4, 2, 180, out)
        assertEquals(3f, out[0], 1e-5f)
        assertEquals(1f, out[1], 1e-5f)

        YuvGeometry.mapUprightToSource(1f, 1f, 4, 2, 270, out)
        assertEquals(3f, out[0], 1e-5f)
        assertEquals(1f, out[1], 1e-5f)
    }
}
