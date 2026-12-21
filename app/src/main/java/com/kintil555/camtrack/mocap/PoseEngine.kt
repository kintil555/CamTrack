package com.kintil555.camtrack.mocap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Light { Ok, Dark, Bright }

/** What the camera preview overlay shows. */
class LivePose(
    /** 33 x (x, y) normalized in the upright frame. */
    val pts: FloatArray = FloatArray(0),
    val vis: FloatArray = FloatArray(0),
    val tracking: Boolean = false,
    val fps: Float = 0f,
    /** upright frame width / height */
    val aspect: Float = 9f / 16f,
    val light: Light = Light.Ok,
    val captured: Int = 0,
)

/**
 * Runs MediaPipe Pose Landmarker on camera frames (VIDEO mode, single thread) and keeps every
 * detected pose while recording. The landmarker is created on the analysis thread because the
 * GPU delegate must be used on the thread that created it.
 */
class PoseEngine(private val app: Context) : ImageAnalysis.Analyzer {

    val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private val _live = MutableStateFlow(LivePose())
    val live: StateFlow<LivePose> = _live

    @Volatile private var model: ByteBuffer? = null
    private var landmarker: PoseLandmarker? = null
    private var useGpu = true
    private var lastTs = -1L
    private var lastWall = 0L
    private var fpsEma = 0f

    private val lock = Any()
    private val frames = ArrayList<RawFrame>()
    @Volatile private var recording = false
    private var aspect = 9f / 16f

    fun setModel(buf: ByteBuffer) {
        model = buf
    }

    fun beginRecording() {
        synchronized(lock) { frames.clear() }
        recording = true
    }

    /** Stops recording and returns what was captured. */
    fun endRecording(): RawTake {
        recording = false
        return synchronized(lock) { RawTake(ArrayList(frames), aspect) }
    }

    fun close() {
        executor.execute {
            runCatching { landmarker?.close() }
            landmarker = null
        }
        executor.shutdown()
    }

    override fun analyze(image: ImageProxy) {
        try {
            process(image)
        } catch (t: Throwable) {
            Log.w(TAG, "pose frame failed", t)
            if (useGpu) {
                // GPU delegate can fail on some devices: rebuild on CPU.
                useGpu = false
                runCatching { landmarker?.close() }
                landmarker = null
            }
        } finally {
            image.close()
        }
    }

    private fun build(buf: ByteBuffer, gpu: Boolean): PoseLandmarker {
        val base = BaseOptions.builder()
            .setModelAssetBuffer(buf.duplicate())
            .setDelegate(if (gpu) Delegate.GPU else Delegate.CPU)
            .build()
        val opts = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.VIDEO)
            .setNumPoses(1)
            .setMinPoseDetectionConfidence(0.5f)
            .setMinPosePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .build()
        return PoseLandmarker.createFromOptions(app, opts)
    }

    private fun process(image: ImageProxy) {
        val buf = model ?: return
        val lm = landmarker ?: build(buf, useGpu).also { landmarker = it }

        val src = image.toBitmap()
        val rot = image.imageInfo.rotationDegrees
        val bmp = if (rot == 0) src else Bitmap.createBitmap(
            src, 0, 0, src.width, src.height, Matrix().apply { postRotate(rot.toFloat()) }, false,
        )
        val light = measureLight(bmp)
        aspect = bmp.width.toFloat() / bmp.height

        val ts = maxOf(lastTs + 1, image.imageInfo.timestamp / 1_000_000L)
        lastTs = ts
        val result = lm.detectForVideo(BitmapImageBuilder(bmp).build(), ts)

        val now = System.nanoTime()
        if (lastWall != 0L) {
            val inst = 1e9f / (now - lastWall).coerceAtLeast(1L)
            fpsEma = if (fpsEma == 0f) inst else fpsEma * 0.9f + inst * 0.1f
        }
        lastWall = now

        val raw = extract(result, ts)
        if (raw != null && recording) {
            synchronized(lock) { frames.add(raw) }
        }
        val count = synchronized(lock) { frames.size }
        _live.value = if (raw == null) {
            LivePose(tracking = false, fps = fpsEma, aspect = aspect, light = light, captured = count)
        } else {
            LivePose(raw.img, raw.vis, true, fpsEma, aspect, light, count)
        }
    }

    private fun extract(r: PoseLandmarkerResult, ts: Long): RawFrame? {
        if (r.landmarks().isEmpty() || r.worldLandmarks().isEmpty()) return null
        val img = r.landmarks()[0]
        val world = r.worldLandmarks()[0]
        if (img.size < LM.COUNT || world.size < LM.COUNT) return null
        val w = FloatArray(LM.COUNT * 3)
        val v = FloatArray(LM.COUNT)
        val p = FloatArray(LM.COUNT * 2)
        for (i in 0 until LM.COUNT) {
            w[i * 3] = world[i].x()
            w[i * 3 + 1] = world[i].y()
            w[i * 3 + 2] = world[i].z()
            p[i * 2] = img[i].x()
            p[i * 2 + 1] = img[i].y()
            v[i] = minOf(img[i].visibility().orElse(0f), img[i].presence().orElse(1f))
        }
        return RawFrame(ts, w, v, p)
    }

    /** Mean luma on a coarse grid; too dark or too bright hurts detection. */
    private fun measureLight(b: Bitmap): Light {
        var sum = 0L
        var n = 0
        val sx = maxOf(1, b.width / 16)
        val sy = maxOf(1, b.height / 16)
        var y = sy / 2
        while (y < b.height) {
            var x = sx / 2
            while (x < b.width) {
                val c = b.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val bl = c and 0xFF
                sum += (r * 299 + g * 587 + bl * 114) / 1000
                n++
                x += sx
            }
            y += sy
        }
        val mean = if (n == 0) 128 else (sum / n).toInt()
        return when {
            mean < 45 -> Light.Dark
            mean > 210 -> Light.Bright
            else -> Light.Ok
        }
    }

    private companion object {
        const val TAG = "PoseEngine"
    }
}
