package com.example.minosskytracker.motion

import androidx.camera.core.ImageProxy
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Converts the Y (luma) plane of a CameraX YUV_420_888 ImageProxy into an upright,
 * downscaled grayscale frame. No Bitmap is created. The output buffer is reused.
 */
class CameraFrameConverter(private val targetMaxDimension: Int = 160) {

    private var luma = IntArray(0)
    private var outWidth = 0
    private var outHeight = 0

    fun convert(image: ImageProxy): GrayFrame? {
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0 || image.planes.isEmpty()) return null

        val rotation = ((image.imageInfo.rotationDegrees % 360) + 360) % 360
        val uprightW: Int
        val uprightH: Int
        when (rotation) {
            90, 270 -> {
                uprightW = srcH
                uprightH = srcW
            }
            else -> {
                uprightW = srcW
                uprightH = srcH
            }
        }

        val scale = targetMaxDimension.toFloat() / max(uprightW, uprightH)
        val w = max(8, (uprightW * scale).roundToInt())
        val h = max(8, (uprightH * scale).roundToInt())
        if (w != outWidth || h != outHeight) {
            luma = IntArray(w * h)
            outWidth = w
            outHeight = h
        }

        val plane = image.planes[0]
        val buffer = plane.buffer
        val limit = buffer.limit()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        fun read(px: Int, py: Int): Int {
            val cx = if (px < 0) 0 else if (px >= srcW) srcW - 1 else px
            val cy = if (py < 0) 0 else if (py >= srcH) srcH - 1 else py
            val idx = cy * rowStride + cx * pixelStride
            return if (idx >= 0 && idx < limit) buffer.get(idx).toInt() and 0xFF else 0
        }

        val sw = srcW.toFloat()
        val sh = srcH.toFloat()
        val uw = uprightW.toFloat()
        val uh = uprightH.toFloat()

        var out = 0
        for (ty in 0 until h) {
            val cy = ty + 0.5f
            for (tx in 0 until w) {
                val cx = tx + 0.5f
                val fx: Float
                val fy: Float
                when (rotation) {
                    // ImageInfo.rotationDegrees is the clockwise rotation needed to make the buffer upright.
                    90 -> {
                        fx = cy * sw / uh
                        fy = sh - cx * sh / uw
                    }
                    180 -> {
                        fx = sw - cx * sw / uw
                        fy = sh - cy * sh / uh
                    }
                    270 -> {
                        fx = sw - cy * sw / uh
                        fy = cx * sh / uw
                    }
                    else -> {
                        fx = cx * sw / uw
                        fy = cy * sh / uh
                    }
                }
                val ix = floor(fx - 0.5f).toInt()
                val iy = floor(fy - 0.5f).toInt()
                // 2x2 average around the mapped point reduces downscale aliasing.
                val sum = read(ix, iy) + read(ix + 1, iy) + read(ix, iy + 1) + read(ix + 1, iy + 1)
                luma[out++] = (sum + 2) shr 2
            }
        }
        return GrayFrame(luma, w, h)
    }
}
