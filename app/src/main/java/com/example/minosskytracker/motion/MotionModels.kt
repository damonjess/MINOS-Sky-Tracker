package com.example.minosskytracker.motion

import com.example.minosskytracker.ai.AiStatus
import com.example.minosskytracker.sky.ObservationMode
import com.example.minosskytracker.tracking.TrackObservation
import com.example.minosskytracker.tracking.TrackedObject

/** Sensitivity presets that directly change the detection threshold and minimum region area. */
enum class MotionSensitivity(
    val label: String,
    val threshold: Int,
    val minAreaPx: Int
) {
    LOW("LOW", 34, 110),
    MEDIUM("MEDIUM", 22, 50),
    HIGH("HIGH", 13, 20)
}

/** One upright, downscaled grayscale frame produced from a CameraX ImageProxy. */
data class GrayFrame(
    val luma: IntArray,
    val width: Int,
    val height: Int
)

/**
 * One moving region detected in a camera frame.
 * All coordinates are normalised to the upright analysis frame (0..1) so the UI can
 * map them onto the camera preview and the camera-relative radar panel.
 */
data class MotionDetection(
    val id: Long,
    override val centerX: Float,
    override val centerY: Float,
    override val widthNorm: Float,
    override val heightNorm: Float,
    val areaPx: Int,
    /** Mean absolute luma difference over the region, 0..255. */
    val motionMagnitude: Float,
    /** 0 = right, 90 = down in screen coordinates. Null when the direction is unclear. */
    val directionDegrees: Float?,
    /** Quality score 0..1. */
    override val confidence: Float,
    val timestampMs: Long,
    /** False when camera stabilisation confidence is poor or camera shake is excessive. */
    val reliable: Boolean
) : TrackObservation {
    // Phase 2A motion detections are diagnostic only and never carry an AI class.
    override val classId: Int? get() = null
    override val label: String? get() = null
}

/** Result of analysing one frame. */
data class MotionFrameResult(
    val detections: List<MotionDetection> = emptyList(),
    val motionLevelPercent: Float = 0f,
    val stabilizationConfidence: Float = 0f,
    val stabilizationReliable: Boolean = false,
    val excessiveMotion: Boolean = false,
    val lightingDisturbance: Boolean = false,
    val lowConfidence: Boolean = true,
    val thresholdUsed: Int = 0,
    val noiseFloor: Int = 0,
    val appliedShiftX: Float = 0f,
    val appliedShiftY: Float = 0f,
    val shiftApplied: Boolean = false,
    /** True when the global frame-shift estimate passed reliability checks. */
    val globalMotionReliable: Boolean = false,
    /** Confidence of the global frame-shift estimate. */
    val globalMotionConfidence: Float = 0f,
    /** True when the camera movement is too large to compensate reliably. */
    val globalMotionExcessive: Boolean = false,
    /** Scene content shift in normalised frame coordinates (positive = content moved right). */
    val contentShiftX: Float = 0f,
    /** Scene content shift in normalised frame coordinates (positive = content moved down). */
    val contentShiftY: Float = 0f,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0
)

/** State shown by the existing MINOS interface. */
data class MotionUiState(
    val detections: List<MotionDetection> = emptyList(),
    val fps: Float = 0f,
    val avgProcessMs: Float = 0f,
    val targetIntervalMs: Long = 80L,
    val motionLevelPercent: Float = 0f,
    val stabilizationConfidence: Float = 0f,
    val imageReliable: Boolean = false,
    val lowConfidence: Boolean = false,
    val excessiveMotion: Boolean = false,
    val hasFrame: Boolean = false,
    val lastFrameElapsedMs: Long = 0L,
    val frameAspect: Float = 0.75f,
    val cameraActive: Boolean = false,
    val cameraError: String? = null,
    val sensitivity: MotionSensitivity = MotionSensitivity.MEDIUM,
    val analyzedFrames: Long = 0L,
    val appliedShiftX: Float = 0f,
    val appliedShiftY: Float = 0f,
    // Phase 2B persistent tracking state.
    val tracks: List<TrackedObject> = emptyList(),
    val confirmedTargetCount: Int = 0,
    val selectedTrackId: Long? = null,
    /** Latched until a new lock is acquired or released; drives the lock-lost message. */
    val lockLostTrackId: Long? = null,
    // Phase 2C AI object detection and diagnostic motion state.
    val aiStatus: AiStatus = AiStatus.LOADING,
    val aiError: String? = null,
    val aiInferenceMs: Float = 0f,
    val aiFps: Float = 0f,
    val aiIntervalMs: Long = 250L,
    val aiDetectionCount: Int = 0,
    /** Phase 2A motion regions that do not overlap any recognised AI object. */
    val unclassifiedMotion: List<MotionDetection> = emptyList(),
    /** Phase 2D selectable observation profile. */
    val observationMode: ObservationMode = ObservationMode.GENERAL
)
