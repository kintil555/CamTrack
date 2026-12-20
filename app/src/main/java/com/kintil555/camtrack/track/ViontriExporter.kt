package com.kintil555.camtrack.track

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Viontri (web) imports camera animation as a Mine-imator style `.miframes` JSON.
 *
 * Reverse-engineered from the Viontri app bundle:
 *  - file: { format, tempo, length, created_in, keyframes: [ { position, part_name, values } ] }
 *  - `position` is a frame number counted from the playhead; `tempo` is the frame rate.
 *  - `values` are offsets added to the part's current transform: POS_X/POS_Y/POS_Z and ROT_X/ROT_Y/ROT_Z.
 *    Viontri swaps the Mine-imator axes (Y and Z) when applying them, so three.js y-up
 *    position (x, y, z) is written as POS_X = x, POS_Y = z, POS_Z = y, and Euler rotation
 *    (x, y, z) as ROT_X = x, ROT_Y = z, ROT_Z = y.
 *  - Viontri cameras are three.js cameras: they look down -Z and use Euler order YXZ in degrees,
 *    which matches the ARCore camera pose, so no handedness change is needed.
 *  - Scene units are 1/16 block, so metres are scaled by [UNITS_PER_METER].
 * The part is found by name (case-insensitive), so [PART_NAME] must match the camera's name in Viontri.
 */
object ViontriExporter {
    const val PART_NAME = "Camera"
    const val UNITS_PER_METER = 16f

    fun toMiframes(path: CameraPath, partName: String = PART_NAME): String {
        val tempo = path.fps.roundToInt().coerceIn(1, 240)
        val poses = path.resample(tempo.toFloat())
        val sb = StringBuilder(poses.size * 220 + 256)
        sb.append("{\"format\":\"camtrack-1\",\"created_in\":\"CamTrack\",\"tempo\":").append(tempo)
        sb.append(",\"length\":").append(maxOf(poses.size - 1, 0))
        sb.append(",\"keyframes\":[")
        var ex = 0f
        var ey = 0f
        var ez = 0f
        poses.forEachIndexed { i, p ->
            val e = CameraPath.eulerYXZ(CameraPath.matrix(p.qx, p.qy, p.qz, p.qw))
            if (i == 0) { ex = e[0]; ey = e[1]; ez = e[2] } else {
                ex = CameraPath.unwrap(e[0], ex)
                ey = CameraPath.unwrap(e[1], ey)
                ez = CameraPath.unwrap(e[2], ez)
            }
            if (i > 0) sb.append(',')
            sb.append("{\"position\":").append(i)
            sb.append(",\"part_name\":\"").append(partName.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
            sb.append(",\"values\":{")
            if (path.hasPosition) {
                sb.append("\"POS_X\":").append(n(p.px * UNITS_PER_METER))
                sb.append(",\"POS_Y\":").append(n(p.pz * UNITS_PER_METER))
                sb.append(",\"POS_Z\":").append(n(p.py * UNITS_PER_METER)).append(',')
            }
            sb.append("\"ROT_X\":").append(n(ex))
            sb.append(",\"ROT_Y\":").append(n(ez))
            sb.append(",\"ROT_Z\":").append(n(ey))
            sb.append(",\"TRANSITION\":\"linear\"}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun n(v: Float): String = String.format(Locale.US, "%.5f", v)
}
