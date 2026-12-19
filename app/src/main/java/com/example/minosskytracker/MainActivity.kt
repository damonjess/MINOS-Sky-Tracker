package com.example.minosskytracker

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.minosskytracker.ai.AiStatus
import com.example.minosskytracker.camera.CameraZoomController
import com.example.minosskytracker.camera.CameraZoomState
import com.example.minosskytracker.camera.canZoomIn
import com.example.minosskytracker.camera.canZoomOut
import com.example.minosskytracker.camera.formatZoomRatio
import com.example.minosskytracker.motion.MotionAnalyzerController
import com.example.minosskytracker.motion.MotionDetection
import com.example.minosskytracker.motion.MotionSensitivity
import com.example.minosskytracker.sky.ObservationMode
import com.example.minosskytracker.sky.SkyObservationTelemetry
import com.example.minosskytracker.sky.SkyTelemetry
import com.example.minosskytracker.tracking.TargetLockOutcome
import com.example.minosskytracker.tracking.TrackedObject
import com.example.minosskytracker.ui.PreviewMapping
import com.example.minosskytracker.ui.RETICLE_RADIUS_FRACTION
import com.example.minosskytracker.ui.TrackOverlayStyle
import com.example.minosskytracker.ui.computeReticleRadiusNorm
import com.example.minosskytracker.ui.cropPreviewMapping
import com.example.minosskytracker.ui.formatTrackOverlayLabel
import com.example.minosskytracker.ui.overlayStyle
import com.example.minosskytracker.ui.planCameraOverlays
import com.example.minosskytracker.ui.theme.MINOSSkyTrackerTheme
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val Background = Color(0xFF050B09)
private val Panel = Color(0xFF0B1511)
private val BorderGreen = Color(0xFF244B37)
private val MinosGreen = Color(0xFF67FF9A)
private val MutedGreen = Color(0xFF82A990)
private val WarningAmber = Color(0xFFFFC66D)
private val HighlightGreen = Color(0xFFC7FFDB)
private val DiagnosticCyan = Color(0xFF7FB6C9)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            MINOSSkyTrackerTheme {
                MinosHomeScreen()
            }
        }
    }
}

@Composable
fun MinosHomeScreen() {
    val context = LocalContext.current
    val controller = remember { MotionAnalyzerController(context.applicationContext) }
    val zoomController = remember { CameraZoomController(context.applicationContext) }

    DisposableEffect(Unit) {
        onDispose {
            controller.shutdown()
            zoomController.detach()
        }
    }

    val motion by controller.uiState.collectAsStateWithLifecycle()
    val sensitivity by controller.sensitivity.collectAsStateWithLifecycle()
    val zoom by zoomController.state.collectAsStateWithLifecycle()
    val textMeasurer = rememberTextMeasurer()

    var cameraPanelSize by remember { mutableStateOf(IntSize.Zero) }
    val previewAspect = motion.frameAspect.coerceIn(0.2f, 5f)
    val reticleRadiusNorm = remember(cameraPanelSize, previewAspect) {
        computeReticleRadiusNorm(cameraPanelSize.width, cameraPanelSize.height, previewAspect)
    }

    var systemMessage by remember {
        mutableStateOf<String?>(null)
    }
    // Phase 2A raw motion boxes are diagnostic only and hidden by default.
    var showMotionDiagnostics by remember {
        mutableStateOf(false)
    }
    // Phase 2E local field-test CSV logging is ON by default.
    var fieldLogEnabled by remember {
        mutableStateOf(true)
    }
    var nowElapsed by remember {
        mutableLongStateOf(SystemClock.elapsedRealtime())
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            nowElapsed = SystemClock.elapsedRealtime()
            delay(500L)
        }
    }

    LaunchedEffect(systemMessage) {
        if (systemMessage != null) {
            delay(3500L)
            systemMessage = null
        }
    }

    LaunchedEffect(zoom.currentZoom, zoom.supported) {
        controller.setCameraZoom(if (zoom.supported) zoom.currentZoom else 1f)
    }

    LaunchedEffect(motion.lockLostTrackId) {
        val lostId = motion.lockLostTrackId
        if (lostId != null) {
            systemMessage = "TARGET LOCK LOST  •  TRACK ${formatTrackId(lostId)}"
        }
    }

    val framesFresh = motion.hasFrame &&
        motion.lastFrameElapsedMs > 0L &&
        nowElapsed - motion.lastFrameElapsedMs < 1500L
    val cameraActive = motion.cameraActive && motion.cameraError == null
    val cameraErrorText = motion.cameraError

    val baseStatus = when {
        cameraErrorText != null ->
            "CAMERA ERROR  •  ${cameraErrorText.uppercase(Locale.US)}"

        cameraActive && framesFresh -> buildString {
            append("CAMERA ACTIVE  •  ANALYSING")
            if (motion.lowConfidence) append("  •  LOW CONFIDENCE")
        }

        cameraActive -> "CAMERA ACTIVE  •  STARTING ANALYSIS"
        else -> "SYSTEM READY  •  CAMERA NOT CONNECTED"
    }
    val statusText = systemMessage ?: baseStatus
    val statusColor = when {
        systemMessage != null -> WarningAmber
        motion.cameraError != null -> WarningAmber
        cameraActive && (!framesFresh || motion.lowConfidence) -> WarningAmber
        cameraActive -> MinosGreen
        else -> WarningAmber
    }
    val showLowConfidence = cameraActive && framesFresh && motion.lowConfidence
    val overlayPlan = planCameraOverlays(
        tracks = motion.tracks,
        unclassifiedMotion = motion.unclassifiedMotion,
        showMotionDiagnostics = showMotionDiagnostics
    )
    val visibleTracks = if (framesFresh) overlayPlan.aiTracks else emptyList()
    val unclassifiedMotion = if (framesFresh) motion.unclassifiedMotion else emptyList()
    val diagnosticMotion = if (framesFresh) overlayPlan.diagnosticMotion else emptyList()
    // TARGETS counts only the persistent AI tracks drawn on the preview and radar.
    val targetCount = visibleTracks.size
    val selectedTrackId = motion.selectedTrackId
    val trackingLocked = selectedTrackId != null
    val displayFps = if (framesFresh) motion.fps else 0f
    val displayMotion = if (framesFresh) motion.motionLevelPercent else 0f
    val aiStatus = motion.aiStatus
    val aiStatusLabel = when (aiStatus) {
        AiStatus.ACTIVE -> "ACTIVE"
        AiStatus.LOADING -> "LOADING"
        AiStatus.UNAVAILABLE -> "UNAVAILABLE"
    }
    val aiStatusColor = when (aiStatus) {
        AiStatus.ACTIVE -> MinosGreen
        AiStatus.LOADING, AiStatus.UNAVAILABLE -> WarningAmber
    }
    val zoomText = if (zoom.supported) formatZoomRatio(zoom.currentZoom) else "N/A"
    val observationMode = motion.observationMode
    val skyMode = observationMode == ObservationMode.SKY
    val skyTelemetry = SkyObservationTelemetry.summarize(
        mode = observationMode,
        tracks = motion.tracks,
        unclassifiedMotion = motion.unclassifiedMotion,
        selectedTrackId = selectedTrackId,
        nowMs = nowElapsed,
        framesFresh = framesFresh
    )
    val selectedTrackIdText = selectedTrackId?.let { formatTrackId(it) } ?: "--"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {

        // HEADER
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "MINOS",
                    color = MinosGreen,
                    fontSize = 29.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 4.sp
                )
                Text(
                    text = "SIGINT  /  SKY OBSERVATION",
                    color = MutedGreen,
                    fontSize = 10.sp,
                    letterSpacing = 2.sp
                )
            }

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "SYSTEM 01",
                    color = MinosGreen,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "BUILD 0.1",
                    color = MutedGreen,
                    fontSize = 10.sp
                )
            }
        }

        // STATUS BAR
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF10251A))
                .border(1.dp, BorderGreen, RoundedCornerShape(6.dp))
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(RoundedCornerShape(50))
                    .background(statusColor)
            )

            Spacer(modifier = Modifier.width(9.dp))

            Text(
                text = statusText,
                color = MutedGreen,
                fontSize = 10.sp,
                letterSpacing = 0.6.sp
            )
        }

        // CAMERA SECTION
        SectionTitle("01  /  OPTICAL SENSOR", "LIVE FEED")

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(265.dp)
                .onSizeChanged { cameraPanelSize = it }
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF08120E))
                .border(1.dp, BorderGreen, RoundedCornerShape(10.dp))
        ) {
            CameraPermissionPreview(
                controller = controller,
                zoomController = zoomController,
                modifier = Modifier.fillMaxSize()
            )

            PreviewOverlayLayer(
                framesFresh = framesFresh,
                tracks = visibleTracks,
                diagnosticMotion = diagnosticMotion,
                selectedTrackId = selectedTrackId,
                frameAspect = motion.frameAspect,
                modifier = Modifier.fillMaxSize()
            )

            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
            ) {
                Text(
                    text = when {
                        skyMode && cameraActive -> "SKY MODE ACTIVE"
                        skyMode -> "SKY MODE  /  NO SIGNAL"
                        cameraActive -> "CAMERA  /  ACTIVE"
                        else -> "CAMERA  /  NO SIGNAL"
                    },
                    color = if (cameraActive) MinosGreen else WarningAmber,
                    fontSize = 10.sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "AI  /  $aiStatusLabel",
                    color = aiStatusColor,
                    fontSize = 9.sp
                )
            }

            if (showLowConfidence) {
                Text(
                    text = "LOW CONFIDENCE",
                    color = WarningAmber,
                    fontSize = 9.sp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp)
                )
            }

            Text(
                text = "RETICLE  /  CENTRE LOCK",
                color = MutedGreen,
                fontSize = 9.sp,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(12.dp)
            )

            Text(
                text = "ZOOM  $zoomText",
                color = MutedGreen,
                fontSize = 9.sp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
            )
        }

        // TARGET ACTION (directly below the live camera viewer)
        TargetActionButton(
            selectedTrackId = selectedTrackId,
            onClick = {
                when (val outcome = controller.captureOrReleaseTarget(reticleRadiusNorm)) {
                    is TargetLockOutcome.Locked ->
                        systemMessage = "TARGET LOCKED  •  TRACK ${formatTrackId(outcome.trackId)}"

                    is TargetLockOutcome.Released ->
                        systemMessage = "TARGET LOCK RELEASED  •  TRACK ${formatTrackId(outcome.trackId)}"

                    TargetLockOutcome.NoTarget ->
                        systemMessage = "NO CONFIRMED TARGET NEAR RETICLE"
                }
            }
        )

        // CAMERA ZOOM CONTROLS (directly below the target action)
        CameraZoomControls(
            zoom = zoom,
            onZoomOut = { zoomController.zoomOut() },
            onZoomIn = { zoomController.zoomIn() },
            onReset = { zoomController.resetZoom() },
            onLinearZoomChange = { zoomController.setLinearZoom(it) }
        )

        // RADAR SECTION
        SectionTitle("02  /  MOTION TRACKING", "CAMERA VIEW")

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Panel)
                .border(1.dp, BorderGreen, RoundedCornerShape(10.dp))
                .padding(12.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {

                val centre = Offset(
                    size.width / 2f,
                    size.height / 2f
                )

                val radius = size.minDimension * 0.43f

                // Radar rings
                for (fraction in listOf(0.25f, 0.5f, 0.75f, 1f)) {
                    drawCircle(
                        color = MinosGreen.copy(alpha = 0.22f),
                        radius = radius * fraction,
                        center = centre,
                        style = Stroke(width = 1.dp.toPx())
                    )
                }

                // Radar crosshairs
                drawLine(
                    color = BorderGreen,
                    start = Offset(centre.x - radius, centre.y),
                    end = Offset(centre.x + radius, centre.y)
                )

                drawLine(
                    color = BorderGreen,
                    start = Offset(centre.x, centre.y - radius),
                    end = Offset(centre.x, centre.y + radius)
                )

                // Persistent tracked objects only, same IDs as the camera boxes.
                for (track in visibleTracks) {
                    if (track.id != selectedTrackId) {
                        drawRadarTrack(track, false, centre, radius, textMeasurer)
                    }
                }
                for (track in visibleTracks) {
                    if (track.id == selectedTrackId) {
                        drawRadarTrack(track, true, centre, radius, textMeasurer)
                    }
                }

                drawCircle(
                    color = MinosGreen,
                    radius = 3.dp.toPx(),
                    center = centre
                )
            }

            Text(
                text = "CAMERA-RELATIVE  •  NOT RADAR",
                color = MutedGreen,
                fontSize = 9.sp,
                modifier = Modifier.align(Alignment.TopStart)
            )

            if (showLowConfidence) {
                Text(
                    text = "LOW CONFIDENCE",
                    color = WarningAmber,
                    fontSize = 8.sp,
                    modifier = Modifier.align(Alignment.TopEnd)
                )
            }

            if (showMotionDiagnostics && unclassifiedMotion.isNotEmpty()) {
                Text(
                    text = String.format(Locale.US, "UNCLASSIFIED MOTION  %02d", unclassifiedMotion.size),
                    color = DiagnosticCyan,
                    fontSize = 8.sp,
                    modifier = Modifier.align(Alignment.BottomStart)
                )
            }

            Text(
                text = String.format(Locale.US, "%02d TARGETS", targetCount),
                color = MinosGreen,
                fontSize = 9.sp,
                modifier = Modifier.align(Alignment.BottomEnd)
            )
        }

        // TRACKING METRICS
        SectionTitle("03  /  SYSTEM TELEMETRY", "METRICS")

        if (skyMode) {
            SkyObservationPanel(
                telemetry = skyTelemetry,
                aiFps = if (aiStatus == AiStatus.ACTIVE) motion.aiFps else 0f,
                zoomText = zoomText,
                selectedTrackIdText = selectedTrackIdText
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatTile(
                modifier = Modifier.weight(1f),
                label = "TARGETS",
                value = String.format(Locale.US, "%02d", targetCount)
            )

            StatTile(
                modifier = Modifier.weight(1f),
                label = "TRACKING",
                value = if (trackingLocked) "LOCKED" else "OFF",
                subValue = selectedTrackId?.let { "ID ${formatTrackId(it)}" }
            )

            StatTile(
                modifier = Modifier.weight(1f),
                label = "ZOOM",
                value = zoomText
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatTile(
                modifier = Modifier.weight(1f),
                label = "FPS",
                value = String.format(Locale.US, "%.1f", displayFps)
            )

            StatTile(
                modifier = Modifier.weight(1f),
                label = "AI",
                value = aiStatusLabel,
                valueFontSize = 12.sp,
                subValue = if (aiStatus == AiStatus.ACTIVE) {
                    String.format(Locale.US, "%.0f ms  •  %.1f Hz", motion.aiInferenceMs, motion.aiFps)
                } else {
                    null
                }
            )

            StatTile(
                modifier = Modifier.weight(1f),
                label = "MOTION",
                value = String.format(Locale.US, "%.1f%%", displayMotion),
                subValue = if (showMotionDiagnostics && unclassifiedMotion.isNotEmpty()) {
                    String.format(Locale.US, "UNCLASS %02d", unclassifiedMotion.size)
                } else {
                    null
                }
            )
        }

        // CONTROLS
        SectionTitle("04  /  OPERATIONS", "CONTROLS")

        Text(
            text = "OBSERVATION MODE",
            color = MutedGreen,
            fontSize = 9.sp,
            letterSpacing = 1.sp
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (mode in ObservationMode.entries) {
                SensitivityButton(
                    modifier = Modifier.weight(1f),
                    label = mode.label,
                    selected = observationMode == mode
                ) {
                    controller.setObservationMode(mode)
                }
            }
        }

        Text(
            text = if (skyMode) {
                "SKY  •  AIRPLANE + BIRD PRIORITY  •  UNKNOWN MOVING SEPARATE"
            } else {
                "GENERAL  •  EXISTING OBJECT DETECTION"
            },
            color = MutedGreen,
            fontSize = 8.sp
        )

        ControlButton(
            modifier = Modifier.fillMaxWidth(),
            label = "CALIBRATE",
            primary = false
        ) {
            systemMessage = "CALIBRATION NOT YET IMPLEMENTED"
        }

        ControlButton(
            modifier = Modifier.fillMaxWidth(),
            label = if (showMotionDiagnostics) {
                "MOTION DIAGNOSTICS  •  ON"
            } else {
                "MOTION DIAGNOSTICS  •  OFF"
            },
            primary = false
        ) {
            showMotionDiagnostics = !showMotionDiagnostics
        }

        Text(
            text = "PHASE 2A MOTION BOXES  •  DIAGNOSTIC ONLY",
            color = MutedGreen,
            fontSize = 8.sp
        )

        Text(
            text = "FIELD TEST LOGGING",
            color = MutedGreen,
            fontSize = 9.sp,
            letterSpacing = 1.sp
        )

        ControlButton(
            modifier = Modifier.fillMaxWidth(),
            label = if (fieldLogEnabled) "FIELD LOG  •  ON" else "FIELD LOG  •  OFF",
            primary = false
        ) {
            fieldLogEnabled = !fieldLogEnabled
            controller.setFieldLogEnabled(fieldLogEnabled)
            systemMessage = if (fieldLogEnabled) {
                "FIELD LOG ENABLED  •  LOCAL CSV"
            } else {
                "FIELD LOG DISABLED"
            }
        }

        ControlButton(
            modifier = Modifier.fillMaxWidth(),
            label = "EXPORT FIELD REPORT",
            primary = false
        ) {
            val report = controller.exportFieldReport()
            if (report == null) {
                systemMessage = "NO FIELD LOG DATA TO EXPORT"
            } else {
                try {
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        report
                    )
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/csv"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, "MINOS field-test report")
                        clipData = ClipData.newUri(context.contentResolver, "field report", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(
                        Intent.createChooser(share, "Export MINOS field-test report")
                    )
                    systemMessage = "FIELD REPORT  •  ${report.name}"
                } catch (error: Exception) {
                    systemMessage = "EXPORT FAILED  •  ${error.javaClass.simpleName}"
                }
            }
        }

        Text(
            text = "LOCAL CSV TEXT ONLY  •  NO VIDEO  •  NO UPLOAD",
            color = MutedGreen,
            fontSize = 8.sp
        )

        Text(
            text = "MOTION SENSITIVITY",
            color = MutedGreen,
            fontSize = 9.sp,
            letterSpacing = 1.sp
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (level in MotionSensitivity.entries) {
                SensitivityButton(
                    modifier = Modifier.weight(1f),
                    label = level.label,
                    selected = sensitivity == level
                ) {
                    controller.setSensitivity(level)
                }
            }
        }

        Text(
            text = when (sensitivity) {
                MotionSensitivity.LOW -> "SUPPRESSES MINOR MOTION AND NOISE"
                MotionSensitivity.MEDIUM -> "BALANCED DETECTION"
                MotionSensitivity.HIGH -> "DETECTS SMALL MOTION  •  MORE FALSE POSITIVES"
            },
            color = MutedGreen,
            fontSize = 8.sp
        )

        val aiErrorText = motion.aiError
        if (aiStatus == AiStatus.UNAVAILABLE && !aiErrorText.isNullOrBlank()) {
            Text(
                text = "AI ERROR  •  ${aiErrorText.uppercase(Locale.US)}",
                color = WarningAmber,
                fontSize = 8.sp
            )
        }

        Text(
            text = "MINOS  •  LOCAL OPTICAL PROCESSING  •  BUILD 0.1",
            color = MutedGreen,
            fontSize = 9.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
        )
    }
}

private fun formatTrackId(id: Long): String = String.format(Locale.US, "%02d", id)

@Composable
private fun SkyObservationPanel(
    telemetry: SkyTelemetry,
    aiFps: Float,
    zoomText: String,
    selectedTrackIdText: String
) {
    val selectedColor = when {
        telemetry.selectedPredicted -> WarningAmber
        telemetry.selectedObserved -> HighlightGreen
        else -> MutedGreen
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Panel)
            .border(1.dp, BorderGreen, RoundedCornerShape(8.dp))
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "SKY MODE ACTIVE",
                color = MinosGreen,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = String.format(Locale.US, "PRED %02d", telemetry.predictedTargets),
                color = if (telemetry.predictedTargets > 0) WarningAmber else MutedGreen,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SkyMetricTile(
                modifier = Modifier.weight(1f),
                label = "CONFIRMED",
                value = String.format(Locale.US, "%02d", telemetry.confirmedTargets)
            )
            SkyMetricTile(
                modifier = Modifier.weight(1f),
                label = "AIRPLANE",
                value = String.format(Locale.US, "%02d", telemetry.airplaneCount)
            )
            SkyMetricTile(
                modifier = Modifier.weight(1f),
                label = "BIRD",
                value = String.format(Locale.US, "%02d", telemetry.birdCount)
            )
            SkyMetricTile(
                modifier = Modifier.weight(1f),
                label = "UNKNOWN MOVING",
                value = String.format(Locale.US, "%02d", telemetry.unknownMovingCount)
            )
        }

        if (telemetry.otherConfirmedCount > 0) {
            Text(
                text = String.format(
                    Locale.US,
                    "OTHER CONFIRMED  %02d  •  OTHER CLASS",
                    telemetry.otherConfirmedCount
                ),
                color = MutedGreen,
                fontSize = 8.sp
            )
        }

        Text(
            text = String.format(
                Locale.US,
                "AI INFERENCE FPS  %.1f  •  CAMERA ZOOM  %s",
                aiFps,
                zoomText
            ),
            color = MutedGreen,
            fontSize = 8.sp
        )

        Text(
            text = "SELECTED TARGET ID  $selectedTrackIdText  •  TRACKING STATUS  ${telemetry.selectedStatus}",
            color = selectedColor,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold
        )

        if (telemetry.selectedTrackId != null) {
            val label = telemetry.selectedLabel ?: "UNKNOWN"
            val stability = if (telemetry.selectedClassStable) "STABLE" else "UNSTABLE"
            val direction = SkyObservationTelemetry.formatDirection(
                telemetry.selectedDirectionDegrees
            )
            val duration = SkyObservationTelemetry.formatSeconds(telemetry.selectedDurationMs)
            val age = SkyObservationTelemetry.formatSeconds(
                telemetry.selectedLastObservedAgeMs
            )
            Text(
                text = String.format(
                    Locale.US,
                    "T%s  %s  %d%%  CLASS %s  DIR %s  DUR %s  LAST OBS %s AGO",
                    formatTrackId(telemetry.selectedTrackId),
                    label,
                    (telemetry.selectedConfidence * 100f).roundToInt(),
                    stability,
                    direction,
                    duration,
                    age
                ),
                color = selectedColor,
                fontSize = 8.sp
            )
            Text(
                text = when {
                    telemetry.selectedPredicted ->
                        "PREDICTED POSITION  •  NOT A FRESH DETECTION"
                    telemetry.selectedObserved ->
                        "OBSERVED POSITION  •  CONFIRMED TRACK"
                    else -> telemetry.selectedStatus
                },
                color = selectedColor,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold
            )
        } else {
            Text(
                text = "NO TARGET SELECTED  •  TRACKING IDLE",
                color = MutedGreen,
                fontSize = 8.sp
            )
        }

        Text(
            text = String.format(
                Locale.US,
                "UNKNOWN MOTION-ONLY  %02d  •  RECORDED SEPARATELY",
                telemetry.unclassifiedMotionCount
            ),
            color = DiagnosticCyan,
            fontSize = 8.sp
        )
    }
}

@Composable
private fun SkyMetricTile(
    modifier: Modifier = Modifier,
    label: String,
    value: String
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF10251A))
            .border(1.dp, BorderGreen, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = MutedGreen,
            fontSize = 7.sp,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = value,
            color = MinosGreen,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * Preview overlay layer: grid, persistent AI track boxes, optional Phase 2A motion
 * diagnostics, and the centre reticle. Drawn over the CameraX preview.
 */
@Composable
fun PreviewOverlayLayer(
    framesFresh: Boolean,
    tracks: List<TrackedObject>,
    diagnosticMotion: List<MotionDetection>,
    selectedTrackId: Long?,
    frameAspect: Float,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    Canvas(modifier = modifier) {
        drawPreviewOverlay(
            framesFresh = framesFresh,
            tracks = tracks,
            diagnosticMotion = diagnosticMotion,
            selectedTrackId = selectedTrackId,
            frameAspect = frameAspect,
            textMeasurer = textMeasurer
        )
    }
}

/** Draws the full preview overlay layer into any [DrawScope]. */
fun DrawScope.drawPreviewOverlay(
    framesFresh: Boolean,
    tracks: List<TrackedObject>,
    diagnosticMotion: List<MotionDetection>,
    selectedTrackId: Long?,
    frameAspect: Float,
    textMeasurer: TextMeasurer
) {
    val gridColor = MinosGreen.copy(alpha = 0.10f)

    for (i in 0..8) {
        val x = size.width * i / 8f
        val y = size.height * i / 8f

        drawLine(
            color = gridColor,
            start = Offset(x, 0f),
            end = Offset(x, size.height)
        )

        drawLine(
            color = gridColor,
            start = Offset(0f, y),
            end = Offset(size.width, y)
        )
    }

    // Persistent AI object tracks mapped onto the centre-cropped preview.
    // Phase 2A motion diagnostics are drawn first and only when enabled.
    if (framesFresh && (tracks.isNotEmpty() || diagnosticMotion.isNotEmpty())) {
        val preview = cropPreviewMapping(
            containerWidth = size.width,
            containerHeight = size.height,
            previewAspect = frameAspect.coerceIn(0.2f, 5f)
        )
        for (motionRegion in diagnosticMotion) {
            drawMotionDiagnosticOverlay(motionRegion, preview, textMeasurer)
        }
        for (track in tracks) {
            if (track.id != selectedTrackId) {
                drawTrackOverlay(track, false, preview, textMeasurer)
            }
        }
        for (track in tracks) {
            if (track.id == selectedTrackId) {
                drawTrackOverlay(track, true, preview, textMeasurer)
            }
        }
    }

    val centre = Offset(
        size.width / 2f,
        size.height / 2f
    )

    val radius = size.minDimension * RETICLE_RADIUS_FRACTION

    drawCircle(
        color = MinosGreen.copy(alpha = 0.7f),
        radius = radius,
        center = centre,
        style = Stroke(width = 1.5.dp.toPx())
    )

    drawLine(
        color = MinosGreen,
        start = Offset(centre.x - radius * 1.7f, centre.y),
        end = Offset(centre.x - radius * 0.35f, centre.y),
        strokeWidth = 1.dp.toPx()
    )

    drawLine(
        color = MinosGreen,
        start = Offset(centre.x + radius * 0.35f, centre.y),
        end = Offset(centre.x + radius * 1.7f, centre.y),
        strokeWidth = 1.dp.toPx()
    )

    drawLine(
        color = MinosGreen,
        start = Offset(centre.x, centre.y - radius * 1.7f),
        end = Offset(centre.x, centre.y - radius * 0.35f),
        strokeWidth = 1.dp.toPx()
    )

    drawLine(
        color = MinosGreen,
        start = Offset(centre.x, centre.y + radius * 0.35f),
        end = Offset(centre.x, centre.y + radius * 1.7f),
        strokeWidth = 1.dp.toPx()
    )
}

/** Single source of truth for AI track overlay colours. */
private fun TrackOverlayStyle.overlayColor(): Color = when (this) {
    TrackOverlayStyle.AI_CONFIRMED_SELECTED -> HighlightGreen
    TrackOverlayStyle.AI_CONFIRMED -> MinosGreen
    TrackOverlayStyle.AI_COASTING_PRED -> WarningAmber
}

/**
 * Draw one persistent track on the camera panel.
 * CONFIRMED: solid green box, centre dot and observed trail.
 * COASTING: amber dashed box and centre cross, to show a predicted position.
 * Selected: brighter green, thicker box, corner brackets and a LOCK ID label.
 */
private fun DrawScope.drawTrackOverlay(
    track: TrackedObject,
    selected: Boolean,
    preview: PreviewMapping,
    textMeasurer: TextMeasurer
) {
    val style = overlayStyle(track, selected) ?: return
    val confirmed = style != TrackOverlayStyle.AI_COASTING_PRED
    val baseColor = style.overlayColor()
    val left = preview.offsetX + (track.centerX - track.widthNorm / 2f) * preview.width
    val top = preview.offsetY + (track.centerY - track.heightNorm / 2f) * preview.height
    val boxW = track.widthNorm * preview.width
    val boxH = track.heightNorm * preview.height
    val cx = preview.offsetX + track.centerX * preview.width
    val cy = preview.offsetY + track.centerY * preview.height

    if (left + boxW < 0f || top + boxH < 0f || left > size.width || top > size.height) return

    // Observed movement trail. Prediction frames never add trail points.
    if (confirmed && track.trail.size >= 2) {
        val trailColor = baseColor.copy(alpha = if (selected) 0.85f else 0.45f)
        val trailWidth = (if (selected) 1.5.dp else 1.0.dp).toPx()
        var prevX = preview.offsetX + track.trail[0].x * preview.width
        var prevY = preview.offsetY + track.trail[0].y * preview.height
        for (i in 1 until track.trail.size) {
            val point = track.trail[i]
            val px = preview.offsetX + point.x * preview.width
            val py = preview.offsetY + point.y * preview.height
            drawLine(
                color = trailColor,
                start = Offset(prevX, prevY),
                end = Offset(px, py),
                strokeWidth = trailWidth,
                cap = StrokeCap.Round
            )
            prevX = px
            prevY = py
        }
    }

    val strokeWidth = when {
        selected -> 2.6.dp.toPx()
        confirmed -> 1.6.dp.toPx()
        else -> 1.5.dp.toPx()
    }
    val boxAlpha = when {
        !confirmed -> if (selected) 1f else 0.85f
        selected -> 1f
        else -> (0.55f + 0.45f * track.confidence).coerceIn(0.55f, 1f)
    }
    if (confirmed) {
        drawRect(
            color = baseColor.copy(alpha = boxAlpha),
            topLeft = Offset(left, top),
            size = Size(boxW, boxH),
            style = Stroke(width = strokeWidth)
        )
    } else {
        drawRect(
            color = baseColor.copy(alpha = boxAlpha),
            topLeft = Offset(left, top),
            size = Size(boxW, boxH),
            style = Stroke(
                width = strokeWidth,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 5.dp.toPx()), 0f)
            )
        )
    }

    if (selected) {
        val bracket = minOf(9.dp.toPx(), boxW * 0.25f, boxH * 0.25f).coerceAtLeast(3.dp.toPx())
        val bracketWidth = 2.dp.toPx()
        val right = left + boxW
        val bottom = top + boxH
        drawLine(baseColor, Offset(left, top), Offset(left + bracket, top), bracketWidth)
        drawLine(baseColor, Offset(left, top), Offset(left, top + bracket), bracketWidth)
        drawLine(baseColor, Offset(right, top), Offset(right - bracket, top), bracketWidth)
        drawLine(baseColor, Offset(right, top), Offset(right, top + bracket), bracketWidth)
        drawLine(baseColor, Offset(left, bottom), Offset(left + bracket, bottom), bracketWidth)
        drawLine(baseColor, Offset(left, bottom), Offset(left, bottom - bracket), bracketWidth)
        drawLine(baseColor, Offset(right, bottom), Offset(right - bracket, bottom), bracketWidth)
        drawLine(baseColor, Offset(right, bottom), Offset(right, bottom - bracket), bracketWidth)
    }

    if (confirmed) {
        drawCircle(
            color = baseColor.copy(alpha = boxAlpha),
            radius = if (selected) 2.6.dp.toPx() else 2.dp.toPx(),
            center = Offset(cx, cy)
        )
    } else {
        val half = 3.2.dp.toPx()
        val crossWidth = 1.4.dp.toPx()
        drawLine(baseColor, Offset(cx - half, cy), Offset(cx + half, cy), crossWidth)
        drawLine(baseColor, Offset(cx, cy - half), Offset(cx, cy + half), crossWidth)
    }

    val direction = track.directionDegrees
    if (direction != null) {
        val length = (8.dp.toPx() + minOf(boxW, boxH) * 0.25f).coerceAtMost(20.dp.toPx())
        val radians = Math.toRadians(direction.toDouble())
        drawLine(
            color = baseColor.copy(alpha = if (selected) 0.95f else 0.75f),
            start = Offset(cx, cy),
            end = Offset(
                cx + cos(radians).toFloat() * length,
                cy + sin(radians).toFloat() * length
            ),
            strokeWidth = 1.2.dp.toPx(),
            cap = StrokeCap.Round
        )
    }

    drawTrackLabel(
        formatTrackOverlayLabel(track, selected),
        baseColor,
        left,
        top,
        textMeasurer
    )
}

/**
 * Draw one Phase 2A diagnostic motion region. This is not an AI target and is only
 * called when the MOTION DIAGNOSTICS toggle is ON.
 */
private fun DrawScope.drawMotionDiagnosticOverlay(
    detection: MotionDetection,
    preview: PreviewMapping,
    textMeasurer: TextMeasurer
) {
    val left = preview.offsetX + (detection.centerX - detection.widthNorm / 2f) * preview.width
    val top = preview.offsetY + (detection.centerY - detection.heightNorm / 2f) * preview.height
    val boxW = detection.widthNorm * preview.width
    val boxH = detection.heightNorm * preview.height
    if (left + boxW < 0f || top + boxH < 0f || left > size.width || top > size.height) return
    // Diagnostic cyan (not AI green, not PRED amber), dotted outline, no target ID.
    val color = DiagnosticCyan.copy(alpha = 0.70f)
    drawRect(
        color = color,
        topLeft = Offset(left, top),
        size = Size(boxW, boxH),
        style = Stroke(
            width = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()), 0f)
        )
    )
    drawTrackLabel("UNCLASSIFIED MOTION", color, left, top, textMeasurer)
}

private fun DrawScope.drawTrackLabel(
    label: String,
    color: Color,
    boxLeft: Float,
    boxTop: Float,
    textMeasurer: TextMeasurer
) {
    val layout = textMeasurer.measure(
        text = AnnotatedString(label),
        style = TextStyle(
            color = color,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp
        )
    )
    val padH = 3.dp.toPx()
    val padV = 1.5.dp.toPx()
    val labelW = layout.size.width + padH * 2f
    val labelH = layout.size.height + padV * 2f
    val margin = 2.dp.toPx()
    val maxX = (size.width - labelW - margin).coerceAtLeast(margin)
    val maxY = (size.height - labelH - margin).coerceAtLeast(margin)
    val x = boxLeft.coerceIn(margin, maxX)
    var y = boxTop - labelH - margin
    if (y < margin) y = boxTop + margin
    y = y.coerceIn(margin, maxY)
    drawRect(
        color = Background.copy(alpha = 0.82f),
        topLeft = Offset(x, y),
        size = Size(labelW, labelH)
    )
    drawRect(
        color = color.copy(alpha = 0.6f),
        topLeft = Offset(x, y),
        size = Size(labelW, labelH),
        style = Stroke(width = 0.8.dp.toPx())
    )
    drawText(layout, topLeft = Offset(x + padH, y + padV))
}

/** Draw one tracked object on the camera-relative radar panel with its camera track ID. */
private fun DrawScope.drawRadarTrack(
    track: TrackedObject,
    selected: Boolean,
    centre: Offset,
    radius: Float,
    textMeasurer: TextMeasurer
) {
    val style = overlayStyle(track, selected) ?: return
    val confirmed = style != TrackOverlayStyle.AI_COASTING_PRED
    val baseColor = style.overlayColor()
    val maxRadius = radius * 0.92f
    var dx = (track.centerX - 0.5f) * 2f * maxRadius
    var dy = (track.centerY - 0.5f) * 2f * maxRadius
    val dist = hypot(dx, dy)
    if (dist > maxRadius && dist > 0f) {
        val scale = maxRadius / dist
        dx *= scale
        dy *= scale
    }
    val pos = Offset(centre.x + dx, centre.y + dy)
    val alpha = (0.45f + 0.55f * track.confidence).coerceIn(0.45f, 1f)
    val blipRadius = (2.5.dp.toPx() + (track.widthNorm + track.heightNorm) * radius * 0.6f)
        .coerceIn(3.dp.toPx(), 7.dp.toPx())
    val color = baseColor.copy(alpha = if (selected) 1f else alpha)

    if (confirmed) {
        drawCircle(
            color = color.copy(alpha = color.alpha * 0.25f),
            radius = blipRadius,
            center = pos
        )
        drawCircle(
            color = color,
            radius = blipRadius,
            center = pos,
            style = Stroke(width = 1.2.dp.toPx())
        )
    } else {
        // Coasting prediction: hollow dashed amber ring, no filled blip.
        drawCircle(
            color = color,
            radius = blipRadius,
            center = pos,
            style = Stroke(
                width = 1.4.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.5.dp.toPx()), 0f)
            )
        )
    }

    if (selected) {
        drawCircle(
            color = color,
            radius = blipRadius + 4.dp.toPx(),
            center = pos,
            style = Stroke(width = 1.4.dp.toPx())
        )
    }

    val direction = track.directionDegrees
    if (direction != null) {
        val length = (6.dp.toPx() + track.speedPerSecond * 8.dp.toPx())
            .coerceIn(7.dp.toPx(), 17.dp.toPx())
        val radians = Math.toRadians(direction.toDouble())
        drawLine(
            color = color,
            start = pos,
            end = Offset(
                pos.x + cos(radians).toFloat() * length,
                pos.y + sin(radians).toFloat() * length
            ),
            strokeWidth = 1.dp.toPx(),
            cap = StrokeCap.Round
        )
    }

    val label = formatTrackOverlayLabel(track, selected, includeConfidence = false)
    val layout = textMeasurer.measure(
        text = AnnotatedString(label),
        style = TextStyle(color = color, fontSize = 7.sp, fontWeight = FontWeight.Bold)
    )
    val pad = 1.dp.toPx()
    val labelW = layout.size.width + pad * 2f
    val labelH = layout.size.height + pad * 2f
    val margin = 2.dp.toPx()
    val maxX = (size.width - labelW - margin).coerceAtLeast(margin)
    val maxY = (size.height - labelH - margin).coerceAtLeast(margin)
    val labelX = (pos.x + blipRadius + 3.dp.toPx()).coerceIn(margin, maxX)
    val labelY = (pos.y - labelH - 2.dp.toPx()).coerceIn(margin, maxY)
    drawRect(
        color = Panel.copy(alpha = 0.80f),
        topLeft = Offset(labelX, labelY),
        size = Size(labelW, labelH)
    )
    drawText(layout, topLeft = Offset(labelX + pad, labelY + pad))
}

/**
 * Existing target lock action placed directly under the live camera viewer.
 * Styled bright green when a capture is available, amber when releasing a lock.
 */
@Composable
private fun TargetActionButton(
    selectedTrackId: Long?,
    onClick: () -> Unit
) {
    val locked = selectedTrackId != null
    val buttonColor = if (locked) Color(0xFF2A2010) else Color(0xFF16452A)
    val borderColor = if (locked) WarningAmber else MinosGreen
    val textColor = if (locked) WarningAmber else MinosGreen

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(buttonColor)
            .border(1.5.dp, borderColor, RoundedCornerShape(8.dp))
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (locked) {
                "RELEASE TARGET  •  ID ${formatTrackId(selectedTrackId)}"
            } else {
                "CAPTURE TARGET"
            },
            color = textColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
    }
}

/**
 * Compact zoom controls placed directly under the live camera viewer.
 * The displayed ratio and slider follow CameraX's confirmed ZoomState only.
 */
@Composable
private fun CameraZoomControls(
    zoom: CameraZoomState,
    onZoomOut: () -> Unit,
    onZoomIn: () -> Unit,
    onReset: () -> Unit,
    onLinearZoomChange: (Float) -> Unit
) {
    val zoomText = if (zoom.supported) formatZoomRatio(zoom.currentZoom) else "N/A"
    val zoomInEnabled = zoom.supported &&
        canZoomIn(zoom.currentZoom, zoom.minZoom, zoom.maxZoom)
    val zoomOutEnabled = zoom.supported &&
        canZoomOut(zoom.currentZoom, zoom.minZoom, zoom.maxZoom)
    var sliderValue by remember { mutableStateOf(0f) }
    var sliderDragging by remember { mutableStateOf(false) }

    LaunchedEffect(zoom.linearZoom, zoom.supported, sliderDragging) {
        if (!sliderDragging) sliderValue = zoom.linearZoom
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ControlButton(
                modifier = Modifier
                    .weight(0.8f)
                    .height(40.dp),
                label = "–",
                primary = false,
                enabled = zoomOutEnabled
            ) {
                onZoomOut()
            }

            Box(
                modifier = Modifier
                    .weight(1.2f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Panel)
                    .border(1.dp, BorderGreen, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = zoomText,
                    color = if (zoom.supported) MinosGreen else MutedGreen,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            ControlButton(
                modifier = Modifier
                    .weight(0.8f)
                    .height(40.dp),
                label = "+",
                primary = false,
                enabled = zoomInEnabled
            ) {
                onZoomIn()
            }

            ControlButton(
                modifier = Modifier
                    .weight(1.4f)
                    .height(40.dp),
                label = "RESET 1.0x",
                primary = false,
                enabled = zoom.supported
            ) {
                onReset()
            }
        }

        if (zoom.supported) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = formatZoomRatio(zoom.minZoom),
                    color = MutedGreen,
                    fontSize = 8.sp
                )

                Slider(
                    value = sliderValue.coerceIn(0f, 1f),
                    onValueChange = { value ->
                        sliderDragging = true
                        sliderValue = value
                        onLinearZoomChange(value)
                    },
                    onValueChangeFinished = { sliderDragging = false },
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = MinosGreen,
                        activeTrackColor = MinosGreen,
                        inactiveTrackColor = BorderGreen,
                        activeTickColor = Color.Transparent,
                        inactiveTickColor = Color.Transparent
                    )
                )

                Text(
                    text = formatZoomRatio(zoom.maxZoom),
                    color = MutedGreen,
                    fontSize = 8.sp
                )
            }
        } else {
            Text(
                text = "ZOOM NOT SUPPORTED BY CAMERA",
                color = MutedGreen,
                fontSize = 8.sp
            )
        }
    }
}

@Composable
fun SectionTitle(title: String, right: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = MinosGreen,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            modifier = Modifier.weight(1f)
        )

        Text(
            text = right,
            color = MutedGreen,
            fontSize = 9.sp
        )
    }
}

@Composable
fun StatTile(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    subValue: String? = null,
    valueFontSize: TextUnit = 17.sp
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Panel)
            .border(1.dp, BorderGreen, RoundedCornerShape(8.dp))
            .padding(11.dp)
    ) {
        Text(
            text = label,
            color = MutedGreen,
            fontSize = 9.sp
        )

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = value,
            color = MinosGreen,
            fontSize = valueFontSize,
            fontWeight = FontWeight.Bold
        )

        if (subValue != null) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subValue,
                color = MutedGreen,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
fun ControlButton(
    modifier: Modifier = Modifier,
    label: String,
    primary: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val buttonColor = when {
        !enabled -> Color(0xFF101A15)
        primary -> Color(0xFF16452A)
        else -> Color(0xFF142019)
    }

    Box(
        modifier = modifier
            .height(50.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(buttonColor)
            .border(1.dp, BorderGreen, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (enabled) MinosGreen else MutedGreen.copy(alpha = 0.5f),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp
        )
    }
}

@Composable
fun SensitivityButton(
    modifier: Modifier = Modifier,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF16452A) else Panel)
            .border(
                1.dp,
                if (selected) MinosGreen else BorderGreen,
                RoundedCornerShape(8.dp)
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) MinosGreen else MutedGreen,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            letterSpacing = 0.5.sp
        )
    }
}

@Composable
fun CameraPermissionPreview(
    controller: MotionAnalyzerController,
    zoomController: CameraZoomController,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            hasPermission = granted
        }

    if (hasPermission) {
        CameraFeed(controller, zoomController, modifier)
    } else {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(Color(0xFF08120E)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "CAMERA ACCESS REQUIRED",
                    color = MinosGreen,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    text = "Enable the optical sensor to view the sky.",
                    color = MutedGreen,
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center
                )

                ControlButton(
                    modifier = Modifier.width(190.dp),
                    label = "ENABLE CAMERA",
                    primary = true
                ) {
                    permissionLauncher.launch(
                        Manifest.permission.CAMERA
                    )
                }
            }
        }
    }
}

@Composable
fun CameraFeed(
    controller: MotionAnalyzerController,
    zoomController: CameraZoomController,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var surfaceRequest by remember {
        mutableStateOf<SurfaceRequest?>(null)
    }

    var cameraError by remember {
        mutableStateOf<String?>(null)
    }

    LaunchedEffect(lifecycleOwner) {

        var cameraProvider: ProcessCameraProvider? = null
        var sessionConfig: SessionConfig? = null
        var analysis: ImageAnalysis? = null

        try {
            cameraProvider =
                ProcessCameraProvider.awaitInstance(
                    context.applicationContext
                )

            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            val displayRotation = context.display?.rotation ?: Surface.ROTATION_0

            val preview = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .setTargetRotation(displayRotation)
                .build()
                .apply {
                    setSurfaceProvider { request ->
                        surfaceRequest = request
                    }
                }

            val imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setTargetRotation(displayRotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
            analysis = imageAnalysis
            controller.attach(imageAnalysis)

            val session = SessionConfig(preview, imageAnalysis)
            sessionConfig = session

            val camera = cameraProvider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                session
            )
            zoomController.attach(camera, lifecycleOwner)
            controller.onCameraActive()

            // Keep the camera running while this screen is active.
            awaitCancellation()

        } catch (cancelled: CancellationException) {
            throw cancelled

        } catch (error: Exception) {
            val message = error.localizedMessage ?: "Camera unavailable"
            cameraError = message
            controller.onCameraError(message)

        } finally {
            val provider = cameraProvider
            val session = sessionConfig
            val imageAnalysis = analysis

            if (imageAnalysis != null) {
                controller.detach(imageAnalysis)
            }
            if (provider != null && session != null) {
                provider.unbind(session)
            }
            zoomController.detach()
            controller.onCameraStopped()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        val request = surfaceRequest

        if (request != null) {
            CameraXViewfinder(
                surfaceRequest = request,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                text = cameraError?.let {
                    "CAMERA ERROR\n$it"
                } ?: "INITIALISING OPTICAL SENSOR...",
                color = if (cameraError != null) {
                    WarningAmber
                } else {
                    MinosGreen
                },
                fontSize = 11.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}
