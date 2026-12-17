package com.example.minosskytracker.ui

/** Fraction of the camera panel's smaller side used as the drawn centre reticle radius. */
const val RETICLE_RADIUS_FRACTION = 0.12f

/** Visible preview rectangle in panel pixels for normalised upright-frame coordinates. */
data class PreviewMapping(
    val offsetX: Float,
    val offsetY: Float,
    val width: Float,
    val height: Float
) {
    fun mapX(normalisedX: Float): Float = offsetX + normalisedX * width
    fun mapY(normalisedY: Float): Float = offsetY + normalisedY * height
}

/**
 * CameraXViewfinder displays the preview with ContentScale.Crop: the preview fills the
 * panel and is cropped on the overflowing axis. This maps normalised coordinates from the
 * full upright analysis frame onto that visible preview rectangle.
 */
fun cropPreviewMapping(
    containerWidth: Float,
    containerHeight: Float,
    previewAspect: Float
): PreviewMapping {
    if (containerWidth <= 0f || containerHeight <= 0f) {
        return PreviewMapping(0f, 0f, 0f, 0f)
    }
    val aspect = if (previewAspect.isFinite() && previewAspect > 0f) previewAspect else 0.75f
    val containerAspect = containerWidth / containerHeight
    val displayedWidth: Float
    val displayedHeight: Float
    if (containerAspect > aspect) {
        // Panel is wider than the preview: fill width, crop top and bottom.
        displayedWidth = containerWidth
        displayedHeight = containerWidth / aspect
    } else {
        // Panel is narrower than the preview: fill height, crop left and right.
        displayedHeight = containerHeight
        displayedWidth = containerHeight * aspect
    }
    return PreviewMapping(
        offsetX = (containerWidth - displayedWidth) / 2f,
        offsetY = (containerHeight - displayedHeight) / 2f,
        width = displayedWidth,
        height = displayedHeight
    )
}

/**
 * Radius of the drawn centre reticle in frame-height units. Visually the reticle has
 * radius = min(panelWidth, panelHeight) * [RETICLE_RADIUS_FRACTION] in panel pixels.
 * The tracker compares lock distance in frame-height units, so this converts the drawn
 * circle exactly into the tracker's units for the current panel and preview aspect.
 */
fun computeReticleRadiusNorm(panelWidth: Int, panelHeight: Int, previewAspect: Float): Float {
    if (panelWidth <= 0 || panelHeight <= 0) return RETICLE_RADIUS_FRACTION
    val width = panelWidth.toFloat()
    val height = panelHeight.toFloat()
    val aspect = if (previewAspect.isFinite() && previewAspect > 0f) previewAspect else 0.75f
    val displayedHeight = if (width / height > aspect) width / aspect else height
    return RETICLE_RADIUS_FRACTION * minOf(width, height) / displayedHeight
}
