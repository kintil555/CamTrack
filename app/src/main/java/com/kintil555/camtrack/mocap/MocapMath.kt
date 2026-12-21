package com.kintil555.camtrack.mocap

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Minimal immutable 3D vector (double precision; the solver runs offline, so allocation is fine). */
internal class V3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: V3) = V3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: V3) = V3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = V3(x * s, y * s, z * s)
    infix fun dot(o: V3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: V3) = V3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun len() = sqrt(x * x + y * y + z * z)
    fun norm(fallback: V3 = V3(0.0, 1.0, 0.0)): V3 {
        val l = len()
        return if (l < 1e-9) fallback else V3(x / l, y / l, z / l)
    }

    companion object {
        val ZERO = V3(0.0, 0.0, 0.0)
        fun mid(a: V3, b: V3) = V3((a.x + b.x) * 0.5, (a.y + b.y) * 0.5, (a.z + b.z) * 0.5)
        fun lerp(a: V3, b: V3, t: Double) = V3(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t)
    }
}

/** Unit quaternion (w, x, y, z). */
internal class Q(val w: Double, val x: Double, val y: Double, val z: Double) {
    operator fun times(o: Q) = Q(
        w * o.w - x * o.x - y * o.y - z * o.z,
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
    )

    fun conj() = Q(w, -x, -y, -z)

    fun normalized(): Q {
        val l = sqrt(w * w + x * x + y * y + z * z)
        return if (l < 1e-12) IDENTITY else Q(w / l, x / l, y / l, z / l)
    }

    fun rotate(v: V3): V3 {
        // v' = v + 2w(u x v) + 2 u x (u x v), u = (x, y, z)
        val u = V3(x, y, z)
        val t = (u cross v) * 2.0
        return v + t * w + (u cross t)
    }

    /** Row-major 3x3 rotation matrix. */
    fun matrix(): DoubleArray {
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        return doubleArrayOf(
            1 - 2 * (yy + zz), 2 * (xy - wz), 2 * (xz + wy),
            2 * (xy + wz), 1 - 2 * (xx + zz), 2 * (yz - wx),
            2 * (xz - wy), 2 * (yz + wx), 1 - 2 * (xx + yy),
        )
    }

    /**
     * Euler angles (degrees) for the BVH channel order Zrotation Xrotation Yrotation, i.e.
     * R = Rz(z) * Rx(x) * Ry(y). Returns [z, x, y].
     */
    fun eulerZXY(): DoubleArray {
        val m = matrix()
        val sx = m[7].coerceIn(-1.0, 1.0)
        val ax = asin(sx)
        val ay: Double
        val az: Double
        if (abs(sx) > 0.999999) {
            // Gimbal lock: fold the Y rotation into Z.
            ay = 0.0
            az = atan2(m[3], m[0])
        } else {
            ay = atan2(-m[6], m[8])
            az = atan2(-m[1], m[4])
        }
        return doubleArrayOf(Math.toDegrees(az), Math.toDegrees(ax), Math.toDegrees(ay))
    }

    companion object {
        val IDENTITY = Q(1.0, 0.0, 0.0, 0.0)

        /** Shortest rotation taking unit vector [a] onto unit vector [b]. */
        fun arc(a: V3, b: V3): Q {
            val d = a dot b
            if (d < -0.999999) {
                var axis = V3(1.0, 0.0, 0.0) cross a
                if (axis.len() < 1e-6) axis = V3(0.0, 1.0, 0.0) cross a
                axis = axis.norm()
                return Q(0.0, axis.x, axis.y, axis.z)
            }
            val c = a cross b
            return Q(1.0 + d, c.x, c.y, c.z).normalized()
        }

        /** Rotation whose columns are the orthonormal basis [bx], [by], [bz]. */
        fun fromBasis(bx: V3, by: V3, bz: V3): Q {
            val m00 = bx.x; val m10 = bx.y; val m20 = bx.z
            val m01 = by.x; val m11 = by.y; val m21 = by.z
            val m02 = bz.x; val m12 = bz.y; val m22 = bz.z
            val tr = m00 + m11 + m22
            val q = if (tr > 0.0) {
                val s = sqrt(tr + 1.0) * 2.0
                Q(0.25 * s, (m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s)
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1.0 + m00 - m11 - m22) * 2.0
                Q((m21 - m12) / s, 0.25 * s, (m01 + m10) / s, (m02 + m20) / s)
            } else if (m11 > m22) {
                val s = sqrt(1.0 + m11 - m00 - m22) * 2.0
                Q((m02 - m20) / s, (m01 + m10) / s, 0.25 * s, (m12 + m21) / s)
            } else {
                val s = sqrt(1.0 + m22 - m00 - m11) * 2.0
                Q((m10 - m01) / s, (m02 + m20) / s, (m12 + m21) / s, 0.25 * s)
            }
            return q.normalized()
        }

        fun slerp(a: Q, b0: Q, t: Double): Q {
            var b = b0
            var d = a.w * b.w + a.x * b.x + a.y * b.y + a.z * b.z
            if (d < 0.0) {
                b = Q(-b.w, -b.x, -b.y, -b.z)
                d = -d
            }
            if (d > 0.9995) {
                return Q(
                    a.w + (b.w - a.w) * t, a.x + (b.x - a.x) * t,
                    a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t,
                ).normalized()
            }
            val th = acos(min(1.0, d))
            val s = sin(th)
            val k0 = sin((1 - t) * th) / s
            val k1 = sin(t * th) / s
            return Q(a.w * k0 + b.w * k1, a.x * k0 + b.x * k1, a.y * k0 + b.y * k1, a.z * k0 + b.z * k1)
        }
    }
}

internal fun median(v: DoubleArray): Double {
    if (v.isEmpty()) return 0.0
    val s = v.sortedArray()
    return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) * 0.5
}

internal fun clampD(v: Double, lo: Double, hi: Double) = max(lo, min(hi, v))
