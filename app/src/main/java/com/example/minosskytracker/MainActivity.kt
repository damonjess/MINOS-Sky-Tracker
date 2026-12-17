package com.example.minosskytracker

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.SurfaceRequest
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.minosskytracker.ui.theme.MINOSSkyTrackerTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlin.math.cos
import kotlin.math.sin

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
    var systemMessage by remember {
        mutableStateOf("SYSTEM READY  •  CAMERA NOT CONNECTED")
    }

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
                    .background(WarningAmber)
            )

            Spacer(modifier = Modifier.width(9.dp))

            Text(
                text = systemMessage,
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
                text = "CAMERA  /  NO SIGNAL",
                color = MinosGreen,
                fontSize = 10.sp,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
            )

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
        SectionTitle("02  /  MOTION TRACKING", "RADAR")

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

                // Illustrative sweep line
                val angle = -0.9f
                val end = Offset(
                    centre.x + cos(angle) * radius,
                    centre.y + sin(angle) * radius
                )

                drawLine(
                    color = MinosGreen.copy(alpha = 0.8f),
                    start = centre,
                    end = end,
                    strokeWidth = 2.dp.toPx()
                )

                drawCircle(
                    color = MinosGreen,
                    radius = 3.dp.toPx(),
                    center = centre
                )
            }

            Text(
                text = "SCANNING AREA",
                color = MutedGreen,
                fontSize = 9.sp,
                modifier = Modifier.align(Alignment.TopStart)
            )

            Text(
                text = "0 TARGETS",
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
                value = "00"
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
                systemMessage = "CAMERA REQUIRED  •  SENSOR NOT CONNECTED"
            }

            ControlButton(
                modifier = Modifier.weight(1f),
                label = "CALIBRATE",
                primary = false
            ) {
                systemMessage = "CALIBRATION PENDING  •  CAMERA REQUIRED"
            }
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
fun CameraPermissionPreview(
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
        CameraFeed(modifier)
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

        try {
            cameraProvider =
                ProcessCameraProvider.awaitInstance(
                    context.applicationContext
                )

            val preview = Preview.Builder()
                .build()
                .apply {
                    setSurfaceProvider { request ->
                        surfaceRequest = request
                    }
                }

            val session = SessionConfig(preview)
            sessionConfig = session

            cameraProvider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                session
            )

            // Keep the camera running while this screen is active.
            awaitCancellation()

        } catch (cancelled: CancellationException) {
            throw cancelled

        } catch (error: Exception) {
            cameraError =
                error.localizedMessage ?: "Camera unavailable"

        } finally {
            val provider = cameraProvider
            val session = sessionConfig

            if (provider != null && session != null) {
                provider.unbind(session)
            }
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
