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
 * Keyframes without `part_name` are applied to the object selected when "Apply Preset" is used
 * (verified against the Viontri bundle: `__root__` = selected object), so the camera can have any
 * name. [PART_NAME] is only used when a name is passed explicitly.
 */
object ViontriExporter {
    const val PART_NAME = "Camera"
    const val UNITS_PER_METER = 16f

    fun toMiframes(path: CameraPath, partName: String? = null): String {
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
            if (partName != null) {
                sb.append(",\"part_name\":\"").append(partName.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
            }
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

    /**
     * Camera and footage setup for Viontri, which the .miframes format cannot carry:
     * vertical field of view for the camera and the size of a plane that exactly fills the
     * frame at [distance] scene units, for a video texture of the recording.
     */
    fun setupInfo(path: CameraPath, distance: Float = 80f): String {
        val w = 2f * distance * kotlin.math.tan(path.hfov / 2f)
        val h = w / path.aspect
        return String.format(
            Locale.US,
            "Camera FOV (vertical): %.1f deg. Video plane: width %.1f, height %.1f, placed %.0f units in front of the camera.",
            path.vfovDeg, w, h, distance,
        )
    }

    private fun n(v: Float): String = String.format(Locale.US, "%.5f", v)
}
