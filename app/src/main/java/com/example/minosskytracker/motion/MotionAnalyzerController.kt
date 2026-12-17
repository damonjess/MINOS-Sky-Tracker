package com.example.minosskytracker.motion

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.example.minosskytracker.tracking.ObjectTrackingEngine
import com.example.minosskytracker.tracking.TargetLockOutcome
import com.example.minosskytracker.tracking.TrackingFrameResult
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Owns the dedicated background executor and connects CameraX ImageAnalysis frames
 * to the Phase 2A motion detection engine and the Phase 2B persistent tracker.
 * The UI observes [uiState].
 */
class MotionAnalyzerController {

    private val engine = MotionDetectionEngine()
    private val converter = CameraFrameConverter(160)
    private val trackingEngine = ObjectTrackingEngine(
        log = { message -> Log.d(TRACK_TAG, message) }
    )

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "minos-motion").apply { isDaemon = true }
    }

    private val _uiState = MutableStateFlow(MotionUiState())
    val uiState: StateFlow<MotionUiState> = _uiState

    private val _sensitivity = MutableStateFlow(MotionSensitivity.MEDIUM)
    val sensitivity: StateFlow<MotionSensitivity> = _sensitivity

    private val fpsTimestamps = ArrayDeque<Long>()
    private var lastAnalyzedElapsedMs = 0L
    private var lastProcessedElapsedMs = 0L
    private var lastLogElapsedMs = 0L
    private var lastTrackLogElapsedMs = 0L
    private var minIntervalMs = 80L
    private var avgProcessMs = 0f
    private var processedFrames = 0L

    @Volatile
    private var lockLostLatch: Long? = null

    @Volatile
    private var closed = false

    private val analyzer = object : ImageAnalysis.Analyzer {
        override fun analyze(image: ImageProxy) {
            processImage(image)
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

    /**
     * CAPTURE TARGET / RELEASE TARGET action. Called on the UI thread.
     * Locks the nearest confirmed track to the reticle, releases an active lock, or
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
        Log.i(TAG, "Camera session active")
    }

    fun onCameraStopped() {
        trackingEngine.reset()
        lockLostLatch = null
        _uiState.update {
            it.copy(
                cameraActive = false,
                detections = emptyList(),
                tracks = emptyList(),
                confirmedTargetCount = 0,
                selectedTrackId = null,
                lockLostTrackId = null,
                fps = 0f,
                hasFrame = false,
                lastFrameElapsedMs = 0L
            )
        }
        Log.i(TAG, "Camera session stopped")
    }

    fun onCameraError(message: String) {
        trackingEngine.reset()
        lockLostLatch = null
        _uiState.update {
            it.copy(
                cameraActive = false,
                cameraError = message,
                detections = emptyList(),
                tracks = emptyList(),
                confirmedTargetCount = 0,
                selectedTrackId = null,
                lockLostTrackId = null,
                fps = 0f,
                hasFrame = false,
                lowConfidence = true
            )
        }
        Log.w(TAG, "Camera error: $message")
    }

    fun shutdown() {
        closed = true
        executor.shutdown()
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
        image.close()
        if (gray == null) return

        // After a pause or long gap, do not compare across scenes or coast old tracks.
        if (lastProcessedElapsedMs != 0L && now - lastProcessedElapsedMs > 1200L) {
            engine.resetPrevious()
            fpsTimestamps.clear()
            val released = trackingEngine.reset()
            if (released != null) lockLostLatch = released
        }
        lastProcessedElapsedMs = now

        val result = try {
            engine.analyze(gray, timestampMs, _sensitivity.value)
        } catch (error: Exception) {
            Log.w(TAG, "Analysis failed", error)
            return
        }

        val frameAspect = gray.width.toFloat() / gray.height.toFloat()
        val tracking = try {
            trackingEngine.update(result.detections, now, frameAspect)
        } catch (error: Exception) {
            Log.w(TAG, "Tracking update failed", error)
            TrackingFrameResult()
        }
        if (tracking.lockLostTrackId != null) {
            lockLostLatch = tracking.lockLostTrackId
        }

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

        // Adapt the analysis rate to keep processing time well below the interval.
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
            Log.d(
                METRICS_TAG,
                String.format(
                    Locale.US,
                    "fps=%.1f avgMs=%.1f intervalMs=%d detections=%d motionPct=%.2f stab=%.2f rel=%s excessive=%s lowConf=%s threshold=%d noise=%d shift=(%.3f,%.3f) activeTracks=%d targets=%d tentative=%d coasting=%d lost=%d selectedId=%d pssKb=%d frames=%d",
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
                    tracking.tracks.size,
                    tracking.confirmedTargetCount,
                    tracking.tentativeCount,
                    tracking.coastingCount,
                    tracking.lostCount,
                    tracking.selectedTrackId ?: -1L,
                    pssKb,
                    processedFrames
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
                appliedShiftY = result.appliedShiftY
            )
        }
    }

    private fun formatTrackSnapshot(result: TrackingFrameResult, nowMs: Long): String {
        val builder = StringBuilder(160)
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
                    "id=%d:%s:hits=%d:miss=%d:cx=%.3f:cy=%.3f:vx=%.2f:vy=%.2f:conf=%.2f",
                    t.id,
                    t.status.name,
                    t.observationCount,
                    t.missedObservations,
                    t.centerX,
                    t.centerY,
                    t.velocityX,
                    t.velocityY,
                    t.confidence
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
        const val LOCK_FRAME_FRESH_MS = 800L
    }
}
