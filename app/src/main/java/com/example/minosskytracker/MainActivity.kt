package com.example.minosskytracker

import android.Manifest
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
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.minosskytracker.motion.MotionAnalyzerController
import com.example.minosskytracker.motion.MotionSensitivity
import com.example.minosskytracker.ui.theme.MINOSSkyTrackerTheme
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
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
    val controller = remember { MotionAnalyzerController() }

    DisposableEffect(Unit) {
        onDispose { controller.shutdown() }
    }

    val motion by controller.uiState.collectAsStateWithLifecycle()
    val sensitivity by controller.sensitivity.collectAsStateWithLifecycle()

    var systemMessage by remember {
        mutableStateOf<String?>(null)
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
    val currentDetections = if (framesFresh) motion.detections else emptyList()
    val displayFps = if (framesFresh) motion.fps else 0f
    val displayMotion = if (framesFresh) motion.motionLevelPercent else 0f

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
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF08120E))
                .border(1.dp, BorderGreen, RoundedCornerShape(10.dp))
        ) {
            CameraPermissionPreview(
                controller = controller,
                modifier = Modifier.fillMaxSize()
            )

            Canvas(modifier = Modifier.fillMaxSize()) {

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

                // Detection bounding boxes mapped onto the centre-cropped preview.
                if (framesFresh) {
                    val aspect = motion.frameAspect.coerceIn(0.2f, 5f)
                    val containerAspect = size.width / size.height
                    val dispW: Float
                    val dispH: Float
                    if (containerAspect > aspect) {
                        dispH = size.height
                        dispW = size.height * aspect
                    } else {
                        dispW = size.width
                        dispH = size.width / aspect
                    }
                    val offX = (size.width - dispW) / 2f
                    val offY = (size.height - dispH) / 2f

                    for (det in currentDetections) {
                        val left = offX + (det.centerX - det.widthNorm / 2f) * dispW
                        val top = offY + (det.centerY - det.heightNorm / 2f) * dispH
                        val boxW = det.widthNorm * dispW
                        val boxH = det.heightNorm * dispH
                        val baseColor = if (det.reliable) MinosGreen else WarningAmber
                        val alpha = (0.45f + 0.55f * det.confidence).coerceIn(0.45f, 1f)
                        val boxColor = baseColor.copy(alpha = alpha)

                        drawRect(
                            color = boxColor,
                            topLeft = Offset(left, top),
                            size = Size(boxW, boxH),
                            style = Stroke(width = 1.5.dp.toPx())
                        )

                        val cx = offX + det.centerX * dispW
                        val cy = offY + det.centerY * dispH
                        drawCircle(
                            color = boxColor,
                            radius = 2.dp.toPx(),
                            center = Offset(cx, cy)
                        )

                        val direction = det.directionDegrees
                        if (direction != null) {
                            val len = (8.dp.toPx() + minOf(boxW, boxH) * 0.3f)
                                .coerceAtMost(22.dp.toPx())
                            val rad = Math.toRadians(direction.toDouble())
                            drawLine(
                                color = boxColor,
                                start = Offset(cx, cy),
                                end = Offset(
                                    cx + cos(rad).toFloat() * len,
                                    cy + sin(rad).toFloat() * len
                                ),
                                strokeWidth = 1.2.dp.toPx()
                            )
                        }
                    }
                }

                val centre = Offset(
                    size.width / 2f,
                    size.height / 2f
                )

                val radius = size.minDimension * 0.12f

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

            Text(
                text = if (cameraActive) "CAMERA  /  ACTIVE" else "CAMERA  /  NO SIGNAL",
                color = if (cameraActive) MinosGreen else WarningAmber,
                fontSize = 10.sp,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
            )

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
                text = "ZOOM  1.0x",
                color = MutedGreen,
                fontSize = 9.sp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
            )
        }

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

                // Camera-relative detections only. No invented targets.
                val maxRadius = radius * 0.92f
                for (det in currentDetections) {
                    var dx = (det.centerX - 0.5f) * 2f * maxRadius
                    var dy = (det.centerY - 0.5f) * 2f * maxRadius
                    val dist = hypot(dx, dy)
                    if (dist > maxRadius && dist > 0f) {
                        val scale = maxRadius / dist
                        dx *= scale
                        dy *= scale
                    }
                    val pos = Offset(centre.x + dx, centre.y + dy)
                    val baseColor = if (det.reliable) MinosGreen else WarningAmber
                    val alpha = (0.45f + 0.55f * det.confidence).coerceIn(0.45f, 1f)
                    val blipRadius = (2.5.dp.toPx() + (det.widthNorm + det.heightNorm) * radius * 0.6f)
                        .coerceIn(3.dp.toPx(), 7.dp.toPx())

                    drawCircle(
                        color = baseColor.copy(alpha = alpha * 0.25f),
                        radius = blipRadius,
                        center = pos
                    )
                    drawCircle(
                        color = baseColor.copy(alpha = alpha),
                        radius = blipRadius,
                        center = pos,
                        style = Stroke(width = 1.2.dp.toPx())
                    )

                    val direction = det.directionDegrees
                    if (direction != null) {
                        val len = 8.dp.toPx()
                        val rad = Math.toRadians(direction.toDouble())
                        drawLine(
                            color = baseColor.copy(alpha = alpha),
                            start = pos,
                            end = Offset(
                                pos.x + cos(rad).toFloat() * len,
                                pos.y + sin(rad).toFloat() * len
                            ),
                            strokeWidth = 1.dp.toPx()
                        )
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

            Text(
                text = String.format(Locale.US, "%02d TARGETS", currentDetections.size),
                color = MinosGreen,
                fontSize = 9.sp,
                modifier = Modifier.align(Alignment.BottomEnd)
            )
        }

        // TRACKING METRICS
        SectionTitle("03  /  SYSTEM TELEMETRY", "METRICS")

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatTile(
                modifier = Modifier.weight(1f),
                label = "TARGETS",
                value = String.format(Locale.US, "%02d", currentDetections.size)
            )

            StatTile(
                modifier = Modifier.weight(1f),
                label = "TRACKING",
                value = "OFF"
            )

            StatTile(
                modifier = Modifier.weight(1f),
                label = "ZOOM",
                value = "1.0x"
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
                label = "MOTION",
                value = String.format(Locale.US, "%.1f%%", displayMotion)
            )
        }

        // CONTROLS
        SectionTitle("04  /  OPERATIONS", "CONTROLS")

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ControlButton(
                modifier = Modifier.weight(1f),
                label = "CAPTURE TARGET",
                primary = true
            ) {
                systemMessage =
                    "TARGET LOCK NOT AVAILABLE  •  PERSISTENT TRACKING IS PHASE 2B"
            }

            ControlButton(
                modifier = Modifier.weight(1f),
                label = "CALIBRATE",
                primary = false
            ) {
                systemMessage = "CALIBRATION NOT YET IMPLEMENTED"
            }
        }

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
    value: String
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
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun ControlButton(
    modifier: Modifier = Modifier,
    label: String,
    primary: Boolean,
    onClick: () -> Unit
) {
    val buttonColor = if (primary) {
        Color(0xFF16452A)
    } else {
        Color(0xFF142019)
    }

    Box(
        modifier = modifier
            .height(50.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(buttonColor)
            .border(1.dp, BorderGreen, RoundedCornerShape(8.dp))
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = MinosGreen,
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
        CameraFeed(controller, modifier)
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

            cameraProvider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                session
            )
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
