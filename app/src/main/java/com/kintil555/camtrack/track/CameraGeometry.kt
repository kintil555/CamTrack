package com.kintil555.camtrack.track

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Physical back-camera data. [devToCam] maps device axes (x right, y up, z out of screen) to the
 * analysis buffer axes (x right, y down, z forward) for this sensor's mounting angle.
 */
class CameraGeometry(
    val focalMm: Float,
    sensorWMm: Float,
    sensorHMm: Float,
    val sensorOrientation: Int,
) {
    val sensorLongMm = max(sensorWMm, sensorHMm)
    val sensorShortMm = min(sensorWMm, sensorHMm)
    val devToCam: FloatArray = when (((sensorOrientation % 360) + 360) % 360) {
        90 -> floatArrayOf(0f, -1f, 0f, -1f, 0f, 0f, 0f, 0f, -1f)
        270 -> floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, -1f)
        180 -> floatArrayOf(-1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, -1f)
        else -> floatArrayOf(1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f)
    }

    /** Focal length in pixels for a buffer whose long side is [longPx]. */
    fun focalPx(longPx: Int): Float = focalMm / sensorLongMm * longPx

    companion object {
        fun query(ctx: Context): CameraGeometry? = try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var res: CameraGeometry? = null
            for (id in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: continue
                val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: continue
                val o = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                if (f > 0f && s.width > 0f && s.height > 0f) {
                    res = CameraGeometry(f, s.width, s.height, o)
                    break
                }
            }
            res
        } catch (e: Exception) {
            null
        }
    }
}

/** Tiny 3x3 row-major matrix / quaternion (w,x,y,z) helpers. Output arrays must not alias inputs. */
object Rot {
    fun quatToMat(q: FloatArray, m: FloatArray) {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        m[0] = 1f - 2f * (y * y + z * z); m[1] = 2f * (x * y - z * w); m[2] = 2f * (x * z + y * w)
        m[3] = 2f * (x * y + z * w); m[4] = 1f - 2f * (x * x + z * z); m[5] = 2f * (y * z - x * w)
        m[6] = 2f * (x * z - y * w); m[7] = 2f * (y * z + x * w); m[8] = 1f - 2f * (x * x + y * y)
    }

    /** o = a * b */
    fun mul(a: FloatArray, b: FloatArray, o: FloatArray) {
        for (i in 0..2) for (j in 0..2) {
            o[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
        }
    }

    /** o = a * b^T */
    fun mulBT(a: FloatArray, b: FloatArray, o: FloatArray) {
        for (i in 0..2) for (j in 0..2) {
            o[i * 3 + j] = a[i * 3] * b[j * 3] + a[i * 3 + 1] * b[j * 3 + 1] + a[i * 3 + 2] * b[j * 3 + 2]
        }
    }

    /** o = a^T * b */
    fun mulAT(a: FloatArray, b: FloatArray, o: FloatArray) {
        for (i in 0..2) for (j in 0..2) {
            o[i * 3 + j] = a[i] * b[j] + a[3 + i] * b[3 + j] + a[6 + i] * b[6 + j]
        }
    }

    /** Rotation about z by [deg] (multiples of 90), transposed. Maps upright -> buffer image axes. */
    fun rzT(deg: Int, o: FloatArray) {
        val r = Math.toRadians(deg.toDouble())
        val c = Math.round(cos(r)).toFloat()
        val s = Math.round(sin(r)).toFloat()
        o[0] = c; o[1] = s; o[2] = 0f
        o[3] = -s; o[4] = c; o[5] = 0f
        o[6] = 0f; o[7] = 0f; o[8] = 1f
    }

    fun matToQuat(m: FloatArray, q: FloatArray) {
        val tr = m[0] + m[4] + m[8]
        if (tr > 0f) {
            val s = sqrt(tr + 1f) * 2f
            q[0] = 0.25f * s; q[1] = (m[7] - m[5]) / s; q[2] = (m[2] - m[6]) / s; q[3] = (m[3] - m[1]) / s
        } else if (m[0] > m[4] && m[0] > m[8]) {
            val s = sqrt(1f + m[0] - m[4] - m[8]) * 2f
            q[0] = (m[7] - m[5]) / s; q[1] = 0.25f * s; q[2] = (m[1] + m[3]) / s; q[3] = (m[2] + m[6]) / s
        } else if (m[4] > m[8]) {
            val s = sqrt(1f + m[4] - m[0] - m[8]) * 2f
            q[0] = (m[2] - m[6]) / s; q[1] = (m[1] + m[3]) / s; q[2] = 0.25f * s; q[3] = (m[5] + m[7]) / s
        } else {
            val s = sqrt(1f + m[8] - m[0] - m[4]) * 2f
            q[0] = (m[3] - m[1]) / s; q[1] = (m[2] + m[6]) / s; q[2] = (m[5] + m[7]) / s; q[3] = 0.25f * s
        }
    }
}
