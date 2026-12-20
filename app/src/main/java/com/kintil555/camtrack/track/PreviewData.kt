package com.kintil555.camtrack.track

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import java.io.InputStreamReader
import kotlin.math.atan
import kotlin.math.sqrt

/**
 * Camera motion of one saved project, ready to draw in 3D (right-handed, y-up world).
 *
 * pos   : 3 floats per frame (x, y, z). All zero when the file has rotation only.
 * basis : 9 floats per frame: camera right, up, forward (unit vectors in the same world).
 */
class PreviewData(
    val t: FloatArray,
    val pos: FloatArray,
    val basis: FloatArray,
    val hfov: Float,
    val vfov: Float,
    val hasPosition: Boolean,
    val tracks: Int,
    val duration: Float,
) {
    val n: Int get() = t.size

    fun pathLength(): Float {
        var s = 0f
        for (i in 1 until n) {
            val dx = pos[3 * i] - pos[3 * i - 3]
            val dy = pos[3 * i + 1] - pos[3 * i - 2]
            val dz = pos[3 * i + 2] - pos[3 * i - 1]
            s += sqrt(dx * dx + dy * dy + dz * dz)
        }
        return s
    }

    private class Raw {
        var orientation = "portrait"
        var duration = 0f
        var hfov = 0f
        var vfov = 0f
        var focal = 0f
        var sensorLong = 0f
        var sensorShort = 0f
        var poseT = FloatArray(0)
        var poseP = FloatArray(0)
        var rotT = FloatArray(0)
        var rotQ = FloatArray(0)
        var tracks = 0
    }

    companion object {
        /** Returns null when the file has neither an ARCore pose (v3) nor a gyro rotation (v2). */
        fun load(ctx: Context, uri: Uri): PreviewData? {
            val raw = Raw()
            val stream = ctx.contentResolver.openInputStream(uri) ?: error("Cannot open file")
            JsonReader(InputStreamReader(stream, Charsets.UTF_8).buffered()).use { r ->
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "orientation" -> if (r.peek() == JsonToken.STRING) raw.orientation = r.nextString() else r.skipValue()
                        "duration" -> raw.duration = r.num()
                        "camera" -> readCamera(r, raw)
                        "pose" -> readPair(r, "t", "p") { a, b -> raw.poseT = a; raw.poseP = b }
                        "rotation" -> readPair(r, "t", "q") { a, b -> raw.rotT = a; raw.rotQ = b }
                        "tracks" -> if (r.peek() == JsonToken.BEGIN_ARRAY) {
                            r.beginArray()
                            while (r.hasNext()) { r.skipValue(); raw.tracks++ }
                            r.endArray()
                        } else r.skipValue()
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }
            return build(raw)
        }

        private fun JsonReader.num(): Float =
            if (peek() == JsonToken.NUMBER) nextDouble().toFloat() else { skipValue(); 0f }

        private fun JsonReader.floats(): FloatArray {
            if (peek() != JsonToken.BEGIN_ARRAY) { skipValue(); return FloatArray(0) }
            var a = FloatArray(256)
            var n = 0
            beginArray()
            while (hasNext()) {
                if (n == a.size) a = a.copyOf(n * 2)
                a[n++] = nextDouble().toFloat()
            }
            endArray()
            return a.copyOf(n)
        }

        private fun readCamera(r: JsonReader, raw: Raw) {
            if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return }
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "hfov" -> raw.hfov = r.num()
                    "vfov" -> raw.vfov = r.num()
                    "focal_mm" -> raw.focal = r.num()
                    "sensor_long_mm" -> raw.sensorLong = r.num()
                    "sensor_short_mm" -> raw.sensorShort = r.num()
                    else -> r.skipValue()
                }
            }
            r.endObject()
        }

        private fun readPair(r: JsonReader, ka: String, kb: String, set: (FloatArray, FloatArray) -> Unit) {
            if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return }
            var a = FloatArray(0)
            var b = FloatArray(0)
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    ka -> a = r.floats()
                    kb -> b = r.floats()
                    else -> r.skipValue()
                }
            }
            r.endObject()
            set(a, b)
        }

        /** v3: unit-quaternion rotation of (vx,vy,vz) written to out[o..o+2]. */
        private fun rot(qx: Float, qy: Float, qz: Float, qw: Float, vx: Float, vy: Float, vz: Float, out: FloatArray, o: Int) {
            val tx = 2f * (qy * vz - qz * vy)
            val ty = 2f * (qz * vx - qx * vz)
            val tz = 2f * (qx * vy - qy * vx)
            out[o] = vx + qw * tx + (qy * tz - qz * ty)
            out[o + 1] = vy + qw * ty + (qz * tx - qx * tz)
            out[o + 2] = vz + qw * tz + (qx * ty - qy * tx)
        }

        private fun build(raw: Raw): PreviewData? {
            val v3 = raw.poseT.isNotEmpty() && raw.poseP.size >= raw.poseT.size * 7
            val v2 = !v3 && raw.rotT.isNotEmpty() && raw.rotQ.size >= raw.rotT.size * 4
            if (!v3 && !v2) return null

            if (v3) {
                val n = raw.poseT.size
                val pos = FloatArray(n * 3)
                val basis = FloatArray(n * 9)
                for (i in 0 until n) {
                    val p = raw.poseP
                    val o = 7 * i
                    pos[3 * i] = p[o]; pos[3 * i + 1] = p[o + 1]; pos[3 * i + 2] = p[o + 2]
                    // ARCore camera: +X right, +Y up, looks down -Z.
                    rot(p[o + 3], p[o + 4], p[o + 5], p[o + 6], 1f, 0f, 0f, basis, 9 * i)
                    rot(p[o + 3], p[o + 4], p[o + 5], p[o + 6], 0f, 1f, 0f, basis, 9 * i + 3)
                    rot(p[o + 3], p[o + 4], p[o + 5], p[o + 6], 0f, 0f, -1f, basis, 9 * i + 6)
                }
                val h = if (raw.hfov > 0.01f) raw.hfov else 1.0f
                val v = if (raw.vfov > 0.01f) raw.vfov else 0.6f
                return PreviewData(raw.poseT, pos, basis, h, v, true, raw.tracks, raw.duration)
            }

            // v2: q = (w,x,y,z) world<-camera, camera x right / y down / z forward, world z-up.
            val n = raw.rotT.size
            val pos = FloatArray(n * 3)
            val basis = FloatArray(n * 9)
            val tmp = FloatArray(3)
            for (i in 0 until n) {
                val w = raw.rotQ[4 * i]
                val x = raw.rotQ[4 * i + 1]
                val y = raw.rotQ[4 * i + 2]
                val z = raw.rotQ[4 * i + 3]
                val axes = floatArrayOf(1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 1f)
                for (k in 0 until 3) {
                    rot(x, y, z, w, axes[3 * k], axes[3 * k + 1], axes[3 * k + 2], tmp, 0)
                    // z-up -> y-up
                    basis[9 * i + 3 * k] = tmp[0]
                    basis[9 * i + 3 * k + 1] = tmp[2]
                    basis[9 * i + 3 * k + 2] = -tmp[1]
                }
            }
            val portrait = raw.orientation != "landscape"
            val sw = if (portrait) raw.sensorShort else raw.sensorLong
            val sh = if (portrait) raw.sensorLong else raw.sensorShort
            val h = if (raw.focal > 0f && sw > 0f) 2f * atan(sw / (2f * raw.focal)) else 1.0f
            val v = if (raw.focal > 0f && sh > 0f) 2f * atan(sh / (2f * raw.focal)) else 0.6f
            return PreviewData(raw.rotT, pos, basis, h, v, false, raw.tracks, raw.duration)
        }
    }
}
