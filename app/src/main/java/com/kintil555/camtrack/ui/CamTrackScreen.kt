package com.kintil555.camtrack.ui

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.util.Size
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface as M3Surface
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kintil555.camtrack.BuildConfig
import com.kintil555.camtrack.track.TrackExporter
import com.kintil555.camtrack.update.UpdateState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

@Composable
fun CamTrackApp(vm: CamTrackViewModel) {
    val ctx = LocalContext.current
    val activity = ctx as ComponentActivity
    val ui by vm.ui.collectAsStateWithLifecycle()
    val eng by vm.engine.state.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    val upd by vm.update.collectAsStateWithLifecycle()
    UpdateDialog(vm, upd)

    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    LaunchedEffect(Unit) {
        if (!granted) launcher.launch(Manifest.permission.CAMERA)
    }

    LaunchedEffect(ui.orientation) {
        activity.requestedOrientation = if (ui.orientation == Orientation.Portrait) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    LaunchedEffect(ui.message) {
        val msg = ui.message ?: return@LaunchedEffect
        val json = ui.lastJson
        val res = snack.showSnackbar(msg, actionLabel = if (json != null) "Share" else null)
        if (res == SnackbarResult.ActionPerformed && json != null) {
            TrackExporter.share(ctx, ui.lastVideo, json)
        }
        vm.consumeMessage()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        if (!granted) {
            Box(Modifier.fillMaxSize().padding(pad).padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Camera permission is required.", style = MaterialTheme.typography.titleMedium)
                    Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Grant permission") }
                }
            }
            return@Scaffold
        }

        val landscape = ui.orientation == Orientation.Landscape
        val ratio = if (landscape) 16f / 9f else 9f / 16f
        val viewfinder: @Composable (Modifier) -> Unit = { m ->
            Box(m, contentAlignment = Alignment.Center) {
                Box(Modifier.aspectRatio(ratio)) {
                    CameraLayer(vm, ui.orientation, Modifier.fillMaxSize())
                    PinOverlay(vm, eng.pins.map { it.u to it.v }, Modifier.fillMaxSize())
                }
            }
        }
        val controls: @Composable (Modifier) -> Unit = { m ->
            Controls(vm, ui, eng.pins.size, eng.fps, eng.recFrames, eng.recSeconds, m)
        }

        if (landscape) {
            Row(Modifier.fillMaxSize().padding(pad)) {
                viewfinder(Modifier.weight(1f).fillMaxSize())
                controls(Modifier.width(320.dp).fillMaxSize())
            }
        } else {
            Column(Modifier.fillMaxSize().padding(pad)) {
                viewfinder(Modifier.weight(1f).fillMaxWidth())
                controls(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun PinOverlay(vm: CamTrackViewModel, pins: List<Pair<Float, Float>>, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(
        modifier.pointerInput(Unit) {
            detectTapGestures { o -> vm.onTap(o.x / size.width, o.y / size.height) }
        },
    ) {
        val ring = 9.dp.toPx()
        val dot = 2.5.dp.toPx()
        val stroke = Stroke(width = 2.dp.toPx())
        for ((u, v) in pins) {
            val c = Offset(u * size.width, v * size.height)
            drawCircle(Color.Black.copy(alpha = 0.5f), ring + 1.dp.toPx(), c, style = Stroke(width = 4.dp.toPx()))
            drawCircle(color, ring, c, style = stroke)
            drawCircle(color, dot, c)
        }
    }
}

@Composable
private fun Controls(
    vm: CamTrackViewModel,
    ui: UiState,
    pinCount: Int,
    fps: Float,
    recFrames: Int,
    recSeconds: Float,
    modifier: Modifier,
) {
    val ctx = LocalContext.current
    M3Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val status = buildString {
                append("$pinCount pins · ${"%.0f".format(fps)} fps")
                if (ui.recording) append(" · REC ${"%.1f".format(recSeconds)}s · $recFrames fr")
                if (!ui.videoOk) append(" · tracks only (no video)")
            }
            Text(status, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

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
                "Tap video: add pin / tap a pin: remove",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(onClick = { vm.clearPins() }) {
                    Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("  Clear")
                }
                LargeFloatingActionButton(
                    onClick = { vm.toggleRecord(ctx) },
                    containerColor = MaterialTheme.colorScheme.error,
                ) {
                    Box(
                        Modifier
                            .size(28.dp)
                            .background(Color.White, if (ui.recording) RoundedCornerShape(4.dp) else CircleShape),
                    )
                }
                FilledTonalButton(
                    onClick = { ui.lastJson?.let { TrackExporter.share(ctx, ui.lastVideo, it) } },
                    enabled = ui.lastJson != null && !ui.recording,
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("  Share")
                }
            }

            TextButton(
                onClick = { vm.checkUpdate(silent = false) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("v${BuildConfig.VERSION_NAME} · Check for updates")
            }
        }
    }
}

@Composable
private fun UpdateDialog(vm: CamTrackViewModel, state: UpdateState) {
    val ctx = LocalContext.current
    when (state) {
        UpdateState.Idle -> Unit
        UpdateState.Checking -> AlertDialog(
            onDismissRequest = { vm.dismissUpdate() },
            confirmButton = {},
            title = { Text("Checking for updates") },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
        )
        UpdateState.UpToDate -> AlertDialog(
            onDismissRequest = { vm.dismissUpdate() },
            confirmButton = { TextButton(onClick = { vm.dismissUpdate() }) { Text("OK") } },
            title = { Text("Up to date") },
            text = { Text("You have the latest version (v${BuildConfig.VERSION_NAME}).") },
        )
        is UpdateState.Available -> AlertDialog(
            onDismissRequest = { vm.dismissUpdate() },
            confirmButton = { Button(onClick = { vm.downloadUpdate(ctx) }) { Text("Download") } },
            dismissButton = { TextButton(onClick = { vm.dismissUpdate() }) { Text("Later") } },
            title = { Text("Update ${state.info.tag}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Current: v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
                    if (state.info.notes.isNotBlank()) Text(state.info.notes.take(800))
                }
            },
        )
        is UpdateState.Downloading -> AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text("Downloading") },
            text = { LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth()) },
        )
        is UpdateState.Ready -> AlertDialog(
            onDismissRequest = { vm.dismissUpdate() },
            confirmButton = { Button(onClick = { vm.installUpdate(ctx) }) { Text("Install") } },
            dismissButton = { TextButton(onClick = { vm.dismissUpdate() }) { Text("Cancel") } },
            title = { Text("Ready to install") },
            text = { Text("If prompted, allow installs from CamTrack, go back, then tap Install again.") },
        )
        is UpdateState.Error -> AlertDialog(
            onDismissRequest = { vm.dismissUpdate() },
            confirmButton = { TextButton(onClick = { vm.dismissUpdate() }) { Text("OK") } },
            title = { Text("Update failed") },
            text = { Text(state.message) },
        )
    }
}

@Composable
private fun CameraLayer(vm: CamTrackViewModel, orientation: Orientation, modifier: Modifier) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember {
        PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
    LaunchedEffect(orientation) {
        bindCamera(ctx, owner, view, vm, orientation)
    }
}

private suspend fun awaitProvider(ctx: Context): ProcessCameraProvider = suspendCoroutine { cont ->
    val f = ProcessCameraProvider.getInstance(ctx)
    f.addListener({ cont.resume(f.get()) }, ContextCompat.getMainExecutor(ctx))
}

private suspend fun bindCamera(
    ctx: Context,
    owner: LifecycleOwner,
    view: PreviewView,
    vm: CamTrackViewModel,
    orientation: Orientation,
) {
    val provider = awaitProvider(ctx)
    val rot = if (orientation == Orientation.Portrait) Surface.ROTATION_0 else Surface.ROTATION_90
    val ratio = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY

    val preview = Preview.Builder()
        .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
        .setTargetRotation(rot)
        .build()
        .also { it.surfaceProvider = view.surfaceProvider }

    val analysis = ImageAnalysis.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(ratio)
                .setResolutionStrategy(
                    ResolutionStrategy(Size(640, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                )
                .build(),
        )
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .setTargetRotation(rot)
        .build()
        .also { it.setAnalyzer(vm.analysisExecutor, vm.engine) }

    val recorder = Recorder.Builder()
        .setQualitySelector(QualitySelector.fromOrderedList(listOf(Quality.HD, Quality.FHD, Quality.SD)))
        .build()
    val video = VideoCapture.Builder(recorder).setTargetRotation(rot).build()

    val selector = CameraSelector.DEFAULT_BACK_CAMERA
    provider.unbindAll()
    try {
        provider.bindToLifecycle(owner, selector, preview, analysis, video)
        vm.setVideoCapture(video)
    } catch (e: Exception) {
        // Device cannot run preview + analysis + video together: track only.
        provider.unbindAll()
        provider.bindToLifecycle(owner, selector, preview, analysis)
        vm.setVideoCapture(null)
    }
}
