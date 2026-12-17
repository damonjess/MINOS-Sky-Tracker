package com.example.minosskytracker.ai

import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/** Non-copying view of one YUV_420_888 camera frame. */
class YuvFrame(
    val yBuffer: ByteBuffer,
    val uBuffer: ByteBuffer,
    val vBuffer: ByteBuffer,
    val width: Int,
    val height: Int,
    val yRowStride: Int,
    val yPixelStride: Int,
    val uRowStride: Int,
    val uPixelStride: Int,
    val vRowStride: Int,
    val vPixelStride: Int,
    val rotationDegrees: Int
)

/** Integer BT.601 limited-range YUV to RGB conversion. */
object YuvColor {
    fun yuvToRgb(y: Int, u: Int, v: Int): Int {
        val yy = y - 16
        val uu = u - 128
        val vv = v - 128
        val r = ((298 * yy + 409 * vv + 128) shr 8).coerceIn(0, 255)
        val g = ((298 * yy - 100 * uu - 208 * vv + 128) shr 8).coerceIn(0, 255)
        val b = ((298 * yy + 516 * uu + 128) shr 8).coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }
}

/** Maps upright-frame coordinates back to source-buffer coordinates for each rotation. */
object YuvGeometry {
    fun mapUprightToSource(
        ux: Float,
        uy: Float,
        srcW: Int,
        srcH: Int,
        rotationDegrees: Int,
        out: FloatArray
    ) {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val uw = if (rot == 90 || rot == 270) srcH.toFloat() else srcW.toFloat()
        val uh = if (rot == 90 || rot == 270) srcW.toFloat() else srcH.toFloat()
        when (rot) {
            90 -> {
                out[0] = uy * srcW / uh
                out[1] = srcH - ux * srcH / uw
            }
            180 -> {
                out[0] = srcW - ux * srcW / uw
                out[1] = srcH - uy * srcH / uh
            }
            270 -> {
                out[0] = srcW - uy * srcW / uh
                out[1] = ux * srcH / uw
            }
            else -> {
                out[0] = ux * srcW / uw
                out[1] = uy * srcH / uh
            }
        }
    }
}

/**
 * Converts a YUV_420_888 frame into the [1, 3, inputSize, inputSize] float tensor
 * expected by YOLOv8: RGB order, values 0..1, aspect-preserving letterbox with
 * gray (114) padding. The tensor is reused between frames.
 */
class YoloInputPreparer(val inputSize: Int = 640) {
    val tensor = FloatArray(3 * inputSize * inputSize)
    private val point = FloatArray(2)

    fun prepare(image: ImageProxy): LetterboxTransform? {
        val planes = image.planes
        if (planes.size < 3) return null
        val y = planes[0]
        val u = planes[1]
        val v = planes[2]
        val frame = YuvFrame(
            yBuffer = y.buffer,
            uBuffer = u.buffer,
            vBuffer = v.buffer,
            width = image.width,
            height = image.height,
            yRowStride = y.rowStride,
            yPixelStride = y.pixelStride,
            uRowStride = u.rowStride,
            uPixelStride = u.pixelStride,
            vRowStride = v.rowStride,
            vPixelStride = v.pixelStride,
            rotationDegrees = image.imageInfo.rotationDegrees
        )
        return prepare(frame)
    }

    fun prepare(frame: YuvFrame): LetterboxTransform {
        val srcW = frame.width
        val srcH = frame.height
        require(srcW > 0 && srcH > 0) { "Invalid YUV frame size" }
        val rot = ((frame.rotationDegrees % 360) + 360) % 360
        val uprightW = if (rot == 90 || rot == 270) srcH else srcW
        val uprightH = if (rot == 90 || rot == 270) srcW else srcH
        val scale = min(inputSize.toFloat() / uprightW, inputSize.toFloat() / uprightH)
        val scaledW = (uprightW * scale).roundToInt().coerceIn(1, inputSize)
        val scaledH = (uprightH * scale).roundToInt().coerceIn(1, inputSize)
        val padX = (inputSize - scaledW) / 2
        val padY = (inputSize - scaledH) / 2
        tensor.fill(PADDING_VALUE)

        val planeSize = inputSize * inputSize
        val yBuffer = frame.yBuffer
        val uBuffer = frame.uBuffer
        val vBuffer = frame.vBuffer
        val yLimit = yBuffer.limit()
        val uLimit = uBuffer.limit()
        val vLimit = vBuffer.limit()
        val yRowStride = frame.yRowStride
        val yPixelStride = frame.yPixelStride
        val uRowStride = frame.uRowStride
        val uPixelStride = frame.uPixelStride
        val vRowStride = frame.vRowStride
        val vPixelStride = frame.vPixelStride
        val invScaleX = uprightW.toFloat() / scaledW
        val invScaleY = uprightH.toFloat() / scaledH

        for (dy in 0 until scaledH) {
            val uy = (dy + 0.5f) * invScaleY
            val destRow = (padY + dy) * inputSize + padX
            for (dx in 0 until scaledW) {
                val ux = (dx + 0.5f) * invScaleX
                YuvGeometry.mapUprightToSource(ux, uy, srcW, srcH, rot, point)
                val sx = point[0].roundToInt().coerceIn(0, srcW - 1)
                val sy = point[1].roundToInt().coerceIn(0, srcH - 1)
                val yIdx = sy * yRowStride + sx * yPixelStride
                val uvX = sx shr 1
                val uvY = sy shr 1
                val uIdx = uvY * uRowStride + uvX * uPixelStride
                val vIdx = uvY * vRowStride + uvX * vPixelStride
                val yVal = if (yIdx in 0 until yLimit) yBuffer.get(yIdx).toInt() and 0xFF else 16
                val uVal = if (uIdx in 0 until uLimit) uBuffer.get(uIdx).toInt() and 0xFF else 128
                val vVal = if (vIdx in 0 until vLimit) vBuffer.get(vIdx).toInt() and 0xFF else 128
                val rgb = YuvColor.yuvToRgb(yVal, uVal, vVal)
                val r = ((rgb shr 16) and 0xFF) / 255f
                val g = ((rgb shr 8) and 0xFF) / 255f
                val b = (rgb and 0xFF) / 255f
                val dest = destRow + dx
                tensor[dest] = r
                tensor[planeSize + dest] = g
                tensor[2 * planeSize + dest] = b
            }
        }
        return LetterboxTransform(
            scale = scale,
            padX = padX.toFloat(),
            padY = padY.toFloat(),
            srcWidth = uprightW,
            srcHeight = uprightH,
            inputSize = inputSize
        )
    }

    companion object {
        const val PADDING_VALUE = 114f / 255f
    }
}
