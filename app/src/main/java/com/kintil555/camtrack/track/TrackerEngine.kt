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

    /** x/y: raw tracked position (buffer px). fx/fy: filtered output. */
    private class P(val id: Int, var x: Float, var y: Float) {
        var anchor: LkTracker.Anchor? = null
        var sinceAnchor = 0
        var vx = 0f // px per frame, damped, used as the next frame's initial guess
        var vy = 0f
        var age = 0
        val ex = OneEuro()
        val ey = OneEuro()
        var fx = x
        var fy = y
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
            return SessionSnapshot(session.values.filter { it.n >= 2 }, recFrames, recSeconds, fps)
        }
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

        if (havePrev && pins.isNotEmpty()) trackAll()

        val cap = maxPins
        while (pins.size > cap) pins.removeAt(pins.size - 1)
        if (autoPins && pins.size < cap && (pins.isEmpty() || frameIdx % 8 == 0)) {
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

        val upright = pins.map { p ->
            p.fx = p.ex.filter(p.x, dt)
            p.fy = p.ey.filter(p.y, dt)
            val (u, v) = toUpright(p.fx, p.fy, w, h, rot)
            // Velocity (px/s -> normalized/s) via a small probe step along it.
            val (u2, v2) = toUpright(p.fx + p.ex.velocity * VEL_PROBE, p.fy + p.ey.velocity * VEL_PROBE, w, h, rot)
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
                for (p in upright) {
                    session.getOrPut(p.id) { TrackData(p.id) }.add(t, p.u, p.v)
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

    private fun trackAll() {
        val it = pins.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (!lk.trackChecked(prev, cur, p.x, p.y, p.vx, p.vy)) {
                it.remove()
                continue
            }
            var nx = lk.rx
            var ny = lk.ry
            if (lk.resid > MAX_TRACK_RESID) {
                it.remove()
                continue
            }
            // Drift control: pull the frame-to-frame result back onto the original patch.
            // If the patch no longer matches (lighting/rotation), accept the LK result and
            // re-anchor there instead.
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
        }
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
