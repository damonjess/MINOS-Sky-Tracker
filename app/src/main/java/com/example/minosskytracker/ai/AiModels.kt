package com.example.minosskytracker.ai

/** State of the on-device object detector. */
enum class AiStatus {
    LOADING,
    ACTIVE,
    UNAVAILABLE
}

/** Box in normalised upright-frame coordinates (0..1). */
data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

/** One object recognised by the detector. Coordinates are normalised to the upright frame. */
data class AiDetection(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val widthNorm: Float get() = right - left
    val heightNorm: Float get() = bottom - top
}

/** Result of one model run. */
data class AiInferenceResult(
    val detections: List<AiDetection>,
    val inferenceMs: Float,
    val decodeMs: Float
)

/**
 * Maps between the letterboxed square model input and the upright camera frame.
 * [srcWidth] and [srcHeight] are the upright frame dimensions.
 */
data class LetterboxTransform(
    val scale: Float,
    val padX: Float,
    val padY: Float,
    val srcWidth: Int,
    val srcHeight: Int,
    val inputSize: Int = 640
) {
    /** Convert a box in model-input pixels to normalised upright-frame coordinates. */
    fun mapBoxToSourceNormalized(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): NormalizedBox? {
        if (scale <= 0f || srcWidth <= 0 || srcHeight <= 0) return null
        val sx1 = ((x1 - padX) / scale).coerceIn(0f, srcWidth.toFloat())
        val sy1 = ((y1 - padY) / scale).coerceIn(0f, srcHeight.toFloat())
        val sx2 = ((x2 - padX) / scale).coerceIn(0f, srcWidth.toFloat())
        val sy2 = ((y2 - padY) / scale).coerceIn(0f, srcHeight.toFloat())
        if (sx2 <= sx1 || sy2 <= sy1) return null
        return NormalizedBox(
            left = sx1 / srcWidth,
            top = sy1 / srcHeight,
            right = sx2 / srcWidth,
            bottom = sy2 / srcHeight
        )
    }

    /** Convert a normalised upright-frame point to model-input pixels (for tests/diagnostics). */
    fun mapSourceNormalizedToInput(nx: Float, ny: Float): FloatArray {
        return floatArrayOf(
            padX + nx * srcWidth * scale,
            padY + ny * srcHeight * scale
        )
    }
}
