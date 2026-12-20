package com.kintil555.camtrack.track

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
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
    private var thread: HandlerThread? = null
    private val cap = 1024
    private val ts = LongArray(cap)
    private val q = FloatArray(cap * 4)
    private var head = 0
    private var count = 0
    private val tmp = FloatArray(4)

    val available: Boolean get() = sensor != null

    fun start(): Boolean {
        val s = sensor ?: return false
        if (thread != null) return true
        val t = HandlerThread("camtrack-imu").also { it.start() }
        thread = t
        return sm.registerListener(this, s, 5000, Handler(t.looper))
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getQuaternionFromVector(tmp, e.values)
        synchronized(this) {
            ts[head] = e.timestamp
            System.arraycopy(tmp, 0, q, head * 4, 4)
            head = (head + 1) % cap
            if (count < cap) count++
        }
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
