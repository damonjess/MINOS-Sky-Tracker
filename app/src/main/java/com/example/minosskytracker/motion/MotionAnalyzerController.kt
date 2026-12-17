package com.example.minosskytracker.motion

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Owns the dedicated background executor and connects CameraX ImageAnalysis frames
 * to the motion detection engine. The UI observes [uiState].
 */
class MotionAnalyzerController {

    private val engine = MotionDetectionEngine()
    private val converter = CameraFrameConverter(160)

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
    private var minIntervalMs = 80L
    private var avgProcessMs = 0f
    private var processedFrames = 0L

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

    fun onCameraActive() {
        _uiState.update {
            it.copy(cameraActive = true, cameraError = null)
        }
        Log.i(TAG, "Camera session active")
    }

    fun onCameraStopped() {
        _uiState.update {
            it.copy(
                cameraActive = false,
                detections = emptyList(),
                fps = 0f,
                hasFrame = false,
                lastFrameElapsedMs = 0L
            )
        }
        Log.i(TAG, "Camera session stopped")
    }

    fun onCameraError(message: String) {
        _uiState.update {
            it.copy(
                cameraActive = false,
                cameraError = message,
                detections = emptyList(),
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

        // After a pause or long gap, do not compare across scenes.
        if (lastProcessedElapsedMs != 0L && now - lastProcessedElapsedMs > 1200L) {
            engine.resetPrevious()
            fpsTimestamps.clear()
        }
        lastProcessedElapsedMs = now

        val result = try {
            engine.analyze(gray, timestampMs, _sensitivity.value)
        } catch (error: Exception) {
            Log.w(TAG, "Analysis failed", error)
            return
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
                    "fps=%.1f avgMs=%.1f intervalMs=%d detections=%d motionPct=%.2f stab=%.2f rel=%s excessive=%s lowConf=%s threshold=%d noise=%d shift=(%.3f,%.3f) pssKb=%d frames=%d",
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
                    pssKb,
                    processedFrames
                )
            )
        }

        _uiState.update { state ->
            state.copy(
                detections = result.detections,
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
                frameAspect = gray.width.toFloat() / gray.height.toFloat(),
                analyzedFrames = processedFrames,
                appliedShiftX = result.appliedShiftX,
                appliedShiftY = result.appliedShiftY
            )
        }
    }

    private companion object {
        const val TAG = "MINOS_MOTION"
        const val METRICS_TAG = "MINOS_METRICS"
    }
}
