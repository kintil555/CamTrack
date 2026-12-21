package com.kintil555.camtrack.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.util.Size
import android.view.Surface
import androidx.activity.ComponentActivity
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Session
import com.kintil555.camtrack.BuildConfig
import com.kintil555.camtrack.track.AddonExporter
import com.kintil555.camtrack.track.Project
import com.kintil555.camtrack.update.UpdateState
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Root: Home (projects / about + dock + add button) and the fullscreen Tracking screen. */
@Composable
fun CamTrackApp(vm: CamTrackViewModel) {
    val ctx = LocalContext.current
    val activity = ctx as ComponentActivity
    val ui by vm.ui.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    val upd by vm.update.collectAsStateWithLifecycle()
    var tracking by rememberSaveable { mutableStateOf(false) }
    var mocap by rememberSaveable { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Project?>(null) }

    UpdateDialog(vm, upd)

    LaunchedEffect(tracking, ui.orientation) {
        activity.requestedOrientation = if (tracking && ui.orientation == Orientation.Landscape) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    LaunchedEffect(ui.message) {
        val msg = ui.message ?: return@LaunchedEffect
        val json = ui.lastJson
        val addon = ui.addonUri
        val isAddon = ui.messageIsAddon && addon != null
        val canShare = !ui.plainMessage && (isAddon || json != null)
        val res = snack.showSnackbar(msg, actionLabel = if (canShare) "Share" else null)
        if (res == SnackbarResult.ActionPerformed) {
            if (isAddon) AddonExporter.share(ctx, addon!!) else json?.let { vm.shareLast(ctx, ui.platform) }
        }
        vm.consumeMessage()
    }

    if (ui.pickLastExport) {
        ExportPickerDialog(
            title = "Share last recording for…",
            onPick = { vm.shareLast(ctx, it) },
            onDismiss = { vm.dismissShareLast() },
        )
    }

    if (mocap) {
        MocapScreen(onClose = { mocap = false })
    } else if (tracking) {
        TrackingScreen(vm, ui, snack, onClose = {
            vm.clearPins()
            tracking = false
        })
    } else if (preview != null) {
        Preview3DScreen(preview!!, onClose = { preview = null })
    } else {
        HomeScreen(vm, snack, onAdd = { tracking = true }, onPreview = { preview = it }, onMocap = { mocap = true })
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
internal fun CameraLayer(vm: CamTrackViewModel, orientation: Orientation, modifier: Modifier) {
    val ctx = LocalContext.current
    // ARCore (visual-inertial pose) when available, CameraX tracking-only otherwise.
    var mode by remember { mutableStateOf<Any?>(null) } // null = deciding, Session = AR, false = CameraX
    LaunchedEffect(Unit) {
        var s: Session? = null
        for (i in 0 until 6) {
            val av = runCatching { ArCoreApk.getInstance().checkAvailability(ctx) }.getOrNull()
            if (av != null && av.isTransient) {
                kotlinx.coroutines.delay(200)
                continue
            }
            if (av == ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED || av == ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD) {
                runCatching { ArCoreApk.getInstance().requestInstall(ctx as ComponentActivity, true) }
            }
            s = createArSession(ctx)
            break
        }
        mode = s ?: false
    }
    when (val m = mode) {
        is Session -> ArLayer(vm, m, modifier)
        false -> CameraXLayer(vm, orientation, modifier)
        else -> Unit
    }
}

@Composable
private fun CameraXLayer(vm: CamTrackViewModel, orientation: Orientation, modifier: Modifier) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember {
        PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
    LaunchedEffect(orientation) {
        bindCamera(ctx, owner, view, vm, orientation)
    }
    DisposableEffect(Unit) {
        onDispose {
            vm.setVideoCapture(null)
            runCatching { ProcessCameraProvider.getInstance(ctx).get().unbindAll() }
        }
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
    vm.engine.attachSensors(ctx)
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
                    ResolutionStrategy(Size(960, 540), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                )
                .build(),
        )
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .setTargetRotation(rot)
        .build()
        .also { it.setAnalyzer(vm.analysisExecutor, vm.engine) }

    fun videoCase(q: QualitySelector): VideoCapture<Recorder> =
        VideoCapture.Builder(Recorder.Builder().setQualitySelector(q).build()).setTargetRotation(rot).build()

    val selector = CameraSelector.DEFAULT_BACK_CAMERA
    // Some phones cannot run preview + analysis + video at HD/FHD together: retry lower qualities
    // before giving up on video.
    val tries = listOf(
        QualitySelector.fromOrderedList(listOf(Quality.HD, Quality.FHD, Quality.SD)),
        QualitySelector.from(Quality.SD),
        QualitySelector.from(Quality.LOWEST),
    )
    for (q in tries) {
        provider.unbindAll()
        val video = videoCase(q)
        try {
            provider.bindToLifecycle(owner, selector, preview, analysis, video)
            vm.setVideoCapture(video)
            return
        } catch (e: Exception) {
            // try the next quality
        }
    }
    // Device cannot run preview + analysis + video together: track only.
    provider.unbindAll()
    provider.bindToLifecycle(owner, selector, preview, analysis)
    vm.setVideoCapture(null)
    vm.videoUnsupported()
}
