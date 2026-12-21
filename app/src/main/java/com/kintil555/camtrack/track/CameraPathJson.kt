package com.kintil555.camtrack.track

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan

/** Reads the camera motion out of a CamTrack session JSON (see [TrackExporter.toJson]). */
object CameraPathJson {

    /** Returns null when the file has no camera motion (v1 files only hold 2D tracks). */
    fun parse(json: String): CameraPath? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (o.optString("format") != "camtrack") return null
        val fps = o.optDouble("fps", 30.0).toFloat().coerceIn(1f, 240f)
        val portrait = o.optString("orientation") != "landscape"
        val aw = o.optDouble("aspect_w", if (portrait) 9.0 else 16.0).toFloat()
        val ah = o.optDouble("aspect_h", if (portrait) 16.0 else 9.0).toFloat()
        val aspect = if (ah > 0f) aw / ah else 16f / 9f
        val cam = o.optJSONObject("camera") ?: return null

        val pose = o.optJSONObject("pose")
        if (pose != null) {
            val t = floats(pose.optJSONArray("t"))
            val p = floats(pose.optJSONArray("p"))
            if (t.isEmpty() || p.size < t.size * 7) return null
            val pos = FloatArray(t.size * 3)
            val q = FloatArray(t.size * 4)
            for (i in t.indices) {
                pos[3 * i] = p[7 * i]; pos[3 * i + 1] = p[7 * i + 1]; pos[3 * i + 2] = p[7 * i + 2]
                q[4 * i] = p[7 * i + 3]; q[4 * i + 1] = p[7 * i + 4]; q[4 * i + 2] = p[7 * i + 5]; q[4 * i + 3] = p[7 * i + 6]
            }
            val hfov = cam.optDouble("hfov", 0.0).toFloat().let { if (it > 0.01f) it else 1.0f }
            return CameraPath(t, pos, q, hfov, aspect, fps).cleaned()
        }

        val rot = o.optJSONObject("rotation") ?: return null
        val t = floats(rot.optJSONArray("t"))
        val q = floats(rot.optJSONArray("q"))
        if (t.isEmpty() || q.size < t.size * 4) return null
        // v2: q = (w,x,y,z), world z-up, camera x right / y down / z forward. Convert to y-up, camera looking down -Z.
        val flip = floatArrayOf(1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f)
        val zUpToYUp = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, -1f, 0f)
        val out = FloatArray(t.size * 4)
        for (i in t.indices) {
            val m = mul(zUpToYUp, mul(CameraPath.matrix(q[4 * i + 1], q[4 * i + 2], q[4 * i + 3], q[4 * i]), flip))
            val r = CameraPath.quatOf(m)
            out[4 * i] = r[0]; out[4 * i + 1] = r[1]; out[4 * i + 2] = r[2]; out[4 * i + 3] = r[3]
        }
        val focal = cam.optDouble("focal_mm", 0.0)
        val sl = cam.optDouble("sensor_long_mm", 0.0)
        val ss = cam.optDouble("sensor_short_mm", 0.0)
        val sw = if (portrait) ss else sl
        val hfov = if (focal > 0.0 && sw > 0.0) (2.0 * atan(sw / (2.0 * focal))).toFloat() else 1.0f
        return CameraPath(t, FloatArray(t.size * 3), out, hfov, aspect, fps).also { it.hasPosition = false }.cleaned()
    }

    private fun floats(a: JSONArray?): FloatArray {
        if (a == null) return FloatArray(0)
        return FloatArray(a.length()) { a.optDouble(it, 0.0).toFloat() }
    }

    private fun mul(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(9)
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0f
            for (k in 0 until 3) s += a[3 * i + k] * b[3 * k + j]
            r[3 * i + j] = s
        }
        return r
    }
}
