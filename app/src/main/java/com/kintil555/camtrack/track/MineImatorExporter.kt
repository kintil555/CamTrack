package com.kintil555.camtrack.track

import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Mine-imator `.miframes` camera animation, written from Mine-imator's own source
 * (stuffbydavid/mine-imator: keyframes_save, action_tl_keyframes_load_file, render_update_camera).
 *
 *  - File: { format, created_in, is_model, tempo, length, keyframes: [ { position, values } ] }.
 *    `format` 26 is the first JSON keyframe format (Mine-imator 1.1.0); newer versions load it.
 *    Without `part_name` the keyframes go onto the selected timeline, at the playhead.
 *  - Unlike Viontri, `values` are absolute (a missing value falls back to the timeline default),
 *    so every keyframe carries position, rotation and CAM_FOV.
 *  - World is z-up, 1 block = 16 units (1 m = 16). The camera looks down its local +Y with +Z up
 *    and +X right. ARCore (x right, y up, camera looks down -Z) maps to Mine-imator as
 *    X = x, Y = -z, Z = y, a proper rotation, so nothing is mirrored.
 *  - Rotation values are degrees with R = Rz(-ROT_Z) * Rx(-ROT_X) * Ry(-ROT_Y) in standard
 *    column-vector matrices: ROT_Z yaw, ROT_X pitch (positive looks down), ROT_Y roll. This was
 *    derived from the work-camera code (tl_value_spawn) and checked against all axis orders and signs.
 *  - CAM_FOV is the vertical field of view in degrees.
 */
object MineImatorExporter {
    const val UNITS_PER_METER = 16f
    private const val FORMAT = 26

    // ARCore world -> Mine-imator world, and Mine-imator camera axes -> ARCore camera axes (row-major).
    private val WORLD = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
    private val CAMERA = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, -1f, 0f)

    fun toMiframes(path: CameraPath): String {
        val tempo = path.fps.roundToInt().coerceIn(1, 240)
        val poses = path.resample(tempo.toFloat())
        val fov = path.vfovDeg
        val sb = StringBuilder(poses.size * 230 + 256)
        sb.append("{\"format\":").append(FORMAT)
        sb.append(",\"created_in\":\"CamTrack\",\"is_model\":false,\"tempo\":").append(tempo)
        sb.append(",\"length\":").append(maxOf(poses.size - 1, 1))
        sb.append(",\"keyframes\":[")
        var ax = 0f
        var ay = 0f
        var az = 0f
        poses.forEachIndexed { i, p ->
            val e = angles(mul(WORLD, mul(CameraPath.matrix(p.qx, p.qy, p.qz, p.qw), CAMERA)))
            if (i == 0) { ax = e[0]; ay = e[1]; az = e[2] } else {
                ax = CameraPath.unwrap(e[0], ax)
                ay = CameraPath.unwrap(e[1], ay)
                az = CameraPath.unwrap(e[2], az)
            }
            if (i > 0) sb.append(',')
            sb.append("{\"position\":").append(i).append(",\"values\":{")
            if (path.hasPosition) {
                sb.append("\"POS_X\":").append(n(p.px * UNITS_PER_METER))
                sb.append(",\"POS_Y\":").append(n(-p.pz * UNITS_PER_METER))
                sb.append(",\"POS_Z\":").append(n(p.py * UNITS_PER_METER)).append(',')
            }
            sb.append("\"ROT_X\":").append(n(ax))
            sb.append(",\"ROT_Y\":").append(n(ay))
            sb.append(",\"ROT_Z\":").append(n(az))
            sb.append(",\"CAM_FOV\":").append(n(fov))
            sb.append(",\"TRANSITION\":\"linear\"}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    /** Mine-imator needs the project size to match the footage for the camera to line up. */
    fun setupInfo(path: CameraPath): String = String.format(
        Locale.US,
        "Mine-imator camera FOV is set by the file (%.1f deg vertical). Set the project size to the video's aspect ratio (%.3f, e.g. 1920x1080 for 16:9).",
        path.vfovDeg, path.aspect,
    )

    /**
     * ROT_X, ROT_Y, ROT_Z in degrees of a Mine-imator camera whose camera-to-world rotation is [m]
     * (row-major). Inverse of R = Rz(-ROT_Z) * Rx(-ROT_X) * Ry(-ROT_Y).
     */
    private fun angles(m: FloatArray): FloatArray {
        val r21 = m[7].coerceIn(-1f, 1f)
        val pitch = asin(r21.toDouble())
        val roll: Double
        val yaw: Double
        if (abs(r21) < 0.9999999f) {
            roll = atan2(-m[6].toDouble(), m[8].toDouble())
            yaw = atan2(-m[1].toDouble(), m[4].toDouble())
        } else {
            roll = 0.0
            yaw = atan2(m[3].toDouble(), m[0].toDouble())
        }
        return floatArrayOf(deg(-pitch), deg(-roll), deg(-yaw))
    }

    private fun deg(r: Double): Float = Math.toDegrees(r).toFloat()

    private fun mul(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(9)
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0f
            for (k in 0 until 3) s += a[3 * i + k] * b[3 * k + j]
            r[3 * i + j] = s
        }
        return r
    }

    private fun n(v: Float): String = String.format(Locale.US, "%.5f", v)
}
