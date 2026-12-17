package com.example.minosskytracker.ui

import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.tracking.TrackStatus
import com.example.minosskytracker.tracking.TrackedObject
import java.util.Locale
import kotlin.math.roundToInt

/** Colour role of one AI track box. The UI maps each role to its exact palette colour. */
enum class TrackOverlayStyle {
    /** Persistent AI track with a fresh YOLO observation: green box. */
    AI_CONFIRMED,

    /** Selected persistent AI track: bright green box with brackets. */
    AI_CONFIRMED_SELECTED,

    /** Persistent AI track without a fresh observation: amber dashed box, labelled PRED. */
    AI_COASTING_PRED
}

/** Overlays selected for the camera preview and radar. */
data class CameraOverlayPlan(
    /** Persistent AI tracks to draw, one entry per track ID. Never raw motion detections. */
    val aiTracks: List<TrackedObject>,
    /** Phase 2A diagnostic motion boxes. Empty unless the diagnostics toggle is ON. */
    val diagnosticMotion: List<MotionDetection>
)

/**
 * Decide which overlays belong on the camera panel.
 *
 * AI tracks connected to persistent YOLO tracks are always included (when fresh) and never
 * duplicated. Phase 2A raw motion regions are diagnostic only and are hidden unless
 * [showMotionDiagnostics] is true. The toggle does not change AI detection or tracking.
 */
fun planCameraOverlays(
    tracks: List<TrackedObject>,
    unclassifiedMotion: List<MotionDetection>,
    showMotionDiagnostics: Boolean
): CameraOverlayPlan {
    val aiTracks = tracks
        .asSequence()
        .filter { it.isDisplayable && it.isAiTrack }
        .distinctBy { it.id }
        .toList()
    val diagnosticMotion = if (showMotionDiagnostics) {
        unclassifiedMotion.distinctBy { it.id }
    } else {
        emptyList()
    }
    return CameraOverlayPlan(
        aiTracks = aiTracks,
        diagnosticMotion = diagnosticMotion
    )
}

/** Colour role for a displayable AI track, or null when the track must not be drawn. */
fun overlayStyle(track: TrackedObject, selected: Boolean): TrackOverlayStyle? = when {
    !track.isDisplayable || !track.isAiTrack -> null
    track.status == TrackStatus.CONFIRMED && selected -> TrackOverlayStyle.AI_CONFIRMED_SELECTED
    track.status == TrackStatus.CONFIRMED -> TrackOverlayStyle.AI_CONFIRMED
    track.status == TrackStatus.COASTING -> TrackOverlayStyle.AI_COASTING_PRED
    else -> null
}

/**
 * Label for one AI track box. Coasting predictions always end with PRED.
 * Set [includeConfidence] to false for the short radar label.
 */
fun formatTrackOverlayLabel(
    track: TrackedObject,
    selected: Boolean,
    includeConfidence: Boolean = true
): String {
    val builder = StringBuilder()
    if (selected) builder.append("LOCK ")
    builder.append('T').append(String.format(Locale.US, "%02d", track.id))
    val objectLabel = track.label
    if (!objectLabel.isNullOrBlank()) {
        builder.append(' ').append(objectLabel)
        if (includeConfidence) {
            builder.append(' ')
                .append(String.format(Locale.US, "%d%%", (track.confidence * 100f).roundToInt()))
        }
    }
    if (track.status == TrackStatus.COASTING) builder.append(" PRED")
    return builder.toString()
}
