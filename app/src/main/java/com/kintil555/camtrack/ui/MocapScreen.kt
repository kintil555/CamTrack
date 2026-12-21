package com.kintil555.camtrack.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.Size
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kintil555.camtrack.mocap.Light
import com.kintil555.camtrack.mocap.MocapClip
import com.kintil555.camtrack.mocap.SK
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.delay

private val Glass = Color.Black.copy(alpha = 0.45f)

/** MediaPipe pose connections drawn on the live preview. */
private val CONNECTIONS = intArrayOf(
    11, 12, 11, 13, 13, 15, 12, 14, 14, 16, 11, 23, 12, 24, 23, 24,
    23, 25, 25, 27, 24, 26, 26, 28, 27, 31, 28, 32, 15, 17, 15, 19, 16, 18, 16, 20, 0, 7, 0, 8,
)

/** Beta motion capture: record a person, review/smooth the take, export BVH + JSON. */
@Composable
fun MocapScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val vm: MocapViewModel = viewModel()
    val ui by vm.ui.collectAsStateWithLifecycle()
    var intro by rememberSaveable { mutableStateOf(true) }

    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    BackHandler(enabled = ui.phase != MocapPhase.Recording && ui.phase != MocapPhase.Processing) {
        if (ui.phase == MocapPhase.Review) vm.discard() else onClose()
    }

    if (intro) {
        AlertDialog(
            onDismissRequest = { intro = false },
            title = { Text("Mocap (Beta)") },
            text = {
                Text(
                    "Records body motion with on-device pose detection, then reviews the take: it rebuilds " +
                        "missed frames, smooths jitter and exports a standard humanoid skeleton (BVH + JSON) " +
                        "you can retarget to any model.\n\n" +
                        "For best results:\n" +
                        "• Even light, not too bright and not too dim\n" +
                        "• Whole body in view, plain background, 2 to 3 m away\n" +
                        "• Fitted clothes, phone on a tripod\n" +
                        "• Face the camera at the start; avoid fast spins\n\n" +
                        "Hips translation is estimated from one camera, so treat it as approximate.",
                )
            },
            confirmButton = { TextButton(onClick = { intro = false }) { Text("Got it") } },
        )
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (!granted) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("Camera permission is required.", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Grant permission") }
                OutlinedButton(onClick = onClose) { Text("Back") }
            }
            return@Box
        }
        if (ui.phase == MocapPhase.Review && ui.clip != null) {
            ReviewPane(vm, ui, ui.clip!!, onClose = { vm.discard() })
        } else {
            CapturePane(vm, ui, onClose)
        }
    }

    ui.message?.let { msg ->
        AlertDialog(
            onDismissRequest = { vm.consumeMessage() },
            confirmButton = { TextButton(onClick = { vm.consumeMessage() }) { Text("OK") } },
            text = { Text(msg) },
        )
    }
}

// ---- capture -------------------------------------------------------------------------------------

@Composable
private fun BoxScope.CapturePane(vm: MocapViewModel, ui: MocapUi, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val live by vm.engine.live.collectAsStateWithLifecycle()
    val recording = ui.phase == MocapPhase.Recording
    val view = remember {
        PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())

    LaunchedEffect(ui.front) { bind(ctx, owner, view, vm, ui.front) }
    DisposableEffect(Unit) {
        onDispose { runCatching { ProcessCameraProvider.getInstance(ctx).get().unbindAll() } }
    }

    // Skeleton overlay.
    Canvas(Modifier.fillMaxSize()) {
        if (live.pts.size < 66) return@Canvas
        val g = frameRect(size.width, size.height, live.aspect)
        fun pt(i: Int): Offset {
            val x = if (ui.front) 1f - live.pts[i * 2] else live.pts[i * 2]
            return Offset(g.left + x * g.width, g.top + live.pts[i * 2 + 1] * g.height)
        }
        val line = if (recording) Color(0xFFFF5252) else Color(0xFF69F0AE)
        var c = 0
        while (c < CONNECTIONS.size) {
            val a = CONNECTIONS[c]
            val b = CONNECTIONS[c + 1]
            c += 2
            if (live.vis[a] < 0.5f || live.vis[b] < 0.5f) continue
            drawLine(line, pt(a), pt(b), strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
        }
        for (i in 0 until 33) {
            if (live.vis[i] < 0.5f) continue
            drawCircle(Color.White, 3.dp.toPx(), pt(i))
        }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(shape = CircleShape, color = Glass) {
            IconButton(onClick = onClose, enabled = !recording) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
        }
        Surface(shape = CircleShape, color = Glass) {
            Text(
                when {
                    recording -> "● REC  ${live.captured} frames"
                    !live.tracking -> "No body detected"
                    else -> "Body detected · ${"%.0f".format(live.fps)} fps"
                } + "  ·  BETA",
                Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Surface(shape = CircleShape, color = Glass) {
            IconButton(onClick = { vm.setFront(!ui.front) }, enabled = ui.phase == MocapPhase.Live) {
                Icon(Icons.Filled.Refresh, contentDescription = "Switch camera", tint = Color.White)
            }
        }
    }

    Column(
        Modifier
            .align(Alignment.BottomCenter)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(bottom = 24.dp, start = 16.dp, end = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val hint = when {
            ui.model is ModelState.Error -> null
            ui.model !is ModelState.Ready -> null
            live.light == Light.Dark -> "Too dark. Add light so the body is clearly visible."
            live.light == Light.Bright -> "Too bright. Reduce glare or backlight."
            !live.tracking && !recording -> "Step back until your whole body is in view."
            else -> null
        }
        if (hint != null) {
            Surface(shape = CircleShape, color = Glass) {
                Text(hint, Modifier.padding(horizontal = 14.dp, vertical = 6.dp), color = Color(0xFFFFD54F), style = MaterialTheme.typography.labelLarge)
            }
        }
        when (val m = ui.model) {
            is ModelState.Loading -> Surface(shape = CircleShape, color = Glass) {
                Text("Loading pose model…", Modifier.padding(horizontal = 14.dp, vertical = 6.dp), color = Color.White)
            }
            is ModelState.Downloading -> Surface(shape = MaterialTheme.shapes.large, color = Glass) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Downloading pose model (first use only)", color = Color.White, style = MaterialTheme.typography.labelLarge)
                    LinearProgressIndicator(progress = { m.progress }, Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            }
            is ModelState.Error -> Surface(shape = MaterialTheme.shapes.large, color = Glass) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(m.message, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    FilledTonalButton(onClick = { vm.prepareModel() }, Modifier.padding(top = 8.dp)) { Text("Retry") }
                }
            }
            ModelState.Ready -> Unit
        }
        if (ui.phase == MocapPhase.Processing) {
            Surface(shape = MaterialTheme.shapes.large, color = Glass) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Reviewing take: interpolating and smoothing…", color = Color.White)
                    LinearProgressIndicator(progress = { ui.progress }, Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            }
        } else {
            val ready = ui.model == ModelState.Ready
            Button(
                onClick = { vm.toggleRecord() },
                enabled = ready,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) { Text(if (recording) "Stop and review" else "Record") }
        }
    }
}

private suspend fun awaitProvider(ctx: android.content.Context): ProcessCameraProvider = suspendCoroutine { cont ->
    val f = ProcessCameraProvider.getInstance(ctx)
    f.addListener({ cont.resume(f.get()) }, ContextCompat.getMainExecutor(ctx))
}

private suspend fun bind(ctx: android.content.Context, owner: LifecycleOwner, view: PreviewView, vm: MocapViewModel, front: Boolean) {
    val provider = awaitProvider(ctx)
    val ratio = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
    val preview = Preview.Builder()
        .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
        .setTargetRotation(Surface.ROTATION_0)
        .build()
        .also { it.surfaceProvider = view.surfaceProvider }
    val analysis = ImageAnalysis.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(ratio)
                .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build(),
        )
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        .setTargetRotation(Surface.ROTATION_0)
        .build()
        .also { it.setAnalyzer(vm.engine.executor, vm.engine) }
    provider.unbindAll()
    provider.bindToLifecycle(
        owner,
        if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA,
        preview,
        analysis,
    )
}

/** Where the camera frame sits inside the view when it is scaled to fill (center-crop). */
private fun frameRect(sw: Float, sh: Float, ratio: Float): Rect {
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

// ---- review --------------------------------------------------------------------------------------

@Composable
private fun ReviewPane(vm: MocapViewModel, ui: MocapUi, clip: MocapClip, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var frame by remember(clip) { mutableIntStateOf(0) }
    var playing by remember(clip) { mutableStateOf(true) }
    var side by remember { mutableStateOf(false) }
    var showRaw by remember { mutableStateOf(true) }
    var smooth by remember(clip) { mutableFloatStateOf(ui.smoothing) }

    LaunchedEffect(playing, clip) {
        while (playing) {
            delay(1000L / clip.fps)
            frame = (frame + 1) % clip.frames
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Discard take", tint = Color.White)
            }
            Text("Review take · BETA", style = MaterialTheme.typography.titleLarge, color = Color.White)
        }

        Canvas(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF14161A), MaterialTheme.shapes.large),
        ) {
            val scale = minOf(size.width, size.height) / 2.0f
            val ox = size.width / 2f
            val oy = size.height * 0.5f
            fun draw(a: FloatArray, color: Color, width: Float) {
                val base = frame * SK.PV * 3
                var i = 0
                while (i < SK.BONES.size) {
                    val p = SK.BONES[i]
                    val q = SK.BONES[i + 1]
                    i += 2
                    val ax = if (side) a[base + p * 3 + 2] else a[base + p * 3]
                    val bx = if (side) a[base + q * 3 + 2] else a[base + q * 3]
                    drawLine(
                        color,
                        Offset(ox + ax * scale, oy - a[base + p * 3 + 1] * scale),
                        Offset(ox + bx * scale, oy - a[base + q * 3 + 1] * scale),
                        strokeWidth = width,
                        cap = StrokeCap.Round,
                    )
                }
            }
            if (showRaw) draw(clip.previewRaw, Color(0x88FF8A65), 2.dp.toPx())
            draw(clip.previewSmooth, Color(0xFF69F0AE), 4.dp.toPx())
        }

        Slider(
            value = frame.toFloat(),
            onValueChange = { frame = it.toInt().coerceIn(0, clip.frames - 1); playing = false },
            valueRange = 0f..(clip.frames - 1).coerceAtLeast(1).toFloat(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { playing = !playing }) { Text(if (playing) "Pause" else "Play") }
            OutlinedButton(onClick = { side = !side }) { Text(if (side) "Side view" else "Front view") }
            Text("Raw", color = Color.White, modifier = Modifier.padding(start = 4.dp))
            Switch(checked = showRaw, onCheckedChange = { showRaw = it })
        }

        val st = clip.stats
        Text(
            "%.1fs · %d fps · %d frames · %d%% rebuilt · jitter %.0f → %.0f m/s²".format(
                st.durationSec, clip.fps, clip.frames, (st.interpolated * 100).toInt(), st.jitterBefore, st.jitterAfter,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.75f),
        )

        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Smoothing ${(smooth * 100).toInt()}%", color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Slider(value = smooth, onValueChange = { smooth = it; vm.setSmoothing(it) })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Hips movement (estimated)", Modifier.weight(1f), color = Color.White)
                Switch(checked = ui.rootMotion, onCheckedChange = { vm.setRootMotion(it) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.solve() }) { Text("Re-run review") }
                Button(onClick = { vm.save() }) { Text("Save .bvh + .json") }
                FilledTonalButton(onClick = { vm.share(ctx) }, enabled = ui.saved.isNotEmpty()) { Text("Share") }
            }
            Text(
                "Rig: T-pose humanoid (Hips, Spine, Chest, Neck, Head, arms, legs; Unity/VRM bone names), " +
                    "centimeters, Y up, facing +Z. Import the BVH in Blender, Maya, Unity or Unreal and retarget to your model.",
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.6f),
            )
        }
    }
}
