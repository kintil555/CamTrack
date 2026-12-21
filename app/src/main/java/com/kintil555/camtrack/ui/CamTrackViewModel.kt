package com.kintil555.camtrack.ui

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kintil555.camtrack.BuildConfig
import com.kintil555.camtrack.track.AddonExporter
import com.kintil555.camtrack.track.ExportTarget
import com.kintil555.camtrack.track.PlatformExporter
import com.kintil555.camtrack.track.LocalShareServer
import com.kintil555.camtrack.track.Project
import com.kintil555.camtrack.track.ProjectRepo
import com.kintil555.camtrack.track.TrackExporter
import com.kintil555.camtrack.track.sharesVideo
import com.kintil555.camtrack.update.UpdateState
import com.kintil555.camtrack.update.Updater
import com.kintil555.camtrack.track.TrackerEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Orientation { Portrait, Landscape }

data class UiState(
    val orientation: Orientation = Orientation.Portrait,
    val recording: Boolean = false,
    val autoPins: Boolean = true,
    val maxPins: Int = 60,
    val videoOk: Boolean = true,
    val lastVideo: Uri? = null,
    val lastJson: Uri? = null,
    val message: String? = null,
    val messageIsAddon: Boolean = false,
    /** True: the message has no Share action (it is not about the last recording). */
    val plainMessage: Boolean = false,
    val addonUri: Uri? = null,
    val ar: Boolean = false,
    /** True while the platform picker for the last recording is open. */
    val pickLastExport: Boolean = false,
    /** Platform chosen when the project was created: Blender also records the video. */
    val platform: ExportTarget = ExportTarget.BLENDER,
)

class CamTrackViewModel : ViewModel() {

    val engine = TrackerEngine()
    val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private val _projects = MutableStateFlow<List<Project>>(emptyList())
    val projects: StateFlow<List<Project>> = _projects

    fun refreshProjects(ctx: Context) {
        val app = ctx.applicationContext
        viewModelScope.launch { _projects.value = withContext(Dispatchers.IO) { ProjectRepo.list(app) } }
    }

    fun deleteProject(ctx: Context, p: Project) {
        val app = ctx.applicationContext
        viewModelScope.launch {
            withContext(Dispatchers.IO) { ProjectRepo.delete(app, p) }
            refreshProjects(app)
        }
    }

    fun renameProject(ctx: Context, p: Project, name: String) {
        val app = ctx.applicationContext
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) { ProjectRepo.rename(app, p, name) }
            if (err != null) _ui.update { it.copy(message = err, plainMessage = true) }
            refreshProjects(app)
        }
    }

    private val _update = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val update: StateFlow<UpdateState> = _update

    init {
        checkUpdate(silent = true)
    }

    /** silent = startup check: only surfaces a dialog when a newer version exists. */
    fun checkUpdate(silent: Boolean) {
        val s = _update.value
        if (s is UpdateState.Checking || s is UpdateState.Downloading) return
        if (!silent) _update.value = UpdateState.Checking
        viewModelScope.launch {
            runCatching { Updater.fetchLatest() }
                .onSuccess { info ->
                    _update.value = when {
                        info != null && Updater.isNewer(info.version, BuildConfig.VERSION_NAME) ->
                            UpdateState.Available(info)
                        silent -> UpdateState.Idle
                        else -> UpdateState.UpToDate
                    }
                }
                .onFailure {
                    _update.value = if (silent) UpdateState.Idle else UpdateState.Error(it.message ?: "Network error")
                }
        }
    }

    fun downloadUpdate(ctx: Context) {
        val a = _update.value as? UpdateState.Available ?: return
        val app = ctx.applicationContext
        _update.value = UpdateState.Downloading(0f)
        viewModelScope.launch {
            runCatching { Updater.download(app, a.info) { p -> _update.value = UpdateState.Downloading(p) } }
                .onSuccess { _update.value = UpdateState.Ready(it) }
                .onFailure { _update.value = UpdateState.Error(it.message ?: "Download failed") }
        }
    }

    fun installUpdate(ctx: Context) {
        val r = _update.value as? UpdateState.Ready ?: return
        if (!Updater.signaturesMatch(ctx, r.file)) {
            _update.value = UpdateState.Error(
                "This update is signed with a different key than the installed app, so Android " +
                    "refuses it. Uninstall CamTrack once and install the new version; later updates " +
                    "will install normally.",
            )
            return
        }
        Updater.install(ctx, r.file)
    }

    fun dismissUpdate() {
        if (_update.value !is UpdateState.Downloading) _update.value = UpdateState.Idle
    }

    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var currentName = ""
    private var currentOrientation = Orientation.Portrait

    private var ar: VideoSink? = null

    fun setAr(s: VideoSink?) {
        ar = s
        _ui.update { it.copy(ar = s != null, videoOk = s != null || videoCapture != null) }
    }

    /** Tells the user the phone cannot record video together with tracking. */
    fun videoUnsupported() {
        _ui.update { it.copy(message = "This phone cannot record video while tracking. Tracking data only.", plainMessage = true) }
    }

    fun setVideoCapture(vc: VideoCapture<Recorder>?) {
        videoCapture = vc
        _ui.update { it.copy(videoOk = vc != null) }
    }

    /** Platform the new project is for. Blender records video too (for VFX/CGI); the others get camera data only. */
    fun setPlatform(t: ExportTarget) {
        if (_ui.value.recording) return
        _ui.update { it.copy(platform = t) }
    }

    fun setOrientation(o: Orientation) {
        if (_ui.value.recording) return
        _ui.update { it.copy(orientation = o) }
    }

    fun setAutoPins(on: Boolean) {
        engine.autoPins = on
        _ui.update { it.copy(autoPins = on) }
    }

    fun setMaxPins(n: Int) {
        engine.maxPins = n
        _ui.update { it.copy(maxPins = n) }
    }

    fun clearPins() = engine.clear()

    fun onTap(u: Float, v: Float) = engine.tap(u, v)

    fun consumeMessage() = _ui.update { it.copy(message = null, messageIsAddon = false, plainMessage = false) }

    fun askShareLast() = _ui.update { it.copy(pickLastExport = true) }

    fun dismissShareLast() = _ui.update { it.copy(pickLastExport = false) }

    /** Shares the last recording in the format of [target]. */
    fun shareLast(ctx: Context, target: ExportTarget) {
        val s = _ui.value
        val json = s.lastJson
        _ui.update { it.copy(pickLastExport = false) }
        if (json != null) exportShare(ctx, target, json, s.lastVideo, null)
    }

    /** Opens the share sheet with the recording converted for [target] (Blender shares the JSON and video as is). */
    fun exportShare(ctx: Context, target: ExportTarget, json: Uri, video: Uri?, name: String?) {
        val app = ctx.applicationContext
        if (target == ExportTarget.BLENDER) {
            TrackExporter.share(app, video, json)
            return
        }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                PlatformExporter.exportToDownloads(app, target, json, name ?: PlatformExporter.projectName(app, json))
            }
            val file = res.uri
            if (file != null) {
                PlatformExporter.share(app, target, file)
                res.note?.let { n -> _ui.update { it.copy(message = n, plainMessage = true) } }
            } else {
                _ui.update { it.copy(message = res.error ?: "Export failed", plainMessage = true) }
            }
        }
    }

    /** Saves a project for [target] to Download/Exports/CamTrack. */
    fun exportSave(ctx: Context, target: ExportTarget, p: Project) {
        if (target == ExportTarget.BLENDER) {
            saveToDownloads(ctx, p)
            return
        }
        val app = ctx.applicationContext
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                PlatformExporter.exportToDownloads(app, target, p.json, p.name)
            }
            _ui.update {
                it.copy(
                    message = if (res.uri != null) {
                        "Saved ${res.fileName} to Download/Exports/CamTrack" + (res.note?.let { n -> ". $n" } ?: "")
                    } else (res.error ?: "Export failed"),
                    plainMessage = true,
                )
            }
        }
    }

    /** Copies a project (json + video) to Download/Exports/CamTrack. */
    fun saveToDownloads(ctx: Context, p: Project) {
        val app = ctx.applicationContext
        viewModelScope.launch {
            val n = withContext(Dispatchers.IO) { TrackExporter.saveToDownloads(app, p) }
            _ui.update {
                it.copy(
                    message = if (n > 0) "Saved $n file(s) to Download/Exports/CamTrack" else "Failed to save to Downloads",
                    plainMessage = true,
                )
            }
        }
    }

    private var server: LocalShareServer? = null
    private var serverStarting = false
    private val _wifi = MutableStateFlow<List<String>?>(null)

    /** Addresses of the running Wi-Fi share server, or null when it is off. */
    val wifi: StateFlow<List<String>?> = _wifi

    fun startWifi(ctx: Context) {
        if (server != null || serverStarting) return
        serverStarting = true
        val app = ctx.applicationContext
        val list = _projects.value
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val ips = LocalShareServer.localIps()
                    check(ips.isNotEmpty()) { "no network" }
                    val s = LocalShareServer(app.contentResolver, list)
                    val port = s.start()
                    s to ips.map { "http://$it:$port/${s.token}/" }
                }
            }
            serverStarting = false
            res.onSuccess { (s, urls) ->
                server = s
                _wifi.value = urls
            }.onFailure {
                _ui.update { u ->
                    u.copy(message = "Connect to Wi-Fi or turn on the hotspot first", plainMessage = true)
                }
            }
        }
    }

    fun stopWifi() {
        server?.stop()
        server = null
        _wifi.value = null
    }

    /** Builds the Blender add-on zip and saves it to Downloads/CamTrack. */
    fun saveAddon(ctx: Context) {
        val app = ctx.applicationContext
        viewModelScope.launch {
            val uri = withContext(Dispatchers.IO) { runCatching { AddonExporter.save(app) }.getOrNull() }
            _ui.update {
                it.copy(
                    addonUri = uri ?: it.addonUri,
                    message = if (uri != null) "Saved ${AddonExporter.ZIP_NAME} to Downloads/CamTrack" else "Failed to save add-on",
                    messageIsAddon = uri != null,
                )
            }
        }
    }

    fun toggleRecord(ctx: Context) {
        if (_ui.value.recording) {
            val a = ar
            if (a != null) {
                val app = ctx.applicationContext
                a.stop { uri -> finish(app, uri) }
                return
            }
            val r = recording
            if (r != null) r.stop() else finish(ctx.applicationContext, null)
            return
        }
        val app = ctx.applicationContext
        currentName = "CamTrack_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        currentOrientation = _ui.value.orientation
        _ui.update { it.copy(recording = true, lastVideo = null, lastJson = null) }

        val withVideo = _ui.value.platform.sharesVideo
        val a = ar
        if (a != null) {
            a.start(currentName, withVideo)
            return
        }
        val vc = if (withVideo) videoCapture else null
        if (vc == null) {
            engine.beginRecording()
            return
        }
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, currentName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CamTrack")
        }
        val opts = MediaStoreOutputOptions.Builder(
            app.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ).setContentValues(cv).build()

        recording = vc.output.prepareRecording(app, opts)
            .start(ContextCompat.getMainExecutor(app)) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> engine.beginRecording()
                    is VideoRecordEvent.Finalize -> {
                        recording = null
                        if (event.hasError()) {
                            _ui.update { it.copy(message = "Video error ${event.error}") }
                        }
                        val uri = if (event.hasError()) null else event.outputResults.outputUri
                        finish(app, uri)
                    }
                    else -> Unit
                }
            }
    }

    private fun finish(app: Context, video: Uri?) {
        val snap = engine.endRecording()
        val name = currentName
        val orientation = currentOrientation
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                val json = TrackExporter.toJson(
                    snap,
                    if (video != null) "$name.mp4" else null,
                    if (orientation == Orientation.Portrait) "portrait" else "landscape",
                )
                TrackExporter.saveJson(app, name, json)
            }
            _ui.update {
                it.copy(
                    recording = false,
                    lastVideo = video,
                    lastJson = saved,
                    message = if (saved != null) {
                        "Saved ${snap.tracks.size} tracks, ${snap.frames} frames"
                    } else {
                        "Failed to save JSON"
                    },
                )
            }
            refreshProjects(app)
        }
    }

    override fun onCleared() {
        stopWifi()
        recording?.stop()
        engine.detachSensors()
        analysisExecutor.shutdown()
    }
}
