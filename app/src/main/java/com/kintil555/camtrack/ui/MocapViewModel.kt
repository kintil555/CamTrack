package com.kintil555.camtrack.ui

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kintil555.camtrack.mocap.MocapClip
import com.kintil555.camtrack.mocap.MocapFormats
import com.kintil555.camtrack.mocap.MocapSettings
import com.kintil555.camtrack.mocap.MocapSolver
import com.kintil555.camtrack.mocap.PoseEngine
import com.kintil555.camtrack.mocap.PoseModel
import com.kintil555.camtrack.mocap.RawTake
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MocapPhase { Live, Recording, Processing, Review }

sealed interface ModelState {
    data object Loading : ModelState
    data class Downloading(val progress: Float) : ModelState
    data object Ready : ModelState
    data class Error(val message: String) : ModelState
}

data class MocapUi(
    val phase: MocapPhase = MocapPhase.Live,
    val model: ModelState = ModelState.Loading,
    val front: Boolean = false,
    val smoothing: Float = 0.6f,
    val rootMotion: Boolean = true,
    val progress: Float = 0f,
    val clip: MocapClip? = null,
    val message: String? = null,
    val saved: List<Uri> = emptyList(),
)

class MocapViewModel(app: Application) : AndroidViewModel(app) {

    val engine = PoseEngine(app.applicationContext)

    private val _ui = MutableStateFlow(MocapUi())
    val ui: StateFlow<MocapUi> = _ui

    private var take: RawTake? = null
    private var loading = false

    init {
        prepareModel()
    }

    fun prepareModel() {
        if (loading || _ui.value.model == ModelState.Ready) return
        loading = true
        _ui.update { it.copy(model = ModelState.Loading) }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    PoseModel.load(app) { p -> _ui.update { u -> u.copy(model = ModelState.Downloading(p)) } }
                }
            }
            loading = false
            res.onSuccess {
                engine.setModel(it)
                _ui.update { u -> u.copy(model = ModelState.Ready) }
            }.onFailure {
                _ui.update { u -> u.copy(model = ModelState.Error(it.message ?: "Model unavailable")) }
            }
        }
    }

    fun setFront(front: Boolean) {
        if (_ui.value.phase == MocapPhase.Live) _ui.update { it.copy(front = front) }
    }

    fun setSmoothing(v: Float) = _ui.update { it.copy(smoothing = v) }

    fun setRootMotion(on: Boolean) = _ui.update { it.copy(rootMotion = on) }

    fun consumeMessage() = _ui.update { it.copy(message = null) }

    fun toggleRecord() {
        val s = _ui.value
        if (s.model != ModelState.Ready) return
        when (s.phase) {
            MocapPhase.Live -> {
                engine.beginRecording()
                _ui.update { it.copy(phase = MocapPhase.Recording, saved = emptyList()) }
            }
            MocapPhase.Recording -> {
                take = engine.endRecording()
                solve()
            }
            else -> Unit
        }
    }

    /** Runs the review pass (re-run after changing smoothing). */
    fun solve() {
        val t = take ?: return
        val s = _ui.value
        _ui.update { it.copy(phase = MocapPhase.Processing, progress = 0f) }
        viewModelScope.launch {
            val clip = withContext(Dispatchers.Default) {
                runCatching {
                    MocapSolver.solve(
                        t,
                        MocapSettings(smoothing = s.smoothing, rootMotion = s.rootMotion),
                    ) { p -> _ui.update { u -> u.copy(progress = p) } }
                }.getOrNull()
            }
            if (clip == null) {
                _ui.update {
                    it.copy(
                        phase = MocapPhase.Live,
                        message = "Not enough clear body frames. Keep your whole body in view, in even light, and record a few seconds.",
                    )
                }
            } else {
                _ui.update { it.copy(phase = MocapPhase.Review, clip = clip, saved = emptyList()) }
            }
        }
    }

    fun discard() {
        take = null
        _ui.update { it.copy(phase = MocapPhase.Live, clip = null, saved = emptyList()) }
    }

    /** Writes BVH + JSON to Download/CamTrack/Mocap. */
    fun save(onDone: (List<Uri>) -> Unit = {}) {
        val clip = _ui.value.clip ?: return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val uris = withContext(Dispatchers.IO) {
                val name = "Mocap_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                listOfNotNull(
                    writeDownload(app, "$name.bvh", "application/octet-stream", MocapFormats.toBvh(clip)),
                    writeDownload(app, "$name.json", "application/json", MocapFormats.toJson(clip)),
                )
            }
            _ui.update {
                it.copy(
                    saved = uris,
                    message = if (uris.size == 2) "Saved .bvh + .json to Download/CamTrack/Mocap" else "Failed to save mocap files",
                )
            }
            onDone(uris)
        }
    }

    fun share(app: android.content.Context) {
        val uris = _ui.value.saved
        if (uris.isEmpty()) return
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        app.startActivity(Intent.createChooser(send, "Share mocap").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun writeDownload(app: android.content.Context, name: String, mime: String, text: String): Uri? = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CamTrack/Mocap")
        }
        val r = app.contentResolver
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
        val ok = r.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)); true } ?: false
        if (!ok) { runCatching { r.delete(uri, null, null) }; null } else uri
    }.getOrNull()

    override fun onCleared() {
        engine.close()
    }
}
