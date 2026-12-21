package com.kintil555.camtrack.ui

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaRecorder
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Display
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.kintil555.camtrack.track.ArMeta
import com.kintil555.camtrack.track.TrackerEngine
import com.kintil555.camtrack.track.UprightMap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/** Records the AR camera picture (what the screen shows) to a video file. */
interface VideoSink {
    /** Starts a recording; [video] false records tracking data only (no video file). */
    fun start(name: String, video: Boolean = true)
    fun stop(onDone: (Uri?) -> Unit)
}

/** Image pixels <-> upright video coordinates, using ARCore's display transform (center-crop to the view). */
private class ArMap : UprightMap {
    var frame: Frame? = null
    var vw = 1f
    var vh = 1f
    private val a = FloatArray(2)
    private val b = FloatArray(2)

    override fun toUp(x: Float, y: Float, out: FloatArray) {
        a[0] = x; a[1] = y
        frame?.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, a, Coordinates2d.VIEW, b)
        out[0] = b[0] / vw
        out[1] = b[1] / vh
    }

    override fun fromUp(u: Float, v: Float, out: FloatArray) {
        a[0] = u * vw; a[1] = v * vh
        frame?.transformCoordinates2d(Coordinates2d.VIEW, a, Coordinates2d.IMAGE_PIXELS, b)
        out[0] = b[0]
        out[1] = b[1]
    }
}

class ArRenderer(
    private val app: Context,
    private val session: Session,
    private val engine: TrackerEngine,
) : GLSurfaceView.Renderer, VideoSink {

    private var texId = 0
    private var prog = 0
    private var aPos = 0
    private var aUv = 0
    private val quad: FloatBuffer = buf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uvs: FloatBuffer = buf(FloatArray(8))
    private var viewW = 0
    private var viewH = 0
    private var geometryDirty = true
    private val map = ArMap()
    private val meta = ArMeta()
    private val main = Handler(Looper.getMainLooper())

    // Recording (touched on the GL thread; requests arrive from the UI thread)
    private val lock = Any()
    private var reqStart: String? = null
    private var reqStop: ((Uri?) -> Unit)? = null
    private var rec: MediaRecorder? = null
    private var recPfd: ParcelFileDescriptor? = null
    private var recUri: Uri? = null
    private var recSurface: EGLSurface? = null
    private var recW = 0
    private var recH = 0
    private var recT0 = 0L

    @Volatile private var wantVideo = true

    override fun start(name: String, video: Boolean) {
        synchronized(lock) {
            wantVideo = video
            reqStart = name
        }
    }

    override fun stop(onDone: (Uri?) -> Unit) {
        var neverStarted = false
        synchronized(lock) {
            if (reqStart != null && rec == null) {
                reqStart = null
                neverStarted = true
            } else {
                reqStop = onDone
            }
        }
        if (neverStarted) main.post { onDone(null) }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        session.setCameraTextureName(texId)
        prog = link(VS, FS)
        aPos = GLES20.glGetAttribLocation(prog, "aPos")
        aUv = GLES20.glGetAttribLocation(prog, "aUv")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width
        viewH = height
        GLES20.glViewport(0, 0, width, height)
        val dm = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
        session.setDisplayGeometry(rot, width, height)
        geometryDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (viewW == 0) return
        val frame = try {
            session.update()
        } catch (e: Exception) {
            return
        }
        if (frame.hasDisplayGeometryChanged() || geometryDirty) {
            quad.position(0)
            uvs.position(0)
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad,
                Coordinates2d.TEXTURE_NORMALIZED, uvs,
            )
            geometryDirty = false
        }
        if (frame.timestamp == 0L) return
        drawBackground()

        val cam = frame.camera
        meta.tracking = cam.trackingState == TrackingState.TRACKING
        val p = cam.pose
        meta.q[0] = p.qx(); meta.q[1] = p.qy(); meta.q[2] = p.qz(); meta.q[3] = p.qw()
        val d = cam.displayOrientedPose
        d.getTranslation(meta.disp, 0)
        d.getRotationQuaternion(meta.disp, 3)
        meta.depth = medianDepth(frame, cam)
        val ii = cam.imageIntrinsics
        meta.fx = ii.focalLength[0]
        meta.fy = ii.focalLength[1]
        meta.cx = ii.principalPoint[0]
        meta.cy = ii.principalPoint[1]

        map.frame = frame
        map.vw = viewW.toFloat()
        map.vh = viewH.toFloat()

        handleStart(frame)

        var img: android.media.Image? = null
        try {
            img = frame.acquireCameraImage()
            engine.processAr(img, frame.timestamp, map, meta)
        } catch (e: NotYetAvailableException) {
            // no CPU image yet
        } finally {
            img?.close()
        }

        if (rec != null) drawToRecorder(frame.timestamp)
        handleStop()
    }

    private val depthTmp = FloatArray(MAX_DEPTH_POINTS)

    /** Median distance along the view axis of ARCore's confident feature points, 0 when too few. */
    private fun medianDepth(frame: Frame, cam: com.google.ar.core.Camera): Float {
        val pc = try {
            frame.acquirePointCloud()
        } catch (e: Exception) {
            return 0f
        }
        try {
            val b = pc.points
            val total = b.remaining() / 4
            val fwd = cam.pose.zAxis // camera +Z (backwards) in world
            val t = cam.pose.translation
            var n = 0
            var i = 0
            while (i < total && n < MAX_DEPTH_POINTS) {
                val o = b.position() + i * 4
                if (b.get(o + 3) >= MIN_POINT_CONF) {
                    val d = -((b.get(o) - t[0]) * fwd[0] + (b.get(o + 1) - t[1]) * fwd[1] + (b.get(o + 2) - t[2]) * fwd[2])
                    if (d > 0.05f) depthTmp[n++] = d
                }
                i++
            }
            if (n < MIN_DEPTH_POINTS) return 0f
            java.util.Arrays.sort(depthTmp, 0, n)
            return depthTmp[n / 2]
        } finally {
            pc.release()
        }
    }

    private fun drawBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        quad.position(0)
        uvs.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uvs)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    // ---- recording -------------------------------------------------------------------

    private fun handleStart(frame: Frame) {
        val name: String
        synchronized(lock) {
            name = reqStart ?: return
            reqStart = null
        }
        // Field of view of the recorded frame (view crop), for the Blender camera.
        fovOf(frame)
        recT0 = frame.timestamp
        if (wantVideo && !startRecorder(name)) cleanupRecorder()
        engine.beginRecording() // first processed frame == this frame == video time 0
    }

    private fun fovOf(frame: Frame) {
        engine.fovH = angle(frame, 0f, viewH * 0.5f, viewW.toFloat(), viewH * 0.5f)
        engine.fovV = angle(frame, viewW * 0.5f, 0f, viewW * 0.5f, viewH.toFloat())
    }

    private fun angle(frame: Frame, x0: Float, y0: Float, x1: Float, y1: Float): Float {
        val a = floatArrayOf(x0, y0, x1, y1)
        val b = FloatArray(4)
        frame.transformCoordinates2d(Coordinates2d.VIEW, a, Coordinates2d.IMAGE_PIXELS, b)
        val ax = (b[0] - meta.cx) / meta.fx
        val ay = (b[1] - meta.cy) / meta.fy
        val bx = (b[2] - meta.cx) / meta.fx
        val by = (b[3] - meta.cy) / meta.fy
        val dot = ax * bx + ay * by + 1f
        val n = sqrt((ax * ax + ay * ay + 1f) * (bx * bx + by * by + 1f))
        return acos((dot / n).coerceIn(-1f, 1f))
    }

    private fun startRecorder(name: String): Boolean {
        return try {
            val scale = minOf(1f, 1920f / maxOf(viewW, viewH))
            recW = ((viewW * scale).toInt()) and 1.inv()
            recH = ((viewH * scale).toInt()) and 1.inv()
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CamTrack")
            }
            val uri = app.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return false
            recUri = uri
            val pfd = app.contentResolver.openFileDescriptor(uri, "w") ?: return false
            recPfd = pfd
            val mr = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else @Suppress("DEPRECATION") MediaRecorder()
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(pfd.fileDescriptor)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoSize(recW, recH)
            mr.setVideoFrameRate(30)
            mr.setVideoEncodingBitRate(14_000_000)
            mr.prepare()
            rec = mr

            val dpy = EGL14.eglGetCurrentDisplay()
            val ctx = EGL14.eglGetCurrentContext()
            val id = IntArray(1)
            EGL14.eglQueryContext(dpy, ctx, EGL14.EGL_CONFIG_ID, id, 0)
            val cfgs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val n = IntArray(1)
            EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_CONFIG_ID, id[0], EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
            val cfg = cfgs[0] ?: return false
            val es = EGL14.eglCreateWindowSurface(dpy, cfg, mr.surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (es == null || es == EGL14.EGL_NO_SURFACE) return false
            recSurface = es
            mr.start()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun drawToRecorder(ts: Long) {
        val es = recSurface ?: return
        val dpy = EGL14.eglGetCurrentDisplay()
        val ctx = EGL14.eglGetCurrentContext()
        val oldDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val oldRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        if (!EGL14.eglMakeCurrent(dpy, es, es, ctx)) return
        GLES20.glViewport(0, 0, recW, recH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawBackground()
        EGLExt.eglPresentationTimeANDROID(dpy, es, maxOf(ts - recT0, 0L))
        EGL14.eglSwapBuffers(dpy, es)
        EGL14.eglMakeCurrent(dpy, oldDraw, oldRead, ctx)
        GLES20.glViewport(0, 0, viewW, viewH)
    }

    private fun handleStop() {
        val cb: ((Uri?) -> Unit)
        synchronized(lock) {
            cb = reqStop ?: return
            reqStop = null
        }
        val uri = if (rec != null) recUri else null // tracking-only recording: no video file to clean up
        val ok = rec != null && finishRecorder()
        cleanupRecorder()
        if (!ok && uri != null) runCatching { app.contentResolver.delete(uri, null, null) }
        main.post { cb(if (ok) uri else null) }
    }

    private fun finishRecorder(): Boolean {
        val dpy = EGL14.eglGetCurrentDisplay()
        recSurface?.let { EGL14.eglDestroySurface(dpy, it) }
        recSurface = null
        return try {
            rec?.stop()
            true
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun cleanupRecorder() {
        recSurface?.let { EGL14.eglDestroySurface(EGL14.eglGetCurrentDisplay(), it) }
        recSurface = null
        runCatching { rec?.release() }
        rec = null
        runCatching { recPfd?.close() }
        recPfd = null
    }

    fun release() {
        synchronized(lock) { reqStart = null; reqStop = null }
    }

    companion object {
        private const val MAX_DEPTH_POINTS = 512
        private const val MIN_DEPTH_POINTS = 12
        private const val MIN_POINT_CONF = 0.4f
        private const val VS = "attribute vec4 aPos; attribute vec2 aUv; varying vec2 vUv;" +
            "void main(){ gl_Position = aPos; vUv = aUv; }"
        private const val FS = "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; varying vec2 vUv; uniform samplerExternalOES uTex;" +
            "void main(){ gl_FragColor = texture2D(uTex, vUv); }"

        private fun buf(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(a)
                position(0)
            }

        private fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }

        private fun link(vs: String, fs: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            return p
        }
    }
}

/**
 * Creates an ARCore session if ARCore is usable, else null (caller falls back to CameraX).
 * Tracking only needs the camera image and the motion pose: planes, light and depth are off.
 */
internal fun createArSession(ctx: Context): Session? {
    return try {
        if (ArCoreApk.getInstance().checkAvailability(ctx) != ArCoreApk.Availability.SUPPORTED_INSTALLED) return null
        val s = Session(ctx)
        val cfg = Config(s)
        cfg.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE)
        cfg.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED)
        cfg.setLightEstimationMode(Config.LightEstimationMode.DISABLED)
        cfg.setDepthMode(Config.DepthMode.DISABLED)
        s.configure(cfg)
        val filter = CameraConfigFilter(s).setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
        s.getSupportedCameraConfigs(filter).minByOrNull { abs(it.imageSize.width - 960) }?.let { s.setCameraConfig(it) }
        s
    } catch (e: Exception) {
        null
    }
}

@Composable
internal fun ArLayer(vm: CamTrackViewModel, session: Session, modifier: Modifier) {
    val owner = LocalLifecycleOwner.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val renderer = remember(session) { ArRenderer(ctx.applicationContext, session, vm.engine) }
    val glView = remember(session) {
        GLSurfaceView(ctx).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser { egl, display ->
                // Recordable config so the MediaRecorder surface is compatible with this context.
                val base = intArrayOf(
                    EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                    EGL10.EGL_ALPHA_SIZE, 8, EGL10.EGL_DEPTH_SIZE, 0, EGL10.EGL_RENDERABLE_TYPE, 4,
                )
                val cfg = arrayOfNulls<EGLConfig>(1)
                val n = IntArray(1)
                val rec = base + intArrayOf(0x3142, 1, EGL10.EGL_NONE) // EGL_RECORDABLE_ANDROID
                if (!egl.eglChooseConfig(display, rec, cfg, 1, n) || n[0] == 0) {
                    egl.eglChooseConfig(display, base + intArrayOf(EGL10.EGL_NONE), cfg, 1, n)
                }
                cfg[0]
            }
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
    }
    AndroidView(factory = { glView }, modifier = modifier)

    DisposableEffect(owner, session) {
        vm.setAr(renderer)
        vm.engine.attachSensors(ctx) // IMU stillness detection removes ARCore position drift
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> {
                    runCatching { session.resume() }
                    glView.onResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    glView.onPause()
                    runCatching { session.pause() }
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(obs)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            runCatching { session.resume() }
            glView.onResume()
        }
        onDispose {
            owner.lifecycle.removeObserver(obs)
            vm.setAr(null)
            vm.engine.detachSensors()
            renderer.release()
            glView.onPause()
            runCatching { session.pause() }
            runCatching { session.close() }
        }
    }
}
