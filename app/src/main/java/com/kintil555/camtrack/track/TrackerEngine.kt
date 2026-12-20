package com.kintil555.camtrack.track

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.ConcurrentLinkedQueue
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
)

class TrackerEngine : ImageAnalysis.Analyzer {

    /** x/y: raw tracked position (buffer px). Display filter lives in ex/ey. */
    private class P(val id: Int, var x: Float, var y: Float) {
        var anchor: LkTracker.Anchor? = null
        var sinceAnchor = 0
        var vx = 0f // px per frame, damped, fallback initial guess when no global model exists
        var vy = 0f
        var age = 0
        var lost = 0 // >0: LK lost it, position is predicted by the global motion model
        val ex = OneEuro()
        val ey = OneEuro()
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
    private val failed = ArrayList<P>()
    private var nextId = 1
    private var frameIdx = 0
    private var lastTs = 0L
    private var prevTsForDt = 0L
    private var fpsEma = 0f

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
            recordPending = true
            recording = true
        }
    }

    fun endRecording(): SessionSnapshot {
        synchronized(lock) {
            recording = false
            recordPending = false
            val fps = if (recSeconds > 0f) recFrames / recSeconds else 0f
            return SessionSnapshot(session.values.filter { it.n >= 2 }.onEach { smooth(it) }, recFrames, recSeconds, fps)
        }
    }

    /**
     * Zero-phase 5-tap binomial smoothing of a finished track (no lag, unlike a live filter).
     * Runs per contiguous segment; segments break at gaps longer than [SEG_GAP] seconds.
     */
    private fun smooth(td: TrackData) {
        var a = 0
        while (a < td.n) {
            var b = a + 1
            while (b < td.n && td.t[b] - td.t[b - 1] <= SEG_GAP) b++
            if (b - a >= 5) {
                td.x = smoothSeg(td.x, a, b)
                td.y = smoothSeg(td.y, a, b)
            }
            a = b
        }
    }

    private fun smoothSeg(src: FloatArray, a: Int, b: Int): FloatArray {
        val out = src.copyOf()
        for (i in a until b) {
            val m2 = src[maxOf(i - 2, a)]
            val m1 = src[maxOf(i - 1, a)]
            val p1 = src[minOf(i + 1, b - 1)]
            val p2 = src[minOf(i + 2, b - 1)]
            out[i] = (m2 + 4f * m1 + 6f * src[i] + 4f * p1 + p2) / 16f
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
        val w = image.width
        val h = image.height
        val rot = image.imageInfo.rotationDegrees
        val ts = image.imageInfo.timestamp
        val plane = image.planes[0]

        if (w != lastW || h != lastH || rot != lastRot) {
            lastW = w
            lastH = h
            lastRot = rot
            pins.clear()
            havePrev = false
            lOk = false
            mOk = false
        }
        prev.ensure(w, h)
        cur.ensure(w, h)
        cur.fillFromY(plane.buffer, plane.rowStride, plane.pixelStride)

        if (lastTs != 0L && ts > lastTs) {
            val inst = 1e9f / (ts - lastTs)
            fpsEma = if (fpsEma == 0f) inst else fpsEma * 0.9f + inst * 0.1f
        }
        lastTs = ts

        drainCommands(w, h, rot)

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

        // Display: filtered (smooth). Recording below uses the raw tracker output, because the
        // filter lags the video and Blender needs the position that matches each frame.
        val upright = pins.map { p ->
            val fx = p.ex.filter(p.x, dt)
            val fy = p.ey.filter(p.y, dt)
            val (u, v) = toUpright(fx, fy, w, h, rot)
            val (u2, v2) = toUpright(fx + p.ex.velocity * VEL_PROBE, fy + p.ey.velocity * VEL_PROBE, w, h, rot)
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
                    val (u, v) = toUpright(p.x, p.y, w, h, rot)
                    session.getOrPut(p.id) { TrackData(p.id) }.add(t, u, v)
                }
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
        frameIdx++
    }

    private fun newPin(x: Float, y: Float): P {
        val p = P(nextId++, x, y)
        p.anchor = lk.makeAnchor(cur, x, y)
        return p
    }

    /** LK + anchor drift control for one pin. Updates p.x/p.y on success. */
    private fun advance(p: P, gx: Float, gy: Float): Boolean {
        if (!lk.trackChecked(prev, cur, p.x, p.y, gx, gy)) return false
        if (lk.resid > MAX_TRACK_RESID) return false
        var nx = lk.rx
        var ny = lk.ry
        val a = p.anchor
        if (a != null && lk.refine(a, cur, nx, ny) && lk.resid < MAX_ANCHOR_RESID) {
            nx = lk.rx
            ny = lk.ry
            if (++p.sinceAnchor >= REANCHOR_FRAMES) {
                p.anchor = lk.makeAnchor(cur, nx, ny) ?: a
                p.sinceAnchor = 0
            }
        } else {
            p.anchor = lk.makeAnchor(cur, nx, ny)
            p.sinceAnchor = 0
        }
        p.vx = 0.5f * p.vx + 0.5f * (nx - p.x)
        p.vy = 0.5f * p.vy + 0.5f * (ny - p.y)
        p.x = nx
        p.y = ny
        return true
    }

    private fun trackAll(dt: Float, w: Int, h: Int) {
        val ratio = (dt / lastDt).coerceIn(0.25f, 4f)
        val n0 = pins.size
        if (sx.size < n0) {
            val m = n0 + 64
            sx = FloatArray(m); sy = FloatArray(m); tx = FloatArray(m); ty = FloatArray(m)
        }
        failed.clear()

        // Pass 1: camera motion is smooth, so last step's global motion is the best initial guess.
        var n = 0
        for (p in pins) {
            if (p.lost > 0) {
                failed.add(p)
                continue
            }
            val gx: Float
            val gy: Float
            if (lOk) {
                gx = (lAr * p.x - lAi * p.y + lBx - p.x) * ratio
                gy = (lAi * p.x + lAr * p.y + lBy - p.y) * ratio
            } else {
                gx = p.vx
                gy = p.vy
            }
            val ox = p.x
            val oy = p.y
            if (advance(p, gx, gy)) {
                sx[n] = ox; sy[n] = oy; tx[n] = p.x; ty[n] = p.y
                n++
            } else {
                failed.add(p)
            }
        }

        mOk = fitModel(n)
        if (!mOk && lOk) { // blurry frame: keep coasting on the previous camera motion
            mAr = lAr; mAi = lAi; mBx = lBx; mBy = lBy
            mOk = true
        }

        // Pass 2: pins LK lost are retried with the fresh global model, else they coast on it
        // for a few frames and are re-acquired against their anchor, instead of being dropped.
        if (failed.isNotEmpty()) {
            for (p in failed) {
                if (!mOk) {
                    p.lost = DEAD
                    continue
                }
                if (p.lost == 0) {
                    val gx = mAr * p.x - mAi * p.y + mBx - p.x
                    val gy = mAi * p.x + mAr * p.y + mBy - p.y
                    if (advance(p, gx, gy)) continue
                }
                val px = mAr * p.x - mAi * p.y + mBx
                val py = mAi * p.x + mAr * p.y + mBy
                val a = p.anchor
                if (a != null && lk.refine(a, cur, px, py, COAST_SHIFT) && lk.resid < MAX_ANCHOR_RESID) {
                    p.x = lk.rx
                    p.y = lk.ry
                    p.lost = 0
                } else {
                    p.x = px
                    p.y = py
                    p.vx = 0f
                    p.vy = 0f
                    p.lost++
                }
            }
        }
        pins.removeAll { it.lost >= DEAD || it.lost > MAX_COAST || it.x < 4f || it.y < 4f || it.x > w - 5f || it.y > h - 5f }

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

    private fun drainCommands(w: Int, h: Int, rot: Int) {
        while (true) {
            when (val c = cmds.poll() ?: return) {
                Cmd.Clear -> pins.clear()
                is Cmd.Tap -> {
                    val (bx, by) = fromUpright(c.u, c.v, w, h, rot)
                    val radius = 0.05f * w
                    val hit = pins.minByOrNull { hypot(it.x - bx, it.y - by) }
                    if (hit != null && hypot(hit.x - bx, hit.y - by) <= radius) {
                        pins.remove(hit)
                    } else if (bx in 4f..(w - 5f) && by in 4f..(h - 5f)) {
                        pins.add(newPin(bx, by))
                    }
                }
            }
        }
    }

    companion object {
        private const val LEVELS = 3
        private const val MAX_TRACK_RESID = 25f
        private const val MAX_ANCHOR_RESID = 12f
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
