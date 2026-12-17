package com.example.minosskytracker.camera

import android.content.Context
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import androidx.camera.core.ZoomState
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Actual zoom state reported by the bound camera. */
data class CameraZoomState(
    val supported: Boolean = false,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val currentZoom: Float = 1f,
    val linearZoom: Float = 0f
)

const val ZOOM_STEP_FACTOR = 1.25f
private const val ZOOM_LIMIT_EPSILON = 1e-3f

fun nextZoomIn(current: Float, min: Float, max: Float): Float =
    (current * ZOOM_STEP_FACTOR).coerceIn(min, max)

fun nextZoomOut(current: Float, min: Float, max: Float): Float =
    (current / ZOOM_STEP_FACTOR).coerceIn(min, max)

fun resetZoomRatio(min: Float, max: Float): Float = 1f.coerceIn(min, max)

/** True when the camera reports a supported range and zoom can still increase. */
fun canZoomIn(current: Float, min: Float, max: Float): Boolean =
    max > min + ZOOM_LIMIT_EPSILON && current < max - ZOOM_LIMIT_EPSILON

/** True when the camera reports a supported range and zoom can still decrease. */
fun canZoomOut(current: Float, min: Float, max: Float): Boolean =
    max > min + ZOOM_LIMIT_EPSILON && current > min + ZOOM_LIMIT_EPSILON

/** Format an actual camera zoom ratio with enough digits to show the applied value. */
fun formatZoomRatio(ratio: Float): String {
    val rounded = (ratio * 100f).roundToInt() / 100f
    val tenths = rounded * 10f
    val text = if (abs(tenths - tenths.roundToInt()) < 0.01f) {
        String.format(Locale.US, "%.1f", rounded)
    } else {
        String.format(Locale.US, "%.2f", rounded)
    }
    return "${text}x"
}

/**
 * Connects the UI to the bound camera's real zoom control.
 * The displayed state comes only from CameraX's ZoomState, so the UI never shows a
 * requested value that the camera did not apply.
 */
class CameraZoomController(context: Context) {
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val _state = MutableStateFlow(CameraZoomState())
    val state: StateFlow<CameraZoomState> = _state

    private var cameraControl: CameraControl? = null
    private var zoomLiveData: LiveData<ZoomState>? = null
    private var observer: Observer<ZoomState>? = null

    fun attach(camera: Camera, lifecycleOwner: LifecycleOwner) {
        detach()
        cameraControl = camera.cameraControl
        val liveData = camera.cameraInfo.zoomState
        val newObserver = Observer<ZoomState> { zoom ->
            val newState = CameraZoomState(
                supported = zoom.maxZoomRatio > zoom.minZoomRatio + 1e-4f,
                minZoom = zoom.minZoomRatio,
                maxZoom = zoom.maxZoomRatio,
                currentZoom = zoom.zoomRatio,
                linearZoom = zoom.linearZoom
            )
            if (newState != _state.value) {
                _state.value = newState
                Log.d(
                    TAG,
                    String.format(
                        Locale.US,
                        "state supported=%s ratio=%.3f min=%.3f max=%.3f linear=%.3f",
                        newState.supported,
                        newState.currentZoom,
                        newState.minZoom,
                        newState.maxZoom,
                        newState.linearZoom
                    )
                )
            }
        }
        zoomLiveData = liveData
        observer = newObserver
        liveData.observe(lifecycleOwner, newObserver)
    }

    fun detach() {
        val liveData = zoomLiveData
        val currentObserver = observer
        if (liveData != null && currentObserver != null) {
            try {
                liveData.removeObserver(currentObserver)
            } catch (error: Exception) {
                Log.w(TAG, "Failed to remove zoom observer", error)
            }
        }
        zoomLiveData = null
        observer = null
        cameraControl = null
        _state.value = CameraZoomState()
    }

    fun zoomIn() {
        val s = _state.value
        if (!s.supported) return
        setZoomRatio(nextZoomIn(s.currentZoom, s.minZoom, s.maxZoom))
    }

    fun zoomOut() {
        val s = _state.value
        if (!s.supported) return
        setZoomRatio(nextZoomOut(s.currentZoom, s.minZoom, s.maxZoom))
    }

    fun resetZoom() {
        val s = _state.value
        if (!s.supported) return
        setZoomRatio(resetZoomRatio(s.minZoom, s.maxZoom))
    }

    fun setZoomRatio(ratio: Float) {
        val control = cameraControl ?: return
        val s = _state.value
        if (!s.supported) return
        val clamped = ratio.coerceIn(s.minZoom, s.maxZoom)
        try {
            Log.d(TAG, String.format(Locale.US, "request ratio=%.3f", clamped))
            val future = control.setZoomRatio(clamped)
            future.addListener(
                {
                    try {
                        future.get()
                        Log.d(TAG, String.format(Locale.US, "applied request=%.3f", clamped))
                    } catch (error: Exception) {
                        if (error.cause is CameraControl.OperationCanceledException) {
                            Log.d(TAG, String.format(Locale.US, "request %.3f superseded", clamped))
                        } else {
                            Log.w(TAG, "setZoomRatio failed", error)
                        }
                    }
                },
                mainExecutor
            )
        } catch (error: Exception) {
            Log.w(TAG, "setZoomRatio rejected", error)
        }
    }

    /** Set the camera's linear zoom (0..1) from the compact slider. */
    fun setLinearZoom(linearZoom: Float) {
        val control = cameraControl ?: return
        val s = _state.value
        if (!s.supported) return
        val clamped = linearZoom.coerceIn(0f, 1f)
        try {
            Log.d(TAG, String.format(Locale.US, "request linear=%.3f", clamped))
            val future = control.setLinearZoom(clamped)
            future.addListener(
                {
                    try {
                        future.get()
                        Log.d(TAG, String.format(Locale.US, "applied linear=%.3f", clamped))
                    } catch (error: Exception) {
                        if (error.cause is CameraControl.OperationCanceledException) {
                            Log.d(TAG, String.format(Locale.US, "request linear=%.3f superseded", clamped))
                        } else {
                            Log.w(TAG, "setLinearZoom failed", error)
                        }
                    }
                },
                mainExecutor
            )
        } catch (error: Exception) {
            Log.w(TAG, "setLinearZoom rejected", error)
        }
    }

    companion object {
        private const val TAG = "MINOS_ZOOM"
    }
}
