package com.kintil555.camtrack.track

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Fused gyro+accelerometer orientation (game rotation vector, z up, no magnetometer so no
 * compass jumps) kept in a ring buffer so the orientation at any camera frame timestamp
 * can be interpolated. Sensor and camera timestamps share the elapsed-realtime clock.
 */
class MotionSensor(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    // Stillness detection (zero-velocity updates): gyro rate and linear acceleration magnitudes.
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val linAcc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val rawAcc: Sensor? = if (linAcc == null) sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) else null
    private val gyroRing = Ring(256)
    private val accRing = Ring(256)
    private val st = FloatArray(3)
    private var thread: HandlerThread? = null
    private val cap = 1024
    private val ts = LongArray(cap)
    private val q = FloatArray(cap * 4)
    private var head = 0
    private var count = 0
    private val tmp = FloatArray(4)

    val available: Boolean get() = sensor != null

    /** True when the sensors needed by [isStill] exist. */
    val canDetectStill: Boolean get() = gyro != null && (linAcc != null || rawAcc != null)

    fun start(): Boolean {
        if (thread != null) return true
        if (sensor == null && !canDetectStill) return false
        val t = HandlerThread("camtrack-imu").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        var ok = false
        sensor?.let { ok = sm.registerListener(this, it, 5000, h) || ok }
        gyro?.let { ok = sm.registerListener(this, it, 10000, h) || ok }
        (linAcc ?: rawAcc)?.let { ok = sm.registerListener(this, it, 10000, h) || ok }
        return ok
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val v = e.values
                gyroRing.add(e.timestamp, sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]))
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val v = e.values
                accRing.add(e.timestamp, sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]))
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val v = e.values
                accRing.add(e.timestamp, abs(sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]) - GRAVITY))
            }
            else -> {
                SensorManager.getQuaternionFromVector(tmp, e.values)
                synchronized(this) {
                    ts[head] = e.timestamp
                    System.arraycopy(tmp, 0, q, head * 4, 4)
                    head = (head + 1) % cap
                    if (count < cap) count++
                }
            }
        }
    }

    /**
     * True when the phone has not moved for the last [windowNs]: gyro rate and linear
     * acceleration stay under hand-tremor level. False when data is missing or stale.
     * Uses only sensor timestamps (newest sample), so it does not depend on camera clocks.
     */
    fun isStill(windowNs: Long = STILL_WINDOW_NS): Boolean {
        if (!canDetectStill) return false
        val now = SystemClock.elapsedRealtimeNanos()
        synchronized(st) {
            if (!gyroRing.stats(windowNs, now, st) || st[1] > GYRO_MEAN || st[2] > GYRO_MAX) return false
            if (!accRing.stats(windowNs, now, st) || st[1] > ACC_MEAN || st[2] > ACC_MAX) return false
        }
        return true
    }

    /** Fixed-size ring of (timestamp, magnitude) samples. */
    private class Ring(private val cap: Int) {
        private val t = LongArray(cap)
        private val v = FloatArray(cap)
        private var head = 0
        private var n = 0

        @Synchronized
        fun add(ts: Long, x: Float) {
            t[head] = ts
            v[head] = x
            head = (head + 1) % cap
            if (n < cap) n++
        }

        /**
         * Over the samples within [window] ns of the newest: out[1] = mean, out[2] = max.
         * False when fewer than [MIN_SAMPLES] samples exist or the newest is older than [STALE_NS] before [now].
         */
        @Synchronized
        fun stats(window: Long, now: Long, out: FloatArray): Boolean {
            if (n == 0) return false
            val newest = t[(head - 1 + cap) % cap]
            if (now - newest > STALE_NS) return false
            var c = 0
            var s = 0f
            var m = 0f
            for (k in 0 until n) {
                val i = (head - 1 - k + 2 * cap) % cap
                if (newest - t[i] > window) break
                c++
                s += v[i]
                if (v[i] > m) m = v[i]
            }
            if (c < MIN_SAMPLES) return false
            out[1] = s / c
            out[2] = m
            return true
        }
    }

    private companion object {
        const val GRAVITY = 9.80665f
        const val STILL_WINDOW_NS = 250_000_000L
        const val STALE_NS = 150_000_000L
        const val MIN_SAMPLES = 5
        const val GYRO_MEAN = 0.05f // rad/s
        const val GYRO_MAX = 0.15f
        const val ACC_MEAN = 0.12f // m/s^2
        const val ACC_MAX = 0.40f
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit

    private fun idx(k: Int) = (head - 1 - k + 2 * cap) % cap

    /** Device->world orientation (w,x,y,z) at [t] (ns). False when no sample brackets [t]. */
    fun quatAt(t: Long, out: FloatArray): Boolean {
        synchronized(this) {
        if (count < 2) return false
        var k = 0
        while (k < count && ts[idx(k)] > t) k++
        if (k >= count) return false
        val a = idx(k)
        if (k == 0) {
            if (t - ts[a] > 60_000_000L) return false
            System.arraycopy(q, a * 4, out, 0, 4)
            return true
        }
        val b = idx(k - 1)
        val span = (ts[b] - ts[a]).toFloat()
        val f = if (span > 0f) (t - ts[a]) / span else 0f
        var dot = 0f
        for (i in 0..3) dot += q[a * 4 + i] * q[b * 4 + i]
        val sg = if (dot < 0f) -1f else 1f
        var n = 0f
        for (i in 0..3) {
            out[i] = q[a * 4 + i] * (1f - f) + sg * q[b * 4 + i] * f
            n += out[i] * out[i]
        }
        n = sqrt(n)
        if (n < 1e-6f) return false
        for (i in 0..3) out[i] /= n
        return true
        }
    }
}
