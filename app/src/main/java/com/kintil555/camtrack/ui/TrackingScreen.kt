package com.kintil555.camtrack.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kintil555.camtrack.track.Pin
import com.kintil555.camtrack.track.TrackExporter
import kotlin.math.roundToInt

/** Draw pins slightly ahead along their velocity to cancel preview-vs-analysis latency. */
private const val PIN_LEAD_SEC = 0.03f
private val Glass = Color.Black.copy(alpha = 0.38f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackingScreen(vm: CamTrackViewModel, ui: UiState, snack: SnackbarHostState, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val eng by vm.engine.state.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }

    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    BackHandler { if (!ui.recording) onClose() }

    val landscape = ui.orientation == Orientation.Landscape
    val frameRatio = if (ui.ar) 0f else if (landscape) 16f / 9f else 9f / 16f

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val short = minOf(maxWidth, maxHeight)
        val recordSize = (short * 0.2f).coerceIn(64.dp, 88.dp)
        val sideSize = (recordSize * 0.62f).coerceIn(44.dp, 56.dp)

        if (!granted) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("Camera permission is required.", style = MaterialTheme.typography.titleMedium, color = Color.White)
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Grant permission") }
                GlassButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", sideSize, onClick = onClose)
            }
            return@BoxWithConstraints
        }

        // Full-bleed camera: nothing is drawn on a dark bar, controls float on the picture.
        CameraLayer(vm, ui.orientation, Modifier.fillMaxSize())
        PinOverlay(vm, eng.pins, frameRatio, Modifier.fillMaxSize())

        // Top row: back · status · settings
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassButton(Icons.AutoMirrored.Filled.ArrowBack, "Back", sideSize * 0.85f, enabled = !ui.recording, onClick = onClose)
            StatusChip(ui.recording, eng.recSeconds, eng.pins.size, eng.fps, ui.videoOk)
            GlassButton(Icons.Filled.Settings, "Settings", sideSize * 0.85f, onClick = { showSettings = true })
        }

        SnackbarHost(
            snack,
            Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .padding(top = 64.dp),
        )

        val clear: @Composable () -> Unit = {
            GlassButton(Icons.Filled.Delete, "Clear pins", sideSize, onClick = { vm.clearPins() })
        }
        val record: @Composable () -> Unit = {
            RecordButton(ui.recording, recordSize, onClick = { vm.toggleRecord(ctx) })
        }
        val share: @Composable () -> Unit = {
            GlassButton(
                Icons.Filled.Share,
                "Share last recording",
                sideSize,
                enabled = ui.lastJson != null && !ui.recording,
                onClick = { ui.lastJson?.let { TrackExporter.share(ctx, ui.lastVideo, it) } },
            )
        }

        if (landscape) {
            Column(
                Modifier
                    .align(Alignment.CenterEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End))
                    .padding(end = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                clear()
                record()
                share()
            }
        } else {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .padding(bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (eng.pins.isEmpty() && !ui.recording) {
                    Surface(shape = CircleShape, color = Glass) {
                        Text(
                            "Tap the video to add a pin",
                            Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { clear() }
                    record()
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { share() }
                }
            }
        }
    }

    if (showSettings) {
        ModalBottomSheet(onDismissRequest = { showSettings = false }) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 16.dp).navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("Tracking settings", style = MaterialTheme.typography.titleLarge)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    Orientation.entries.forEachIndexed { i, o ->
                        SegmentedButton(
                            selected = ui.orientation == o,
                            onClick = { vm.setOrientation(o) },
                            enabled = !ui.recording,
                            shape = SegmentedButtonDefaults.itemShape(i, Orientation.entries.size),
                            label = { Text(if (o == Orientation.Portrait) "Portrait" else "Landscape") },
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto pins", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = ui.autoPins, onCheckedChange = { vm.setAutoPins(it) })
                }
                Column {
                    Text("Max pins: ${ui.maxPins}", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = ui.maxPins.toFloat(),
                        onValueChange = { vm.setMaxPins(it.toInt()) },
                        valueRange = 10f..150f,
                    )
                }
                Text(
                    "Tap the video to add a pin, tap a pin to remove it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StatusChip(recording: Boolean, seconds: Float, pins: Int, fps: Float, videoOk: Boolean) {
    Surface(shape = CircleShape, color = Glass) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (recording) {
                val blink by rememberInfiniteTransition(label = "rec").animateFloat(
                    initialValue = 1f,
                    targetValue = 0.2f,
                    animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
                    label = "blink",
                )
                Box(
                    Modifier
                        .size(10.dp)
                        .graphicsLayer { alpha = blink }
                        .background(MaterialTheme.colorScheme.error, CircleShape),
                )
                val s = seconds.toInt()
                Text(
                    "%02d:%02d".format(s / 60, s % 60),
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    color = Color.White,
                )
            } else {
                val extra = if (!videoOk) " · no video" else ""
                Text(
                    "$pins pins · ${"%.0f".format(fps)} fps$extra",
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun GlassButton(
    icon: ImageVector,
    description: String,
    size: Dp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (enabled) Glass else Glass.copy(alpha = 0.18f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = Color.White.copy(alpha = if (enabled) 1f else 0.4f),
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

/**
 * Material 3 style record button: white ring, red core. The core is a circle at rest and
 * morphs into a smaller rounded square while recording. Scales down slightly when pressed.
 */
@Composable
private fun RecordButton(recording: Boolean, size: Dp, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.92f else 1f, spring(stiffness = Spring.StiffnessMedium), label = "press")
    val core by animateDpAsState(
        if (recording) size * 0.40f else size * 0.74f,
        spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow),
        label = "core",
    )
    val corner by animateFloatAsState(
        if (recording) 24f else 50f,
        spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow),
        label = "corner",
    )
    val red = MaterialTheme.colorScheme.error
    val label = if (recording) "Stop recording" else "Start recording"

    Box(
        Modifier
            .size(size)
            .graphicsLayer {
                scaleX = press
                scaleY = press
            }
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size)) {
            val r = this.size.minDimension / 2f - 4.dp.toPx()
            // Soft halo keeps the ring readable on bright footage.
            drawCircle(Color.Black.copy(alpha = 0.22f), r, style = Stroke(width = 7.dp.toPx()))
            drawCircle(Color.White, r, style = Stroke(width = 4.dp.toPx()))
        }
        Box(Modifier.size(core).background(red, RoundedCornerShape(percent = corner.roundToInt())))
    }
}

/** Where the camera frame sits inside the view when it is scaled to fill (center-crop). */
private fun frameRect(sw: Float, sh: Float, ratio: Float): Rect {
    if (ratio <= 0f) return Rect(0f, 0f, sw, sh) // AR: the video is the view
    val fw: Float
    val fh: Float
    if (sw / sh > ratio) {
        fw = sw
        fh = sw / ratio
    } else {
        fh = sh
        fw = sh * ratio
    }
    val l = (sw - fw) / 2f
    val t = (sh - fh) / 2f
    return Rect(l, t, l + fw, t + fh)
}

@Composable
private fun PinOverlay(vm: CamTrackViewModel, pins: List<Pin>, ratio: Float, modifier: Modifier) {
    Canvas(
        modifier.pointerInput(ratio) {
            detectTapGestures { o ->
                val g = frameRect(size.width.toFloat(), size.height.toFloat(), ratio)
                val u = (o.x - g.left) / g.width
                val v = (o.y - g.top) / g.height
                if (u in 0f..1f && v in 0f..1f) vm.onTap(u, v)
            }
        },
    ) {
        val g = frameRect(size.width, size.height, ratio)
        val ring = 7.dp.toPx()
        val dot = 1.8.dp.toPx()
        val halo = Color.Black.copy(alpha = 0.4f)
        for (p in pins) {
            // Fade/scale in over the first few frames so new pins don't pop.
            val appear = (p.age / 6f).coerceIn(0f, 1f)
            val lead = if (p.age > 3) PIN_LEAD_SEC else 0f
            val c = Offset(g.left + (p.u + p.vu * lead) * g.width, g.top + (p.v + p.vv * lead) * g.height)
            val r = ring * (0.5f + 0.5f * appear)
            val white = Color.White.copy(alpha = appear)
            drawCircle(halo.copy(alpha = 0.4f * appear), r, c, style = Stroke(width = 3.6.dp.toPx()))
            drawCircle(white, r, c, style = Stroke(width = 1.6.dp.toPx()))
            drawCircle(halo.copy(alpha = 0.4f * appear), dot + 1.dp.toPx(), c)
            drawCircle(white, dot, c)
        }
    }
}
