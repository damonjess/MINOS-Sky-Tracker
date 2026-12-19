package com.example.minosskytracker.motion

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.example.minosskytracker.ai.AiCadencePolicy
import com.example.minosskytracker.ai.AiStatus
import com.example.minosskytracker.ai.LetterboxTransform
import com.example.minosskytracker.ai.YoloInputPreparer
import com.example.minosskytracker.ai.YoloV8Detector
import com.example.minosskytracker.field.FieldSample
import com.example.minosskytracker.field.FieldTestLogger
import com.example.minosskytracker.sky.ObservationMode
import com.example.minosskytracker.sky.SkyObservationPolicy
import com.example.minosskytracker.sky.SkyObservationTelemetry
import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TargetLockOutcome
import com.example.minosskytracker.tracking.TrackDetection
import com.example.minosskytracker.tracking.TrackingFrameResult
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Owns the background executors and connects CameraX ImageAnalysis frames to:
 *  - the Phase 2A motion detection engine (diagnostic motion regions),
 *  - the Phase 2C on-device YOLOv8n detector (primary object source),
 *  - the persistent tracker (AI detections only).
 *
 * Motion frames run on "minos-motion". AI inference runs on "minos-ai" so it never
 * blocks the UI thread or the motion loop. The tracker predicts between AI frames.
 */
class MotionAnalyzerController(context: Context) {

    private val appContext = context.applicationContext
    private val engine = MotionDetectionEngine()
    private val converter = CameraFrameConverter(160)
    private val deviceDescription =
        "${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE} " +
            "(API ${Build.VERSION.SDK_INT}); model=$MODEL_ASSET input=$AI_INPUT_SIZE"
    private val fieldLog = FieldTestLogger(appContext, deviceDescription)
    private val trackingEngine = ObjectTrackingEngine(
        log = { message -> Log.d(TRACK_TAG, message) },
        onEvent = { event -> fieldLog.onTrackingEvent(event) }
    )
    private val aiDetector = YoloV8Detector(
        context = appContext,
        modelAsset = MODEL_ASSET,
        inputSize = AI_INPUT_SIZE
    )
    private val aiInputPreparer = YoloInputPreparer(AI_INPUT_SIZE)

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "minos-motion").apply { isDaemon = true }
    }
    private val aiExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "minos-ai").apply { isDaemon = true }
    }

    private val _uiState = MutableStateFlow(MotionUiState())
    val uiState: StateFlow<MotionUiState> = _uiState

    private val _sensitivity = MutableStateFlow(MotionSensitivity.MEDIUM)
    val sensitivity: StateFlow<MotionSensitivity> = _sensitivity

    private val fpsTimestamps = ArrayDeque<Long>()
    private val aiTimestamps = ArrayDeque<Long>()
    private var lastAnalyzedElapsedMs = 0L
    private var lastProcessedElapsedMs = 0L
    private var lastLogElapsedMs = 0L
    private var lastTrackLogElapsedMs = 0L
    private var lastAiLogElapsedMs = 0L
    private var minIntervalMs = 80L
    private var avgProcessMs = 0f
    private var processedFrames = 0L
    private var lastFieldSampleElapsedMs = 0L

    @Volatile
    private var fieldLogEnabled = true

    // AI state shared between the motion thread, the AI thread and the UI.
    @Volatile
    private var aiStatus = AiStatus.LOADING
    @Volatile
    private var aiError: String? = null
    @Volatile
    private var aiLoadMs = 0L
    @Volatile
    private var aiInferenceMs = 0f
    @Volatile
    private var aiDecodeMs = 0f
    @Volatile
    private var aiPrepMs = 0f
    @Volatile
    private var aiLatencyMs = 0L
    @Volatile
    private var aiFps = 0f
    @Volatile
    private var aiIntervalMs = AiCadencePolicy.INITIAL_INTERVAL_MS
    @Volatile
    private var aiDetectionCount = 0
    @Volatile
    private var lastAiSubmitMs = 0L
    @Volatile
    private var lastObservedAiStatus = AiStatus.LOADING
    @Volatile
    private var aiFrames = 0L
    @Volatile
    private var aiErrors = 0L
    @Volatile
    private var consecutiveAiFailures = 0
    private val aiBusy = AtomicBoolean(false)
    private val pendingAiResult = AtomicReference<PendingAiResult?>(null)

    private data class PendingAiResult(
        val detections: List<TrackDetection>,
        val frameElapsedMs: Long,
        val frameAspect: Float,
        val inferenceMs: Float,
        val decodeMs: Float,
        val prepMs: Float,
        val rawDetectionCount: Int
    )

    @Volatile
    private var lockLostLatch: Long? = null

    @Volatile
    private var lastSignificantCameraMotionMs = 0L

    @Volatile
    private var observationMode = ObservationMode.GENERAL

    @Volatile
    private var closed = false

    private val analyzer = object : ImageAnalysis.Analyzer {
        override fun analyze(image: ImageProxy) {
            processImage(image)
        }
    }

    init {
        aiExecutor.execute { loadModel() }
    }

    private fun loadModel() {
        try {
            val loadMs = aiDetector.load()
            aiLoadMs = loadMs
            aiStatus = AiStatus.ACTIVE
            aiError = null
            Log.i(
                AI_TAG,
                String.format(
                    Locale.US,
                    "status=ACTIVE loadMs=%d model=%s inputSize=%d",
                    loadMs,
                    MODEL_ASSET,
                    AI_INPUT_SIZE
                )
            )
        } catch (error: Throwable) {
            aiStatus = AiStatus.UNAVAILABLE
            aiError = error.localizedMessage ?: error.javaClass.simpleName
            Log.e(AI_TAG, "status=UNAVAILABLE model load failed: ${error.message}", error)
        }
    }

    fun attach(analysis: ImageAnalysis) {
        analysis.setAnalyzer(executor, analyzer)
    }

    fun detach(analysis: ImageAnalysis) {
        try {
            analysis.clearAnalyzer()
        } catch (error: Exception) {
            Log.w(TAG, "Failed to clear analyzer", error)
        }
    }

    fun setSensitivity(value: MotionSensitivity) {
        _sensitivity.value = value
        _uiState.update { it.copy(sensitivity = value) }
    }

    /** Switch between general observation and Sky Observation without reloading YOLO. */
    fun setObservationMode(mode: ObservationMode) {
        if (observationMode == mode) return
        observationMode = mode
        trackingEngine.setObservationMode(mode)
        fieldLog.setMode(mode)
        _uiState.update { it.copy(observationMode = mode) }
        Log.i(TAG, "observationMode=${mode.name}")
    }

    /** Feed the real camera zoom ratio into the local field-test log. */
    fun setCameraZoom(ratio: Float) {
        fieldLog.setZoom(ratio)
    }

    /** Enable or disable local field-test CSV logging. */
    fun setFieldLogEnabled(enabled: Boolean) {
        if (fieldLogEnabled == enabled) return
        fieldLogEnabled = enabled
        if (enabled) {
            if (_uiState.value.cameraActive) fieldLog.startSession(deviceDescription)
        } else {
            fieldLog.stopSession("logging_disabled")
        }
        Log.i(TAG, "fieldLog enabled=$enabled sessions=${fieldLog.sessionCount()}")
    }

    /** Build one CSV report from all stored field-test sessions, or null when empty. */
    fun exportFieldReport(): File? = fieldLog.exportReport()

    /**
     * CAPTURE TARGET / RELEASE TARGET action. Called on the UI thread.
     * Locks the nearest confirmed AI track to the reticle, releases an active lock, or
     * returns NoTarget when nothing suitable is near the reticle.
     *
     * [reticleRadiusNorm] is the drawn reticle radius in frame-height units, derived
     * from the camera panel layout so the lock area matches the visible reticle.
     */
    fun captureOrReleaseTarget(reticleRadiusNorm: Float? = null): TargetLockOutcome {
        val state = _uiState.value
        val existing = state.selectedTrackId
        if (existing != null) {
            val released = trackingEngine.releaseTarget() ?: existing
            lockLostLatch = null
            _uiState.update { it.copy(selectedTrackId = null, lockLostTrackId = null) }
            return TargetLockOutcome.Released(released)
        }
        val now = SystemClock.elapsedRealtime()
        val fresh = state.hasFrame &&
            state.lastFrameElapsedMs > 0L &&
            now - state.lastFrameElapsedMs <= LOCK_FRAME_FRESH_MS
        if (!fresh) return TargetLockOutcome.NoTarget
        val id = trackingEngine.requestTargetLock(reticleRadiusNorm) ?: return TargetLockOutcome.NoTarget
        lockLostLatch = null
        _uiState.update { it.copy(selectedTrackId = id, lockLostTrackId = null) }
        return TargetLockOutcome.Locked(id)
    }

    fun onCameraActive() {
        _uiState.update {
            it.copy(cameraActive = true, cameraError = null)
        }
        val fieldSession = if (fieldLogEnabled) fieldLog.startSession(deviceDescription) else null
        Log.i(
            TAG,
            "Camera session active  fieldLog=${fieldSession ?: "OFF"} dir=${fieldLog.directory.absolutePath}"
        )
    }

    fun onCameraStopped() {
        fieldLog.stopSession("camera_stopped")
        trackingEngine.reset()
        pendingAiResult.set(null)
        lockLostLatch = null
        lastSignificantCameraMotionMs = 0L
        _uiState.update {
            it.copy(
                cameraActive = false,
                detections = emptyList(),
                unclassifiedMotion = emptyList(),
                tracks = emptyList(),
                confirmedTargetCount = 0,
                selectedTrackId = null,
                lockLostTrackId = null,
                aiDetectionCount = 0,
                aiFps = 0f,
                fps = 0f,
                hasFrame = false,
                lastFrameElapsedMs = 0L
            )
        }
        Log.i(TAG, "Camera session stopped")
    }

    fun onCameraError(message: String) {
        fieldLog.stopSession("camera_error")
        trackingEngine.reset()
        pendingAiResult.set(null)
        lockLostLatch = null
        lastSignificantCameraMotionMs = 0L
        _uiState.update {
            it.copy(
                cameraActive = false,
                cameraError = message,
                detections = emptyList(),
                unclassifiedMotion = emptyList(),
                tracks = emptyList(),
                confirmedTargetCount = 0,
                selectedTrackId = null,
                lockLostTrackId = null,
                aiDetectionCount = 0,
                aiFps = 0f,
                fps = 0f,
                hasFrame = false,
                lowConfidence = true
            )
        }
        Log.w(TAG, "Camera error: $message")
    }

    fun shutdown() {
        closed = true
        fieldLog.close()
        executor.shutdown()
        try {
            aiExecutor.execute { aiDetector.close() }
        } catch (_: Exception) {
            aiDetector.close()
        }
        aiExecutor.shutdown()
        engine.resetPrevious()
        trackingEngine.reset()
    }

    private fun processImage(image: ImageProxy) {
        if (closed) {
            image.close()
            return
        }
        val startNs = System.nanoTime()
        val now = SystemClock.elapsedRealtime()

        // Drop frames instead of queueing: process at most one frame per target interval.
        if (lastAnalyzedElapsedMs != 0L && now - lastAnalyzedElapsedMs < minIntervalMs) {
            image.close()
            return
        }
        lastAnalyzedElapsedMs = now

        val gray: GrayFrame?
        val timestampMs: Long
        try {
            timestampMs = image.imageInfo.timestamp / 1_000_000L
            gray = converter.convert(image)
        } catch (error: Exception) {
            Log.w(TAG, "Frame conversion failed", error)
            image.close()
            return
        }
        if (gray == null) {
            image.close()
            return
        }

        // Prepare the AI input tensor on this thread while the ImageProxy is still open.
        // The tensor is reused, so only prepare when the AI thread is idle.
        var aiDue = false
        var aiTransform: LetterboxTransform? = null
        var aiPrepMsLocal = 0f
        if (aiStatus == AiStatus.ACTIVE &&
            (lastAiSubmitMs == 0L || now - lastAiSubmitMs >= aiIntervalMs) &&
            aiBusy.compareAndSet(false, true)
        ) {
            aiDue = true
            try {
                val prepStartNs = System.nanoTime()
                aiTransform = aiInputPreparer.prepare(image)
                aiPrepMsLocal = (System.nanoTime() - prepStartNs) / 1_000_000f
            } catch (error: Throwable) {
                Log.w(AI_TAG, "AI input preparation failed", error)
                aiErrors++
                aiTransform = null
            }
            if (aiTransform == null) aiBusy.set(false)
        }
        image.close()

        // After a pause or long gap, do not compare across scenes or coast old tracks.
        if (lastProcessedElapsedMs != 0L && now - lastProcessedElapsedMs > 1200L) {
            engine.resetPrevious()
            fpsTimestamps.clear()
            val released = trackingEngine.reset()
            if (released != null) lockLostLatch = released
            pendingAiResult.set(null)
            lastSignificantCameraMotionMs = 0L
        }
        lastProcessedElapsedMs = now

        val result = try {
            engine.analyze(gray, timestampMs, _sensitivity.value)
        } catch (error: Exception) {
            Log.w(TAG, "Analysis failed", error)
            if (aiDue && aiTransform != null) aiBusy.set(false)
            return
        }

        val frameAspect = gray.width.toFloat() / gray.height.toFloat()

        // Submit AI inference on its own thread. The input tensor is not modified again
        // until the AI task releases aiBusy.
        if (aiDue && aiTransform != null) {
            lastAiSubmitMs = now
            val transform = aiTransform
            val prepMs = aiPrepMsLocal
            val modeForInference = observationMode
            try {
                aiExecutor.execute {
                    runAiInference(transform, prepMs, now, frameAspect, modeForInference)
                }
            } catch (error: Exception) {
                aiBusy.set(false)
                Log.w(AI_TAG, "AI task rejected", error)
            }
        }

        // Apply the latest AI result to the tracker, then project tracks to the current time.
        var lockLostFromUpdate: Long? = null
        val pending = pendingAiResult.getAndSet(null)
        if (pending != null) {
            // An AI result from before a significant camera movement describes the old
            // scene coordinates. Drop it so old boxes cannot be drawn after the move.
            if (pending.frameElapsedMs >= lastSignificantCameraMotionMs) {
                try {
                    val updated = trackingEngine.update(
                        pending.detections,
                        pending.frameElapsedMs,
                        pending.frameAspect
                    )
                    lockLostFromUpdate = updated.lockLostTrackId
                    if (fieldLogEnabled) {
                        fieldLog.recordTracks(updated.tracks, pending.frameElapsedMs)
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Tracking update failed", error)
                }
            }
            aiInferenceMs = pending.inferenceMs
            aiDecodeMs = pending.decodeMs
            aiPrepMs = pending.prepMs
            aiLatencyMs = (now - pending.frameElapsedMs).coerceAtLeast(0L)
            aiDetectionCount = pending.rawDetectionCount
            aiFrames++
            aiTimestamps.addLast(pending.frameElapsedMs)
            while (aiTimestamps.size > 20) aiTimestamps.removeFirst()
            aiFps = if (aiTimestamps.size >= 2) {
                val span = (aiTimestamps.last() - aiTimestamps.first()).coerceAtLeast(1L)
                (aiTimestamps.size - 1) * 1000f / span
            } else {
                0f
            }
            val totalAiMs = pending.inferenceMs + pending.decodeMs + pending.prepMs
            aiIntervalMs = AiCadencePolicy.nextIntervalMs(aiIntervalMs, totalAiMs)
        }

        // Feed the global camera-motion estimate into the tracker. Significant movement
        // hides old predicted boxes and compensates reliable movement; excessive movement
        // clears old tracks instead of guessing where they went.
        var lockLostFromMotion: Long? = null
        try {
            val motionOutcome = trackingEngine.onCameraMotion(
                shiftXNorm = result.contentShiftX,
                shiftYNorm = result.contentShiftY,
                frameAspect = frameAspect,
                confidence = result.globalMotionConfidence,
                reliable = result.globalMotionReliable,
                excessive = result.globalMotionExcessive,
                nowMs = now
            )
            if (motionOutcome.significant) {
                lastSignificantCameraMotionMs = now
                if (motionOutcome.tracksReset) pendingAiResult.set(null)
                if (motionOutcome.releasedTrackId != null) {
                    lockLostFromMotion = motionOutcome.releasedTrackId
                }
            }
        } catch (error: Exception) {
            Log.w(TRACK_TAG, "Camera motion update failed", error)
        }

        // If AI became unavailable, clear tracks so stale boxes are not shown.
        val currentAiStatus = aiStatus
        if (currentAiStatus != AiStatus.ACTIVE && lastObservedAiStatus == AiStatus.ACTIVE) {
            val released = trackingEngine.reset()
            if (released != null) lockLostLatch = released
            pendingAiResult.set(null)
            aiDetectionCount = 0
            aiFps = 0f
        }
        lastObservedAiStatus = currentAiStatus

        val lockLostThisFrame = lockLostFromUpdate ?: lockLostFromMotion
        val tracking: TrackingFrameResult = if (currentAiStatus == AiStatus.ACTIVE) {
            try {
                val projected = trackingEngine.predictOnly(now)
                if (lockLostThisFrame != null) {
                    projected.copy(lockLostTrackId = lockLostThisFrame)
                } else {
                    projected
                }
            } catch (error: Exception) {
                Log.w(TAG, "Tracking projection failed", error)
                TrackingFrameResult()
            }
        } else {
            TrackingFrameResult()
        }
        if (tracking.lockLostTrackId != null) {
            lockLostLatch = tracking.lockLostTrackId
        }

        // Phase 2A motion regions that do not overlap a recognised AI track are reported
        // separately as UNCLASSIFIED MOTION. They never enter the tracker. This stays
        // available while AI is loading or unavailable; diagnostics are hidden by default
        // and shown only when the user turns on MOTION DIAGNOSTICS.
        val unclassified = UnclassifiedMotionFilter.filter(
            result.detections,
            tracking.tracks,
            observationMode
        )

        val processMs = (System.nanoTime() - startNs) / 1_000_000f

        fpsTimestamps.addLast(now)
        while (fpsTimestamps.size > 30) fpsTimestamps.removeFirst()
        val fps = if (fpsTimestamps.size >= 2) {
            val span = (fpsTimestamps.last() - fpsTimestamps.first()).coerceAtLeast(1L)
            (fpsTimestamps.size - 1) * 1000f / span
        } else {
            0f
        }

        avgProcessMs = if (processedFrames == 0L) {
            processMs
        } else {
            avgProcessMs * 0.85f + processMs * 0.15f
        }
        processedFrames++

        // Phase 2E local field-test sample (CSV text only, no video).
        if (fieldLogEnabled && now - lastFieldSampleElapsedMs >= FIELD_SAMPLE_INTERVAL_MS) {
            lastFieldSampleElapsedMs = now
            val pssKb = try {
                Debug.getPss()
            } catch (_: Exception) {
                -1L
            }
            fieldLog.recordSample(
                FieldSample(
                    elapsedMs = now,
                    aiInferMs = aiInferenceMs,
                    aiDecodeMs = aiDecodeMs,
                    aiPrepMs = aiPrepMs,
                    aiLatencyMs = aiLatencyMs,
                    aiFps = aiFps,
                    aiIntervalMs = aiIntervalMs,
                    motionFps = fps,
                    avgProcessMs = avgProcessMs,
                    pssKb = pssKb,
                    cameraConfidence = result.stabilizationConfidence,
                    globalMotionConfidence = result.globalMotionConfidence,
                    lowConfidence = result.lowConfidence,
                    imageReliable = result.stabilizationReliable &&
                        !result.excessiveMotion && !result.lightingDisturbance,
                    activeTracks = tracking.tracks.size,
                    confirmedTargets = tracking.confirmedTargetCount,
                    tentativeTracks = tracking.tentativeCount,
                    coastingTracks = tracking.coastingCount,
                    lostTracks = tracking.lostCount,
                    aiDetections = aiDetectionCount,
                    unclassifiedMotion = unclassified.size
                )
            )
            if (tracking.tracks.isNotEmpty()) {
                fieldLog.recordProjection(tracking.tracks, now)
            }
        }

        // Adapt the motion analysis rate to keep processing time well below the interval.
        if (processedFrames % 15L == 0L) {
            minIntervalMs = when {
                avgProcessMs > minIntervalMs * 0.65f -> (minIntervalMs + 10L).coerceAtMost(200L)
                avgProcessMs < minIntervalMs * 0.30f && minIntervalMs > 66L -> (minIntervalMs - 5L).coerceAtLeast(66L)
                else -> minIntervalMs
            }
        }

        if (now - lastLogElapsedMs >= 5000L) {
            lastLogElapsedMs = now
            val pssKb = try {
                Debug.getPss()
            } catch (_: Exception) {
                -1L
            }
            val skyTelemetry = SkyObservationTelemetry.summarize(
                mode = observationMode,
                tracks = tracking.tracks,
                unclassifiedMotion = unclassified,
                selectedTrackId = tracking.selectedTrackId,
                nowMs = now,
                framesFresh = true
            )
            Log.d(
                METRICS_TAG,
                String.format(
                    Locale.US,
                    "fps=%.1f avgMs=%.1f intervalMs=%d detections=%d motionPct=%.2f stab=%.2f rel=%s excessive=%s lowConf=%s threshold=%d noise=%d shift=(%.3f,%.3f) globalRel=%s globalConf=%.2f globalExcessive=%s contentShift=(%.3f,%.3f) activeTracks=%d targets=%d tentative=%d coasting=%d lost=%d selectedId=%d pssKb=%d frames=%d aiStatus=%s aiInferMs=%.1f aiDecodeMs=%.1f aiPrepMs=%.1f aiFps=%.1f aiIntervalMs=%d aiDetections=%d unclassifiedMotion=%d aiFrames=%d aiErrors=%d aiLoadMs=%d mode=%s skyConfirmed=%d skyAirplane=%d skyBird=%d skyUnknown=%d skyPredicted=%d",
                    fps,
                    avgProcessMs,
                    minIntervalMs,
                    result.detections.size,
                    result.motionLevelPercent,
                    result.stabilizationConfidence,
                    result.stabilizationReliable,
                    result.excessiveMotion,
                    result.lowConfidence,
                    result.thresholdUsed,
                    result.noiseFloor,
                    result.appliedShiftX,
                    result.appliedShiftY,
                    result.globalMotionReliable,
                    result.globalMotionConfidence,
                    result.globalMotionExcessive,
                    result.contentShiftX,
                    result.contentShiftY,
                    tracking.tracks.size,
                    tracking.confirmedTargetCount,
                    tracking.tentativeCount,
                    tracking.coastingCount,
                    tracking.lostCount,
                    tracking.selectedTrackId ?: -1L,
                    pssKb,
                    processedFrames,
                    currentAiStatus.name,
                    aiInferenceMs,
                    aiDecodeMs,
                    aiPrepMs,
                    aiFps,
                    aiIntervalMs,
                    aiDetectionCount,
                    unclassified.size,
                    aiFrames,
                    aiErrors,
                    aiLoadMs,
                    observationMode.name,
                    skyTelemetry.confirmedTargets,
                    skyTelemetry.airplaneCount,
                    skyTelemetry.birdCount,
                    skyTelemetry.unknownMovingCount,
                    skyTelemetry.predictedTargets
                )
            )
        }

        if (now - lastAiLogElapsedMs >= 5000L) {
            lastAiLogElapsedMs = now
            Log.d(
                AI_TAG,
                String.format(
                    Locale.US,
                    "status=%s mode=%s inferMs=%.1f decodeMs=%.1f prepMs=%.1f aiFps=%.1f intervalMs=%d detections=%d unclassified=%d tracks=%d targets=%d aiFrames=%d aiErrors=%d loadMs=%d",
                    currentAiStatus.name,
                    observationMode.name,
                    aiInferenceMs,
                    aiDecodeMs,
                    aiPrepMs,
                    aiFps,
                    aiIntervalMs,
                    aiDetectionCount,
                    unclassified.size,
                    tracking.tracks.size,
                    tracking.confirmedTargetCount,
                    aiFrames,
                    aiErrors,
                    aiLoadMs
                )
            )
        }

        if (now - lastTrackLogElapsedMs >= 500L &&
            (tracking.tracks.isNotEmpty() || tracking.selectedTrackId != null)
        ) {
            lastTrackLogElapsedMs = now
            Log.d(TRACK_TAG, formatTrackSnapshot(tracking, now))
        }

        _uiState.update { state ->
            state.copy(
                detections = result.detections,
                unclassifiedMotion = unclassified,
                tracks = tracking.tracks,
                confirmedTargetCount = tracking.confirmedTargetCount,
                selectedTrackId = tracking.selectedTrackId,
                lockLostTrackId = lockLostLatch,
                fps = fps,
                avgProcessMs = avgProcessMs,
                targetIntervalMs = minIntervalMs,
                motionLevelPercent = result.motionLevelPercent,
                stabilizationConfidence = result.stabilizationConfidence,
                imageReliable = result.stabilizationReliable && !result.excessiveMotion && !result.lightingDisturbance,
                lowConfidence = result.lowConfidence,
                excessiveMotion = result.excessiveMotion,
                hasFrame = true,
                lastFrameElapsedMs = now,
                frameAspect = frameAspect,
                analyzedFrames = processedFrames,
                appliedShiftX = result.appliedShiftX,
                appliedShiftY = result.appliedShiftY,
                aiStatus = currentAiStatus,
                aiError = aiError,
                aiInferenceMs = aiInferenceMs,
                aiFps = aiFps,
                aiIntervalMs = aiIntervalMs,
                aiDetectionCount = aiDetectionCount
            )
        }
    }

    private fun runAiInference(
        transform: LetterboxTransform,
        prepMs: Float,
        frameElapsedMs: Long,
        frameAspect: Float,
        mode: ObservationMode
    ) {
        try {
            val profile = SkyObservationPolicy.profileFor(mode)
            val result = aiDetector.detect(aiInputPreparer.tensor, transform, profile)
            val detections = ArrayList<TrackDetection>(result.detections.size)
            for (d in result.detections) {
                detections.add(
                    TrackDetection(
                        centerX = d.centerX,
                        centerY = d.centerY,
                        widthNorm = d.widthNorm,
                        heightNorm = d.heightNorm,
                        confidence = d.confidence,
                        classId = d.classId,
                        label = d.label
                    )
                )
            }
            consecutiveAiFailures = 0
            pendingAiResult.set(
                PendingAiResult(
                    detections = detections,
                    frameElapsedMs = frameElapsedMs,
                    frameAspect = frameAspect,
                    inferenceMs = result.inferenceMs,
                    decodeMs = result.decodeMs,
                    prepMs = prepMs,
                    rawDetectionCount = detections.size
                )
            )
        } catch (error: Throwable) {
            aiErrors++
            consecutiveAiFailures++
            Log.w(AI_TAG, "inference failed: ${error.message}", error)
            if (consecutiveAiFailures >= 3) {
                aiStatus = AiStatus.UNAVAILABLE
                aiError = error.localizedMessage ?: error.javaClass.simpleName
                Log.e(AI_TAG, "status=UNAVAILABLE after repeated inference failures")
            }
        } finally {
            aiBusy.set(false)
        }
    }

    private fun formatTrackSnapshot(result: TrackingFrameResult, nowMs: Long): String {
        val builder = StringBuilder(200)
        builder.append("t=").append(nowMs)
        builder.append(" selected=").append(result.selectedTrackId ?: -1L)
        builder.append(" targets=").append(result.confirmedTargetCount)
        builder.append(" tracks=[")
        for (i in result.tracks.indices) {
            val t = result.tracks[i]
            if (i > 0) builder.append(' ')
            builder.append(
                String.format(
                    Locale.US,
                    "id=%d:%s:%s:hits=%d:miss=%d:cx=%.3f:cy=%.3f:vx=%.2f:vy=%.2f:conf=%.2f:classStable=%s:agree=%.2f:raw=%s:rawConf=%.2f:stale=%s:ageMs=%d:dir=%s",
                    t.id,
                    t.status.name,
                    t.label ?: "-",
                    t.observationCount,
                    t.missedObservations,
                    t.centerX,
                    t.centerY,
                    t.velocityX,
                    t.velocityY,
                    t.confidence,
                    t.classStable,
                    t.classAgreement,
                    t.rawLabel ?: "-",
                    t.rawConfidence,
                    t.cameraStale,
                    t.ageMs,
                    t.directionDegrees?.let { String.format(Locale.US, "%.0f", it) } ?: "-"
                )
            )
        }
        builder.append(']')
        return builder.toString()
    }

    private companion object {
        const val TAG = "MINOS_MOTION"
        const val METRICS_TAG = "MINOS_METRICS"
        const val TRACK_TAG = "MINOS_TRACK"
        const val AI_TAG = "MINOS_AI"
        const val LOCK_FRAME_FRESH_MS = 800L
        const val FIELD_SAMPLE_INTERVAL_MS = 1000L
        const val MODEL_ASSET = "yolov8n.onnx"
        const val AI_INPUT_SIZE = 640
    }
}
