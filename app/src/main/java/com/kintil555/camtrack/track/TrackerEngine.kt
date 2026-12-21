package com.kintil555.camtrack.track

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Pin position in upright (display) coordinates, normalized 0..1, origin top-left.
 * [vu]/[vv] are velocity in normalized units per second, [age] counts analyzed frames.
 */
data class Pin(
    val id: Int,
    val u: Float,
    val v: Float,
    val vu: Float = 0f,
    val vv: Float = 0f,
    val age: Int = 0,
)

data class EngineState(
    val pins: List<Pin> = emptyList(),
    val fps: Float = 0f,
    val recFrames: Int = 0,
    val recSeconds: Float = 0f,
)

/** One tracked pin over time. Coordinates are upright normalized, origin top-left. */
class TrackData(val id: Int) {
    var t = FloatArray(128)
    var x = FloatArray(128)
    var y = FloatArray(128)
    var n = 0

    fun add(time: Float, u: Float, v: Float) {
        if (n == t.size) {
            t = t.copyOf(n * 2)
            x = x.copyOf(n * 2)
            y = y.copyOf(n * 2)
        }
        t[n] = time
        x[n] = u
        y[n] = v
        n++
    }
}

class SessionSnapshot(
    val tracks: List<TrackData>,
    val frames: Int,
    val duration: Float,
    val fps: Float,
    /** Camera orientation per analyzed frame: times and world<-camera quaternions (w,x,y,z), upright image axes. */
    val rotT: FloatArray = FloatArray(0),
    val rotQ: FloatArray = FloatArray(0),
    val geometry: CameraGeometry? = null,
    /** ARCore: display-oriented camera pose per frame, 7 floats each (tx,ty,tz,qx,qy,qz,qw), world y-up. */
    val poseT: FloatArray = FloatArray(0),
    val poseV: FloatArray = FloatArray(0),
    val fovH: Float = 0f, // radians, of the recorded (upright) video frame
    val fovV: Float = 0f,
)

/** Conversion between analysis-image pixels and upright video coordinates (0..1, origin top-left). */
interface UprightMap {
    fun toUp(x: Float, y: Float, out: FloatArray)
    fun fromUp(u: Float, v: Float, out: FloatArray)
}

class RotMap : UprightMap {
    private var w = 1
    private var h = 1
    private var rot = 0
    fun set(w: Int, h: Int, rot: Int) {
        this.w = w; this.h = h; this.rot = rot
    }
    override fun toUp(x: Float, y: Float, out: FloatArray) {
        val (u, v) = TrackerEngine.toUpright(x, y, w, h, rot)
        out[0] = u; out[1] = v
    }
    override fun fromUp(u: Float, v: Float, out: FloatArray) {
        val (x, y) = TrackerEngine.fromUpright(u, v, w, h, rot)
        out[0] = x; out[1] = y
    }
}

/** Per-frame ARCore data handed to the engine. */
class ArMeta {
    var tracking = false
    val q = FloatArray(4) // sensor-frame camera orientation x,y,z,w (OpenGL camera axes)
    val disp = FloatArray(7) // display-oriented pose: tx,ty,tz,qx,qy,qz,qw
    var depth = 0f // median camera-space depth of ARCore's feature points (m), 0 = unknown
    var fx = 1f
    var fy = 1f
    var cx = 0f
    var cy = 0f
}

class TrackerEngine : ImageAnalysis.Analyzer {

    /**
     * x/y: tracked position (buffer px). It is shown and recorded as is: every frame is
     * locked to the anchor patch at sub-pixel level, so there is no lagging display filter.
     */
    private class P(val id: Int, var x: Float, var y: Float) {
        var anchor: LkTracker.Anchor? = null
        var sinceAnchor = 0
        var vx = 0f // px per frame, damped, fallback initial guess when no global model exists
        var vy = 0f
        var sx = 0f // px per second, smoothed, only used to lead the overlay
        var sy = 0f
        var age = 0
        var lost = 0 // >0: not measured, position is predicted by the global motion model
        var cx = 0f // LK candidate for this frame (valid when hasCand)
        var cy = 0f
        var cRel = 0f
        var hasCand = false
    }

    private sealed interface Cmd {
        data class Tap(val u: Float, val v: Float) : Cmd
        data object Clear : Cmd
    }

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state

    @Volatile var autoPins: Boolean = true
    @Volatile var maxPins: Int = 60

    private val cmds = ConcurrentLinkedQueue<Cmd>()
    private val lk = LkTracker()
    private var prev = Pyramid(LEVELS)
    private var cur = Pyramid(LEVELS)
    private var havePrev = false
    private var lastW = 0
    private var lastH = 0
    private var lastRot = -1
    private val pins = ArrayList<P>()
    private var nextId = 1
    private var frameIdx = 0
    private var lastTs = 0L
    private var prevTsForDt = 0L
    private var fpsEma = 0f

    // Sensor fusion: gyro orientation seeds LK and coasts pins through blur.
    private var motion: MotionSensor? = null
    @Volatile private var geom: CameraGeometry? = null
    private val qTmp = FloatArray(4)
    private val rwd = FloatArray(9)
    private var rCur = FloatArray(9)
    private var rPrev = FloatArray(9)
    private val relRot = FloatArray(9)
    private val rzT = FloatArray(9)
    private val rUp = FloatArray(9)
    private val qUp = FloatArray(4)
    private val pr = FloatArray(2)
    private var curRotOk = false
    private var prevRotOk = false
    private var relOk = false
    private var fpx = 1f
    private var gyroScore = 0 // >= GYRO_ON: gyro prediction has been agreeing with the image measurement
    private var rotT = FloatArray(256)
    private var rotQ = FloatArray(1024)
    private var rotN = 0
    private val rotMap = RotMap()
    private val uv = FloatArray(2)
    private var pcx = 0f
    private var pcy = 0f
    private var curMeta: ArMeta? = null
    private var poseT = FloatArray(256)
    private var poseV = FloatArray(256 * 7)
    private var poseN = 0

    /** Hold the recorded position while the phone is provably still (removes ARCore drift). */
    @Volatile var driftCorrection = true

    /** Also correct vertical drift while moving, by checking ARCore's motion against the image parallax. */
    @Volatile var visualFusion = true
    private var zVis = 0f // smoothed per-frame vertical drift estimate, metres
    private val zOff = FloatArray(3) // ARCore position drift removed from recorded samples
    private val zHold = FloatArray(3)
    private var zStill = 0 // consecutive still frames
    private var zHolding = false
    @Volatile var fovH = 0f
    @Volatile var fovV = 0f

    // Global (camera) motion: similarity q = a*p + b, a = ar + i*ai. m* = this step, l* = last step.
    private var mAr = 1f
    private var mAi = 0f
    private var mBx = 0f
    private var mBy = 0f
    private var mOk = false
    private var lAr = 1f
    private var lAi = 0f
    private var lBx = 0f
    private var lBy = 0f
    private var lOk = false
    private var lastDt = 1f / 30f
    private var rng = 0x2545F491
    private var sx = FloatArray(128)
    private var sy = FloatArray(128)
    private var tx = FloatArray(128)
    private var ty = FloatArray(128)

    private val lock = Any()
    private var recordPending = false
    private var recording = false
    private var t0 = 0L
    private var recFrames = 0
    private var recSeconds = 0f
    private var session = LinkedHashMap<Int, TrackData>()

    /** Starts IMU fusion and reads the camera's physical data. Safe to call repeatedly. */
    fun attachSensors(ctx: android.content.Context) {
        val app = ctx.applicationContext
        if (geom == null) geom = CameraGeometry.query(app)
        if (motion == null) motion = MotionSensor(app)
        motion?.start()
    }

    fun detachSensors() {
        motion?.stop()
        motion = null
    }

    fun tap(u: Float, v: Float) {
        cmds.add(Cmd.Tap(u, v))
    }

    fun clear() {
        cmds.add(Cmd.Clear)
    }

    /** Next analyzed frame becomes time 0 of a new recording. */
    fun beginRecording() {
        synchronized(lock) {
            session = LinkedHashMap()
            recFrames = 0
            recSeconds = 0f
            rotN = 0
            poseN = 0
            java.util.Arrays.fill(zOff, 0f)
            zStill = 0
            zHolding = false
            zVis = 0f
            recordPending = true
            recording = true
        }
    }

    fun endRecording(): SessionSnapshot {
        synchronized(lock) {
            recording = false
            recordPending = false
            val fps = if (recSeconds > 0f) recFrames / recSeconds else 0f
            // A gap is "pin was lost", not "phone is slow": scale it with the real frame interval.
            val gap = maxOf(SEG_GAP, 4f * recSeconds / maxOf(recFrames - 1, 1))
            return SessionSnapshot(
                session.values.filter { it.n >= 2 }.onEach { smooth(it, gap) },
                recFrames,
                recSeconds,
                fps,
                rotT.copyOf(rotN),
                rotQ.copyOf(rotN * 4),
                geom,
                poseT.copyOf(poseN),
                poseV.copyOf(poseN * 7),
                fovH,
                fovV,
            )
        }
    }

    /**
     * Zero-phase 3-tap [1 2 1]/4 smoothing of a finished track: removes the last sub-pixel
     * tracking noise without lag or flattening real motion. Runs per contiguous segment;
     * segments break at gaps longer than [gap] seconds.
     */
    private fun smooth(td: TrackData, gap: Float) {
        var a = 0
        while (a < td.n) {
            var b = a + 1
            while (b < td.n && td.t[b] - td.t[b - 1] <= gap) b++
            if (b - a >= 3) {
                td.x = smoothSeg(td.x, a, b)
                td.y = smoothSeg(td.y, a, b)
            }
            a = b
        }
    }

    private fun smoothSeg(src: FloatArray, a: Int, b: Int): FloatArray {
        val out = src.copyOf()
        for (i in a until b) {
            val m1 = src[maxOf(i - 1, a)]
            val p1 = src[minOf(i + 1, b - 1)]
            out[i] = (m1 + 2f * src[i] + p1) * 0.25f
        }
        return out
    }

    override fun analyze(image: ImageProxy) {
        try {
            process(image)
        } finally {
            image.close()
        }
    }

    private fun process(image: ImageProxy) {
        val plane = image.planes[0]
        val rot = image.imageInfo.rotationDegrees
        rotMap.set(image.width, image.height, rot)
        core(plane.buffer, plane.rowStride, plane.pixelStride, image.width, image.height, rot,
            image.imageInfo.timestamp, rotMap, null)
    }

    /** ARCore path: [img] is the CPU YUV image; [map] converts image px <-> upright video coords. */
    fun processAr(img: android.media.Image, ts: Long, map: UprightMap, meta: ArMeta) {
        val plane = img.planes[0]
        core(plane.buffer, plane.rowStride, plane.pixelStride, img.width, img.height, 0, ts, map, meta)
    }

    private fun core(
        buf: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int,
        rot: Int,
        ts: Long,
        map: UprightMap,
        meta: ArMeta?,
    ) {
        curMeta = meta

        if (w != lastW || h != lastH || rot != lastRot) {
            lastW = w
            lastH = h
            lastRot = rot
            pins.clear()
            havePrev = false
            prevRotOk = false
            gyroScore = 0
            lOk = false
            mOk = false
        }
        prev.ensure(w, h)
        cur.ensure(w, h)
        cur.fillFromY(buf, rowStride, pixelStride)

        if (lastTs != 0L && ts > lastTs) {
            val inst = 1e9f / (ts - lastTs)
            fpsEma = if (fpsEma == 0f) inst else fpsEma * 0.9f + inst * 0.1f
        }
        lastTs = ts

        drainCommands(w, h, map)
        updateRotation(ts, w, h)

        val dt = if (prevTsForDt != 0L && ts > prevTsForDt) (ts - prevTsForDt) / 1e9f else 1f / 30f
        prevTsForDt = ts

        if (havePrev && pins.isNotEmpty()) trackAll(dt, w, h)

        val cap = maxPins
        while (pins.size > cap) pins.removeAt(pins.size - 1)
        // Refill fast while the pin set is thin, lazily once it is healthy.
        val every = if (pins.size < cap * 6 / 10) 2 else 8
        if (autoPins && pins.size < cap && (pins.isEmpty() || frameIdx % every == 0)) {
            val ex = FloatArray(pins.size * 2)
            pins.forEachIndexed { i, p ->
                ex[2 * i] = p.x
                ex[2 * i + 1] = p.y
            }
            val found = lk.detect(cur, ex, pins.size, cap - pins.size)
            var i = 0
            while (i < found.size) {
                pins.add(newPin(found[i], found[i + 1]))
                i += 2
            }
        }

        // Display and recording both use the anchored position of this exact frame: no filter
        // lag, so a pin stays glued to its feature. Velocity only leads the overlay.
        val upright = pins.map { p ->
            map.toUp(p.x, p.y, uv)
            val u = uv[0]
            val v = uv[1]
            map.toUp(p.x + p.sx * VEL_PROBE, p.y + p.sy * VEL_PROBE, uv)
            val u2 = uv[0]
            val v2 = uv[1]
            p.age++
            Pin(p.id, u, v, (u2 - u) / VEL_PROBE, (v2 - v) / VEL_PROBE, p.age)
        }

        var rf = 0
        var rs = 0f
        synchronized(lock) {
            if (recording) {
                if (recordPending) {
                    t0 = ts
                    recordPending = false
                }
                val t = (ts - t0) / 1e9f
                for (p in pins) {
                    if (p.lost > 0) continue // predicted, not measured: leave a gap
                    map.toUp(p.x, p.y, uv)
                    session.getOrPut(p.id) { TrackData(p.id) }.add(t, uv[0], uv[1])
                }
                if (meta != null) recordPose(t, meta) else if (curRotOk) recordRotation(t, rot)
                recFrames++
                recSeconds = t
            }
            rf = recFrames
            rs = recSeconds
        }

        _state.value = EngineState(upright, fpsEma, rf, rs)

        val tmp = prev
        prev = cur
        cur = tmp
        havePrev = true
        System.arraycopy(rCur, 0, rPrev, 0, 9)
        prevRotOk = curRotOk
        frameIdx++
    }

    /** Camera (image axes) -> world rotation for this frame, and the rotation since the last frame. */
    private fun updateRotation(ts: Long, w: Int, h: Int) {
        relOk = false
        curRotOk = false
        val mt = curMeta
        if (mt != null) {
            // ARCore: visual-inertial pose. GL camera axes (x right, y up, z back) -> image axes (x right, y down, z fwd).
            if (!mt.tracking) return
            qTmp[0] = mt.q[3]; qTmp[1] = mt.q[0]; qTmp[2] = mt.q[1]; qTmp[3] = mt.q[2]
            Rot.quatToMat(qTmp, rwd)
            for (i in 0..2) {
                rCur[i * 3] = rwd[i * 3]
                rCur[i * 3 + 1] = -rwd[i * 3 + 1]
                rCur[i * 3 + 2] = -rwd[i * 3 + 2]
            }
            fpx = mt.fx
            pcx = mt.cx
            pcy = mt.cy
        } else {
            val g = geom
            val m = motion
            if (g == null || m == null || !m.quatAt(ts, qTmp)) return
            Rot.quatToMat(qTmp, rwd)
            Rot.mulBT(rwd, g.devToCam, rCur)
            fpx = g.focalPx(w)
            pcx = w * 0.5f
            pcy = h * 0.5f
        }
        curRotOk = true
        if (havePrev && prevRotOk) {
            Rot.mulAT(rCur, rPrev, relRot)
            relOk = true
        }
    }

    /** Pure-rotation image motion K * R * K^-1 from the previous frame to this one. Result in [pr]. */
    private fun gyroPredict(x: Float, y: Float, w: Int, h: Int): Boolean {
        val cx = pcx
        val cy = pcy
        val rx = (x - cx) / fpx
        val ry = (y - cy) / fpx
        val r = relRot
        val z = r[6] * rx + r[7] * ry + r[8]
        if (z < 0.2f) return false
        pr[0] = fpx * (r[0] * rx + r[1] * ry + r[2]) / z + cx
        pr[1] = fpx * (r[3] * rx + r[4] * ry + r[5]) / z + cy
        return true
    }

    /** Compare gyro prediction with the measured camera model; trust the gyro only while they agree. */
    private fun scoreGyro(w: Int, h: Int) {
        if (!relOk) return
        var err = 0f
        var disp = 0f
        for (k in 0 until 5) {
            val x = if (k == 0) w * 0.5f else w * (if (k % 2 == 1) 0.25f else 0.75f)
            val y = if (k == 0) h * 0.5f else h * (if (k < 3) 0.25f else 0.75f)
            if (!gyroPredict(x, y, w, h)) {
                gyroScore = 0
                return
            }
            val qx = mAr * x - mAi * y + mBx
            val qy = mAi * x + mAr * y + mBy
            err += hypot(pr[0] - qx, pr[1] - qy)
            disp += hypot(qx - x, qy - y)
        }
        err /= 5f
        disp /= 5f
        gyroScore = if (err < maxOf(2.5f, 0.3f * disp)) minOf(gyroScore + 1, 30) else maxOf(gyroScore - 3, 0)
    }

    /** Camera model from the gyro alone: fit a similarity to a grid of predicted points. */
    private fun fitFromGyro(w: Int, h: Int): Boolean {
        var k = 0
        for (iy in 0..4) {
            for (ix in 0..4) {
                val x = w * (0.1f + 0.2f * ix)
                val y = h * (0.1f + 0.2f * iy)
                if (!gyroPredict(x, y, w, h)) return false
                sx[k] = x; sy[k] = y; tx[k] = pr[0]; ty[k] = pr[1]
                k++
            }
        }
        return fitModel(k)
    }

    /** Stores world<-camera orientation in upright image axes (x right, y down, z forward). */
    private fun recordRotation(t: Float, rot: Int) {
        Rot.rzT(rot, rzT)
        Rot.mul(rCur, rzT, rUp)
        Rot.matToQuat(rUp, qUp)
        if (rotN > 0) {
            val o = (rotN - 1) * 4
            val dot = rotQ[o] * qUp[0] + rotQ[o + 1] * qUp[1] + rotQ[o + 2] * qUp[2] + rotQ[o + 3] * qUp[3]
            if (dot < 0f) for (i in 0..3) qUp[i] = -qUp[i]
        }
        if (rotN == rotT.size) {
            rotT = rotT.copyOf(rotN * 2)
            rotQ = rotQ.copyOf(rotN * 8)
        }
        rotT[rotN] = t
        System.arraycopy(qUp, 0, rotQ, rotN * 4, 4)
        rotN++
    }

    /** True when the image shows no camera translation: a similarity of ~identity (or none measurable). */
    private fun imageStill(): Boolean {
        if (!mOk) return true // nothing to measure (blank wall) while the IMU says still: the drift case
        return hypot(mBx, mBy) < STILL_PX && abs(mAr - 1f) < STILL_SCALE && abs(mAi) < STILL_SCALE
    }

    /**
     * Zero-velocity update on the recorded ARCore position. ARCore can keep reporting TRACKING
     * while its position slowly drifts (typically downward, on plain scenes). When the IMU says the
     * phone is still and the image does not move, the position is held at its last value; the
     * drift ARCore reported meanwhile is kept in [zOff] and removed from every later sample,
     * so the path stays continuous. [o] is the sample's offset in [poseV].
     */
    private fun applyStillness(o: Int) {
        val still = driftCorrection && motion?.isStill() == true && imageStill()
        if (still) zStill++ else {
            zStill = 0
            zHolding = false
        }
        if (zStill >= STILL_FRAMES) {
            if (!zHolding) {
                val src = if (poseN > 0) (poseN - 1) * 7 else o
                System.arraycopy(poseV, src, zHold, 0, 3)
                zHolding = true
            }
            for (i in 0..2) zOff[i] = poseV[o + i] - zHold[i]
            zVis = 0f
        } else {
            val s = visualUpError(o)
            if (s.isNaN()) zVis *= VIS_DECAY else zVis += VIS_ALPHA * (s.coerceIn(-VIS_MAX, VIS_MAX) - zVis)
            zOff[1] += zVis // ARCore world is y-up
        }
        for (i in 0..2) poseV[o + i] -= zOff[i]
    }

    /**
     * Vertical drift ARCore added this frame, in metres along world up (NaN when it cannot be judged).
     * ARCore's step (previous output -> this raw pose minus the drift removed so far) is turned into
     * the image shift it should cause at the image centre, 1/depth scaled with the median depth of
     * ARCore's feature points. The measured shift (tracked pins) minus the rotation-only shift is
     * the real parallax. The difference, projected on world up, is the drift.
     * Skipped when the scene is not trusted: few live pins, no depth, camera pitched steeply, or
     * ARCore reports fast vertical motion (a real crane move must not be argued with).
     */
    private fun visualUpError(o: Int): Float {
        val m = curMeta ?: return Float.NaN
        val z = m.depth
        if (!visualFusion || poseN == 0 || !relOk || !mOk) return Float.NaN
        if (z < DEPTH_MIN || z > DEPTH_MAX || fpx <= 1f) return Float.NaN
        var live = 0
        for (p in pins) if (p.lost == 0) live++
        if (live < MIN_VISUAL_PINS) return Float.NaN
        val ux = rCur[3]
        val uy = rCur[4]
        val n2 = ux * ux + uy * uy // up vector in image axes: how much of "up" lies in the image plane
        if (n2 < 0.25f) return Float.NaN
        val p = (poseN - 1) * 7
        val d0 = poseV[o] - zOff[0] - poseV[p]
        val d1 = poseV[o + 1] - zOff[1] - poseV[p + 1]
        val d2 = poseV[o + 2] - zOff[2] - poseV[p + 2]
        if (abs(d1) > MAX_VISUAL_DY) return Float.NaN
        // ARCore step in image axes (x right, y down, z forward): rCur^T * d
        val dix = rCur[0] * d0 + rCur[3] * d1 + rCur[6] * d2
        val diy = rCur[1] * d0 + rCur[4] * d1 + rCur[7] * d2
        val cx = lastW * 0.5f
        val cy = lastH * 0.5f
        if (!gyroPredict(cx, cy, lastW, lastH)) return Float.NaN
        val qx = mAr * cx - mAi * cy + mBx
        val qy = mAi * cx + mAr * cy + mBy
        val k = z / fpx // metres per pixel at that depth
        // True camera step = -(parallax) * k. Error = ARCore step - true step.
        val ex = dix + (qx - pr[0]) * k
        val ey = diy + (qy - pr[1]) * k
        return (ex * ux + ey * uy) / n2
    }

    /** Stores ARCore's display-oriented camera pose (position + rotation) for this frame. */
    private fun recordPose(t: Float, m: ArMeta) {
        if (!m.tracking) return
        if (poseN > 0 && t <= poseT[poseN - 1]) return // duplicate ARCore timestamp
        if (poseN == poseT.size) {
            poseT = poseT.copyOf(poseN * 2)
            poseV = poseV.copyOf(poseN * 14)
        }
        val o = poseN * 7
        System.arraycopy(m.disp, 0, poseV, o, 7)
        applyStillness(o)
        if (poseN > 0) {
            val q = (poseN - 1) * 7 + 3
            val dot = poseV[q] * poseV[o + 3] + poseV[q + 1] * poseV[o + 4] + poseV[q + 2] * poseV[o + 5] + poseV[q + 3] * poseV[o + 6]
            if (dot < 0f) for (i in 3..6) poseV[o + i] = -poseV[o + i]
        }
        poseT[poseN] = t
        poseN++
    }

    private fun newPin(x: Float, y: Float): P {
        val p = P(nextId++, x, y)
        p.anchor = lk.makeAnchor(cur, x, y)
        return p
    }

    private fun place(p: P, nx: Float, ny: Float, dt: Float) {
        val dx = nx - p.x
        val dy = ny - p.y
        p.vx = 0.5f * p.vx + 0.5f * dx
        p.vy = 0.5f * p.vy + 0.5f * dy
        val inv = 1f / dt.coerceIn(1f / 240f, 0.2f)
        p.sx = 0.5f * p.sx + 0.5f * dx * inv
        p.sy = 0.5f * p.sy + 0.5f * dy * inv
        p.x = nx
        p.y = ny
        p.lost = 0
    }

    private fun trackAll(dt: Float, w: Int, h: Int) {
        val ratio = (dt / lastDt).coerceIn(0.25f, 4f)
        val n0 = pins.size
        if (sx.size < n0) {
            val m = n0 + 64
            sx = FloatArray(m); sy = FloatArray(m); tx = FloatArray(m); ty = FloatArray(m)
        }

        // Phase A: LK candidate for every live pin. Camera motion is smooth, so last step's
        // global motion is the best initial guess.
        var n = 0
        val useGyro = relOk && gyroScore >= GYRO_ON
        for (p in pins) {
            p.hasCand = false
            if (p.lost > 0) continue
            val gx: Float
            val gy: Float
            if (useGyro && gyroPredict(p.x, p.y, w, h)) {
                gx = pr[0] - p.x
                gy = pr[1] - p.y
            } else if (lOk) {
                gx = (lAr * p.x - lAi * p.y + lBx - p.x) * ratio
                gy = (lAi * p.x + lAr * p.y + lBy - p.y) * ratio
            } else {
                gx = p.vx
                gy = p.vy
            }
            if (lk.trackChecked(prev, cur, p.x, p.y, gx, gy) && lk.rel < TRACK_REL) {
                p.cx = lk.rx
                p.cy = lk.ry
                p.cRel = lk.rel
                p.hasCand = true
                sx[n] = p.x; sy[n] = p.y; tx[n] = p.cx; ty[n] = p.cy
                n++
            }
        }

        mOk = fitModel(n)
        if (mOk && n >= 6) scoreGyro(w, h)
        if (!mOk && useGyro) mOk = fitFromGyro(w, h) // blurred / textureless frame: the gyro still knows
        if (!mOk && lOk) { // blurry frame: keep coasting on the previous camera motion
            mAr = lAr; mAi = lAi; mBx = lBx; mBy = lBy
            mOk = true
        }

        // Phase B: decide each pin's final position. A candidate is trusted when the anchor
        // patch confirms it, or when the camera model agrees with it. Anything else is not
        // allowed to move the pin (no silent drift): it coasts on the model and re-acquires.
        for (p in pins) {
            if (!mOk) {
                p.lost = DEAD
                continue
            }
            val pmx = mAr * p.x - mAi * p.y + mBx
            val pmy = mAi * p.x + mAr * p.y + mBy
            val a = p.anchor
            var done = false
            if (p.hasCand) {
                val dev = hypot(p.cx - pmx, p.cy - pmy)
                if (a != null && lk.refine(a, cur, p.cx, p.cy) && lk.rel < ANCHOR_REL) {
                    val rx = lk.rx
                    val ry = lk.ry
                    place(p, rx, ry, dt)
                    if (++p.sinceAnchor >= REANCHOR_FRAMES) {
                        p.anchor = lk.makeAnchor(cur, rx, ry) ?: a
                        p.sinceAnchor = 0
                    }
                    done = true
                } else if (dev <= TRUST_DEV && p.cRel < REANCHOR_REL) {
                    // Anchor is stale (scale, rotation, light) but the camera model agrees.
                    place(p, p.cx, p.cy, dt)
                    p.anchor = lk.makeAnchor(cur, p.cx, p.cy) ?: a
                    p.sinceAnchor = 0
                    done = true
                }
            }
            if (!done && a != null && lk.refine(a, cur, pmx, pmy, COAST_SHIFT) && lk.rel < ANCHOR_REL) {
                place(p, lk.rx, lk.ry, dt)
                done = true
            }
            if (!done) {
                p.x = pmx
                p.y = pmy
                p.vx = 0f
                p.vy = 0f
                p.sx = 0f
                p.sy = 0f
                p.lost++
            }
        }
        pins.removeAll {
            it.lost >= DEAD || it.lost > MAX_COAST ||
                it.x < MARGIN || it.y < MARGIN || it.x > w - MARGIN - 1f || it.y > h - MARGIN - 1f
        }

        if (mOk) {
            lAr = mAr; lAi = mAi; lBx = mBx; lBy = mBy
            lOk = true
        } else {
            lOk = false
        }
        lastDt = dt.coerceIn(1f / 240f, 0.2f)
    }

    private fun rnd(n: Int): Int {
        var x = rng
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rng = x
        return (x and 0x7fffffff) % n
    }

    /** Median translation fallback (few pins). */
    private fun medianShift(n: Int): Boolean {
        if (n < 1) return false
        val dx = FloatArray(n) { tx[it] - sx[it] }
        val dy = FloatArray(n) { ty[it] - sy[it] }
        dx.sort()
        dy.sort()
        mAr = 1f
        mAi = 0f
        mBx = dx[n / 2]
        mBy = dy[n / 2]
        return true
    }

    /** Robust similarity (scale+rotation+translation) from sx,sy -> tx,ty via RANSAC + LS refit. */
    private fun fitModel(n: Int): Boolean {
        if (n < 4) return medianShift(n)
        var bestCnt = 0
        var bAr = 1f
        var bAi = 0f
        var bBx = 0f
        var bBy = 0f
        for (it in 0 until RANSAC_ITERS) {
            val i = rnd(n)
            val j = rnd(n)
            if (i == j) continue
            val dpx = sx[i] - sx[j]
            val dpy = sy[i] - sy[j]
            val den = dpx * dpx + dpy * dpy
            if (den < MIN_PAIR_D2) continue
            val dqx = tx[i] - tx[j]
            val dqy = ty[i] - ty[j]
            val ar = (dqx * dpx + dqy * dpy) / den
            val ai = (dqy * dpx - dqx * dpy) / den
            val s2 = ar * ar + ai * ai
            if (s2 < 0.64f || s2 > 1.5625f) continue
            val bx = tx[i] - (ar * sx[i] - ai * sy[i])
            val by = ty[i] - (ai * sx[i] + ar * sy[i])
            var c = 0
            for (k in 0 until n) {
                val ex = ar * sx[k] - ai * sy[k] + bx - tx[k]
                val ey = ai * sx[k] + ar * sy[k] + by - ty[k]
                if (ex * ex + ey * ey < INLIER_D2) c++
            }
            if (c > bestCnt) {
                bestCnt = c; bAr = ar; bAi = ai; bBx = bx; bBy = by
            }
        }
        if (bestCnt < 3) return medianShift(n)

        // Least-squares refit on the inliers of the best hypothesis.
        var cnt = 0
        var pcx = 0f
        var pcy = 0f
        var qcx = 0f
        var qcy = 0f
        for (k in 0 until n) {
            val ex = bAr * sx[k] - bAi * sy[k] + bBx - tx[k]
            val ey = bAi * sx[k] + bAr * sy[k] + bBy - ty[k]
            if (ex * ex + ey * ey < INLIER_D2) {
                pcx += sx[k]; pcy += sy[k]; qcx += tx[k]; qcy += ty[k]
                cnt++
            }
        }
        pcx /= cnt; pcy /= cnt; qcx /= cnt; qcy /= cnt
        var numR = 0f
        var numI = 0f
        var den = 0f
        for (k in 0 until n) {
            val ex = bAr * sx[k] - bAi * sy[k] + bBx - tx[k]
            val ey = bAi * sx[k] + bAr * sy[k] + bBy - ty[k]
            if (ex * ex + ey * ey >= INLIER_D2) continue
            val dpx = sx[k] - pcx
            val dpy = sy[k] - pcy
            val dqx = tx[k] - qcx
            val dqy = ty[k] - qcy
            numR += dpx * dqx + dpy * dqy
            numI += dpx * dqy - dpy * dqx
            den += dpx * dpx + dpy * dpy
        }
        if (den < 1f) return medianShift(n)
        val ar = numR / den
        val ai = numI / den
        val s2 = ar * ar + ai * ai
        if (s2 < 0.64f || s2 > 1.5625f) return medianShift(n)
        mAr = ar
        mAi = ai
        mBx = qcx - (ar * pcx - ai * pcy)
        mBy = qcy - (ai * pcx + ar * pcy)
        return true
    }

    private fun drainCommands(w: Int, h: Int, map: UprightMap) {
        while (true) {
            when (val c = cmds.poll() ?: return) {
                Cmd.Clear -> pins.clear()
                is Cmd.Tap -> {
                    map.fromUp(c.u, c.v, uv)
                    val bx = uv[0]
                    val by = uv[1]
                    val radius = 0.05f * w
                    val hit = pins.minByOrNull { hypot(it.x - bx, it.y - by) }
                    if (hit != null && hypot(hit.x - bx, hit.y - by) <= radius) {
                        pins.remove(hit)
                    } else if (bx in MARGIN..(w - MARGIN - 1f) && by in MARGIN..(h - MARGIN - 1f)) {
                        pins.add(newPin(bx, by))
                    }
                }
            }
        }
    }

    companion object {
        private const val LEVELS = 3
        private const val GYRO_ON = 6 // consecutive-ish agreeing frames before the gyro seeds LK
        private const val TRACK_REL = 0.8f // max LK residual relative to patch contrast
        private const val ANCHOR_REL = 0.5f // anchor match accepted below this
        private const val REANCHOR_REL = 0.35f // LK-only match may renew a stale anchor below this
        private const val DEPTH_MIN = 0.3f // m: median feature depth range for the parallax check
        private const val DEPTH_MAX = 12f
        private const val MIN_VISUAL_PINS = 12
        private const val MAX_VISUAL_DY = 0.004f // m per frame (~12 cm/s): faster vertical motion is trusted as real
        private const val VIS_ALPHA = 0.08f // smoothing of the per-frame drift estimate
        private const val VIS_DECAY = 0.9f
        private const val VIS_MAX = 0.01f // m per frame
        private const val STILL_FRAMES = 4 // consecutive still frames before the position is held
        private const val STILL_PX = 0.6f // px per frame: image translation under this counts as still
        private const val STILL_SCALE = 0.003f // similarity scale/rotation under this counts as still
        private const val TRUST_DEV = 2.0f // px: LK candidate this close to the camera model is trusted
        private const val MARGIN = 10f
        private const val REANCHOR_FRAMES = 45
        private const val VEL_PROBE = 0.001f
        private const val RANSAC_ITERS = 32
        private const val INLIER_D2 = 9f // 3 px
        private const val MIN_PAIR_D2 = 900f // sample pairs at least 30 px apart
        private const val COAST_SHIFT = 4f
        private const val MAX_COAST = 6
        private const val DEAD = 1000
        private const val SEG_GAP = 0.15f

        /** Buffer pixel coords -> upright normalized coords (rotation is clockwise). */
        fun toUpright(x: Float, y: Float, w: Int, h: Int, rot: Int): Pair<Float, Float> = when (rot) {
            90 -> Pair((h - y) / h, x / w)
            180 -> Pair(1f - x / w, 1f - y / h)
            270 -> Pair(y / h, (w - x) / w)
            else -> Pair(x / w, y / h)
        }

        /** Inverse of [toUpright]. */
        fun fromUpright(u: Float, v: Float, w: Int, h: Int, rot: Int): Pair<Float, Float> = when (rot) {
            90 -> Pair(v * w, (1f - u) * h)
            180 -> Pair((1f - u) * w, (1f - v) * h)
            270 -> Pair((1f - v) * w, u * h)
            else -> Pair(u * w, v * h)
        }
    }
}
