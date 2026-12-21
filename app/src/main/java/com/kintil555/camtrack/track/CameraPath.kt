package com.kintil555.camtrack.track

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Camera motion in ARCore world space: y-up, right-handed, metres.
 * The camera looks down its local -Z with +Y up and +X right (same as three.js and Blender cameras).
 */
class CameraPath(
    /** Seconds, ascending. */
    val t: FloatArray,
    /** x,y,z per sample. */
    val pos: FloatArray,
    /** x,y,z,w per sample, camera -> world. */
    val quat: FloatArray,
    /** Horizontal field of view of the upright frame, radians. */
    val hfov: Float,
    /** Width / height of the upright frame. */
    val aspect: Float,
    val fps: Float,
) {
    val count: Int get() = t.size

    /** Vertical field of view in degrees, from the horizontal one and the frame aspect. */
    val vfovDeg: Float
        get() = Math.toDegrees(2.0 * atan(tan(hfov / 2.0) / aspect)).toFloat()

    /** True when positions were recorded (v3 files). v2 files only carry rotation. */
    var hasPosition: Boolean = true

    /** One resampled pose: position, unit quaternion, time in seconds counted from the first frame. */
    class Pose(val time: Float, val px: Float, val py: Float, val pz: Float, val qx: Float, val qy: Float, val qz: Float, val qw: Float)

    /**
     * Copy with the recording glitches removed, used by every converted export:
     *  1. samples whose time does not advance are dropped (duplicate ARCore timestamps),
     *  2. position spikes (tracking re-localisation, single bad frames) are replaced by the local
     *     median (Hampel filter, per axis),
     *  3. position is smoothed with a zero-phase 5-tap binomial filter per contiguous segment
     *     (segments break at gaps longer than [MAX_GAP] s). Rotation is left alone: it comes from
     *     the IMU and is already smooth.
     */
    fun cleaned(): CameraPath {
        val keep = ArrayList<Int>(count)
        for (i in 0 until count) {
            if (keep.isEmpty() || t[i] > t[keep.last()] + MIN_DT) keep.add(i)
        }
        val n = keep.size
        val nt = FloatArray(n) { t[keep[it]] }
        val np = FloatArray(n * 3)
        val nq = FloatArray(n * 4)
        for (k in 0 until n) {
            val i = keep[k]
            System.arraycopy(pos, 3 * i, np, 3 * k, 3)
            System.arraycopy(quat, 4 * i, nq, 4 * k, 4)
        }
        if (hasPosition && n >= 7) {
            for (axis in 0 until 3) despike(np, n, axis)
            var a = 0
            while (a < n) {
                var b = a + 1
                while (b < n && nt[b] - nt[b - 1] <= MAX_GAP) b++
                if (b - a >= 5) for (axis in 0 until 3) binomial5(np, axis, a, b)
                a = b
            }
        }
        return CameraPath(nt, np, nq, hfov, aspect, fps).also { it.hasPosition = hasPosition }
    }

    /** Hampel filter on one position axis: |x - median| > max(3 * 1.4826 * MAD, [MIN_SPIKE]) -> median. */
    private fun despike(p: FloatArray, n: Int, axis: Int) {
        val src = FloatArray(n) { p[3 * it + axis] }
        val win = FloatArray(2 * HAMPEL_HALF + 1)
        val dev = FloatArray(win.size)
        for (i in 0 until n) {
            val lo = maxOf(0, i - HAMPEL_HALF)
            val hi = minOf(n - 1, i + HAMPEL_HALF)
            val m = hi - lo + 1
            for (j in 0 until m) win[j] = src[lo + j]
            val med = median(win, m)
            for (j in 0 until m) dev[j] = abs(src[lo + j] - med)
            val mad = median(dev, m)
            if (abs(src[i] - med) > maxOf(3f * 1.4826f * mad, MIN_SPIKE)) p[3 * i + axis] = med
        }
    }

    /** Median of the first [m] entries of [a] (sorts them in place). */
    private fun median(a: FloatArray, m: Int): Float {
        java.util.Arrays.sort(a, 0, m)
        return if (m % 2 == 1) a[m / 2] else 0.5f * (a[m / 2 - 1] + a[m / 2])
    }

    /** In-place [1 4 6 4 1]/16 on samples [a, b) of one axis; ends use odd reflection so a straight path stays straight. */
    private fun binomial5(p: FloatArray, axis: Int, a: Int, b: Int) {
        val len = b - a
        val src = FloatArray(len) { p[3 * (a + it) + axis] }
        fun at(i: Int): Float = when {
            i < 0 -> 2f * src[0] - src[minOf(-i, len - 1)]
            i >= len -> 2f * src[len - 1] - src[maxOf(2 * (len - 1) - i, 0)]
            else -> src[i]
        }
        for (i in 0 until len) {
            p[3 * (a + i) + axis] =
                (at(i - 2) + 4f * at(i - 1) + 6f * at(i) + 4f * at(i + 1) + at(i + 2)) / 16f
        }
    }

    /** Resamples the path at [rate] frames per second, starting at frame 0 = first recorded sample. */
    fun resample(rate: Float): List<Pose> {
        if (count == 0 || rate <= 0f) return emptyList()
        val f0 = ceil(t[0] * rate - 1e-6f).toInt()
        val f1 = maxOf(f0, floor(t[count - 1] * rate + 1e-6f).toInt())
        val out = ArrayList<Pose>(f1 - f0 + 1)
        var seg = 0
        for (f in f0..f1) {
            val time = f / rate
            while (seg < count - 2 && t[seg + 1] <= time) seg++
            val a = seg
            val b = minOf(seg + 1, count - 1)
            val span = t[b] - t[a]
            val k = if (b == a || span <= 0f) 0f else ((time - t[a]) / span).coerceIn(0f, 1f)
            val px = lerp(pos[3 * a], pos[3 * b], k)
            val py = lerp(pos[3 * a + 1], pos[3 * b + 1], k)
            val pz = lerp(pos[3 * a + 2], pos[3 * b + 2], k)
            val q = slerp(quat, a, b, k)
            out.add(Pose((f - f0) / rate, px, py, pz, q[0], q[1], q[2], q[3]))
        }
        return out
    }

    companion object {
        private const val MIN_DT = 1e-4f
        private const val MAX_GAP = 0.25f
        private const val HAMPEL_HALF = 3
        private const val MIN_SPIKE = 0.02f // metres: smaller deviations are noise, not glitches

        private fun lerp(a: Float, b: Float, k: Float) = a + (b - a) * k

        /** Shortest-arc slerp between quaternion a and b of [q] (x,y,z,w), normalised. */
        private fun slerp(q: FloatArray, a: Int, b: Int, k: Float): FloatArray {
            val ax = q[4 * a]; val ay = q[4 * a + 1]; val az = q[4 * a + 2]; val aw = q[4 * a + 3]
            var bx = q[4 * b]; var by = q[4 * b + 1]; var bz = q[4 * b + 2]; var bw = q[4 * b + 3]
            var dot = ax * bx + ay * by + az * bz + aw * bw
            if (dot < 0f) { bx = -bx; by = -by; bz = -bz; bw = -bw; dot = -dot }
            val r = FloatArray(4)
            if (dot > 0.9995f) {
                r[0] = lerp(ax, bx, k); r[1] = lerp(ay, by, k); r[2] = lerp(az, bz, k); r[3] = lerp(aw, bw, k)
            } else {
                val th = Math.acos(dot.toDouble())
                val s = Math.sin(th)
                val wa = (Math.sin((1.0 - k) * th) / s).toFloat()
                val wb = (Math.sin(k * th) / s).toFloat()
                r[0] = ax * wa + bx * wb; r[1] = ay * wa + by * wb; r[2] = az * wa + bz * wb; r[3] = aw * wa + bw * wb
            }
            val n = sqrt(r[0] * r[0] + r[1] * r[1] + r[2] * r[2] + r[3] * r[3])
            if (n > 0f) { r[0] /= n; r[1] /= n; r[2] /= n; r[3] /= n }
            return r
        }

        /** Row-major 3x3 rotation matrix of a unit quaternion (x,y,z,w). */
        fun matrix(x: Float, y: Float, z: Float, w: Float): FloatArray {
            val xx = x * x; val yy = y * y; val zz = z * z
            val xy = x * y; val xz = x * z; val yz = y * z
            val wx = w * x; val wy = w * y; val wz = w * z
            return floatArrayOf(
                1f - 2f * (yy + zz), 2f * (xy - wz), 2f * (xz + wy),
                2f * (xy + wz), 1f - 2f * (xx + zz), 2f * (yz - wx),
                2f * (xz - wy), 2f * (yz + wx), 1f - 2f * (xx + yy),
            )
        }

        /** Unit quaternion (x,y,z,w) of a row-major rotation matrix. */
        fun quatOf(m: FloatArray): FloatArray {
            val tr = m[0] + m[4] + m[8]
            val q = FloatArray(4)
            if (tr > 0f) {
                val s = sqrt(tr + 1f) * 2f
                q[3] = 0.25f * s
                q[0] = (m[7] - m[5]) / s
                q[1] = (m[2] - m[6]) / s
                q[2] = (m[3] - m[1]) / s
            } else if (m[0] > m[4] && m[0] > m[8]) {
                val s = sqrt(1f + m[0] - m[4] - m[8]) * 2f
                q[3] = (m[7] - m[5]) / s
                q[0] = 0.25f * s
                q[1] = (m[1] + m[3]) / s
                q[2] = (m[2] + m[6]) / s
            } else if (m[4] > m[8]) {
                val s = sqrt(1f + m[4] - m[0] - m[8]) * 2f
                q[3] = (m[2] - m[6]) / s
                q[0] = (m[1] + m[3]) / s
                q[1] = 0.25f * s
                q[2] = (m[5] + m[7]) / s
            } else {
                val s = sqrt(1f + m[8] - m[0] - m[4]) * 2f
                q[3] = (m[3] - m[1]) / s
                q[0] = (m[2] + m[6]) / s
                q[1] = (m[5] + m[7]) / s
                q[2] = 0.25f * s
            }
            return q
        }

        /**
         * Euler angles in degrees for three.js order "YXZ" (R = Ry * Rx * Rz), returned as [x, y, z].
         * [m] is a row-major rotation matrix.
         */
        fun eulerYXZ(m: FloatArray): FloatArray {
            val m23 = m[5].coerceIn(-1f, 1f)
            val x = asin(-m23.toDouble())
            val y: Double
            val z: Double
            if (abs(m23) < 0.9999999f) {
                y = atan2(m[2].toDouble(), m[8].toDouble())
                z = atan2(m[3].toDouble(), m[4].toDouble())
            } else {
                y = atan2(-m[6].toDouble(), m[0].toDouble())
                z = 0.0
            }
            return floatArrayOf(deg(x), deg(y), deg(z))
        }

        /**
         * Euler angles in degrees for Unity-style order Z, X, Y (R = Ry * Rx * Rz) in a left-handed
         * y-up system, from the camera's [right], [up] and [fwd] axes (world space). Returns [x, y, z].
         */
        fun eulerZXY(right: FloatArray, up: FloatArray, fwd: FloatArray): FloatArray {
            val x = asin((-fwd[1]).coerceIn(-1f, 1f).toDouble())
            val y: Double
            val z: Double
            if (abs(fwd[1]) < 0.999999f) {
                y = atan2(fwd[0].toDouble(), fwd[2].toDouble())
                z = atan2(right[1].toDouble(), up[1].toDouble())
            } else {
                y = atan2(-right[2].toDouble(), right[0].toDouble())
                z = 0.0
            }
            return floatArrayOf(deg(x), deg(y), deg(z))
        }

        private fun deg(r: Double): Float = (r * 180.0 / PI).toFloat()

        /** Shifts [a] by multiples of 360 so it stays within 180 degrees of [prev]. */
        fun unwrap(a: Float, prev: Float): Float {
            var v = a
            while (v - prev > 180f) v -= 360f
            while (v - prev < -180f) v += 360f
            return v
        }
    }
}
