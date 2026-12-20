package com.kintil555.camtrack.track

import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Builds a Prisma 3D project (`.prisma`) holding one camera with its animation clip.
 *
 * Reverse-engineered from a real project:
 *  - A `.prisma` file is a zip: `<projectId>/.meta` (plain JSON summary), `project.proj`,
 *    `content/<objectId>.pobject`, `clip/<clipId>.pclip` and `res/`.
 *  - Every binary file is the 4 bytes 14 D3 82 1B followed by one MessagePack value.
 *  - project.proj = [settings, objects, materials, animatedGroups, float]; a .pobject is
 *    [rootId, [objects], []]; a .pclip is [id, name, curves, length, kind, bool, [], float, nil].
 *  - Components are stored as [typeName, [[property, jsonValue, typeName], ...]].
 *  - Curves are keyed "<objectId>/transform.localPosition" etc. Each value is [[x, y, z], nil] where a
 *    curve is [keys, 8, 8] and a key is [time, value, inTangent, outTangent, 0, weight, weight].
 *  - The scene is y-up and left-handed (Unity style): the camera sample looks down +Z with Euler angles
 *    in degrees, order Z, X, Y. ARCore is right-handed with the camera looking down -Z, so Z is mirrored.
 */
object PrismaExporter {
    private val MAGIC = byteArrayOf(0x14, 0xD3.toByte(), 0x82.toByte(), 0x1B)
    private const val CAMERA_KIND_ID = "c6bc96fa169d4a37937d0732e853f04e"
    private const val CLIP_NAME = "Animasi"
    private const val WEIGHT = 0.37037035f

    private class Frame(val t: Float, val px: Float, val py: Float, val pz: Float, val ex: Float, val ey: Float, val ez: Float)

    fun build(path: CameraPath, name: String): ByteArray {
        val rate = path.fps.roundToInt().coerceIn(1, 120)
        val frames = convert(path.resample(rate.toFloat()))
        val first = frames.first()
        val last = frames.last()
        val dur = last.t

        val projectId = id()
        val cameraId = id()
        val clipId = id()
        val fov = path.vfovDeg

        val proj = MsgPack()
        proj.array(5)
        // Settings: width, height, fps, ..., two background colours.
        val portrait = path.aspect < 1f
        proj.array(10)
        proj.int(if (portrait) 720 else 1280).int(if (portrait) 1280 else 720).int(rate)
        proj.float(-1f).float(-1f).int(-1)
        proj.array(4).float(0.7731092572212219f).float(0.7932773232460022f).float(0.800000011920929f).float(1f)
        proj.array(4).float(0.6441489458084106f).float(0.6851063966751099f).float(0.699999988079071f).float(1f)
        proj.float(1f).float(1f)
        proj.array(1)
        cameraObject(proj, cameraId, name, first, fov)
        proj.array(0)
        proj.array(1)
        proj.array(3).str(cameraId)
        proj.array(1)
        clipMeta(proj, clipId, dur)
        proj.array(2)
        pathNode(proj, first.px, first.py, first.pz, 0f, 0f, clipId, 1)
        val dx = last.px - first.px
        val dy = last.py - first.py
        val dz = last.pz - first.pz
        pathNode(proj, last.px, last.py, last.pz, sqrt(dx * dx + dy * dy + dz * dz), dur, clipId, 2)
        proj.float(53.48444747924805f)

        val obj = MsgPack()
        obj.array(3).str(cameraId)
        obj.array(1)
        cameraObject(obj, cameraId, name, first, fov)
        obj.array(0)

        val clip = MsgPack()
        clip.array(9).str(clipId).str(CLIP_NAME)
        clip.map(2)
        clip.str("$cameraId/transform.localPosition")
        curves(clip, frames, { it.px }, { it.py }, { it.pz })
        clip.str("$cameraId/transform.localEulerAnglesHint")
        curves(clip, frames, { it.ex }, { it.ey }, { it.ez })
        clip.float(dur).str("camera").bool(false).array(0).float(999999f).nil()

        val projBytes = proj.toByteArray()
        val objBytes = obj.toByteArray()
        val clipBytes = clip.toByteArray()
        val size = projBytes.size + objBytes.size + clipBytes.size + 12
        val meta = "{\"projectName\":${jsonStr(name)},\"animationFormat\":\"\",\"category\":\"\"," +
            "\"animationTime\":$dur,\"referenceId\":\"\",\"usedPresets\":[\"$CAMERA_KIND_ID\"]," +
            "\"usedClips\":[\"$clipId\"],\"usedRootContents\":[\"$cameraId\"],\"projectMinutes\":0," +
            "\"isModelingProject\":false,\"projectSizeInBytes\":$size,\"videoOutputDuration\":0.0," +
            "\"videoOutputResolution\":\"\"}"

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("$projectId/.meta"))
            z.write(meta.toByteArray(Charsets.UTF_8))
            z.closeEntry()
            put(z, "$projectId/project.proj", projBytes)
            put(z, "$projectId/content/$cameraId.pobject", objBytes)
            put(z, "$projectId/clip/$clipId.pclip", clipBytes)
        }
        return out.toByteArray()
    }

    /** ARCore y-up right-handed poses -> Prisma y-up left-handed poses with unwrapped Euler angles. */
    private fun convert(poses: List<CameraPath.Pose>): List<Frame> {
        val out = ArrayList<Frame>(poses.size)
        var ex = 0f
        var ey = 0f
        var ez = 0f
        poses.forEachIndexed { i, p ->
            val m = CameraPath.matrix(p.qx, p.qy, p.qz, p.qw)
            // Camera axes in world space (columns of m); mirror Z, and the view direction is -Z of the camera.
            val right = floatArrayOf(m[0], m[3], -m[6])
            val up = floatArrayOf(m[1], m[4], -m[7])
            val fwd = floatArrayOf(-m[2], -m[5], m[8])
            val e = CameraPath.eulerZXY(right, up, fwd)
            if (i == 0) { ex = e[0]; ey = e[1]; ez = e[2] } else {
                ex = CameraPath.unwrap(e[0], ex)
                ey = CameraPath.unwrap(e[1], ey)
                ez = CameraPath.unwrap(e[2], ez)
            }
            out.add(Frame(p.time, p.px, p.py, -p.pz, ex, ey, ez))
        }
        return out
    }

    private fun cameraObject(w: MsgPack, id: String, name: String, f: Frame, fov: Float) {
        w.array(9).str(id).str(name)
        w.array(2)
        w.array(2).str("PTransform")
        w.array(3)
        prop(w, "localPosition", vec(f.px, f.py, f.pz), "Vector3")
        prop(w, "localEulerAnglesHint", vec(f.ex, f.ey, f.ez), "Vector3")
        prop(w, "localScale", vec(1f, 1f, 1f), "Vector3")
        w.array(2).str("PCamera")
        w.array(6)
        prop(w, "fieldOfView", num(fov), "Single")
        prop(w, "background", "{\"r\":0.0,\"g\":0.0,\"b\":0.0,\"a\":1.0}", "Color")
        prop(w, "orthographic", "False", "Boolean")
        prop(w, "orthographicSize", "5", "Single")
        prop(w, "gateFit", "None", "GateFitMode")
        prop(w, "sensorSize", "{\"x\":0.0,\"y\":0.0}", "Vector2")
        w.nil().bool(true).str("camera").str(CAMERA_KIND_ID).nil().bool(true)
    }

    private fun prop(w: MsgPack, key: String, value: String, type: String) {
        w.array(3).str(key).str(value).str(type)
    }

    private fun clipMeta(w: MsgPack, clipId: String, dur: Float) {
        w.array(15).str(clipId).str(CLIP_NAME)
        w.float(0f).float(0f).float(dur).float(0f)
        w.array(0)
        w.array(3).float(0f).float(0f).float(0f)
        w.float(0f).bool(true).float(0f).nil()
        w.array(3).float(1f).float(1f).float(1f)
        w.float(1f).float(999999f)
    }

    private fun pathNode(w: MsgPack, x: Float, y: Float, z: Float, dist: Float, time: Float, clipId: String, index: Int) {
        w.array(5)
        w.array(3).float(x).float(y).float(z)
        w.float(dist).float(time).str(clipId).int(index)
    }

    /** Writes [[x, y, z], nil] where each axis is a curve [keys, 8, 8]. */
    private fun curves(w: MsgPack, frames: List<Frame>, x: (Frame) -> Float, y: (Frame) -> Float, z: (Frame) -> Float) {
        w.array(2)
        w.array(3)
        for (axis in listOf(x, y, z)) curve(w, frames, axis)
        w.nil()
    }

    private fun curve(w: MsgPack, frames: List<Frame>, v: (Frame) -> Float) {
        w.array(3)
        w.array(frames.size)
        val n = frames.size
        for (i in 0 until n) {
            val prev = frames[maxOf(i - 1, 0)]
            val next = frames[minOf(i + 1, n - 1)]
            val dt = next.t - prev.t
            val slope = if (dt > 0f) (v(next) - v(prev)) / dt else 0f
            w.array(7).float(frames[i].t).float(v(frames[i])).float(slope).float(slope).int(0)
            w.float(if (i == n - 1) 0f else WEIGHT).float(if (i == 0) 0f else 0.37f)
        }
        w.int(8).int(8)
    }

    private fun put(z: ZipOutputStream, name: String, body: ByteArray) {
        z.putNextEntry(ZipEntry(name))
        z.write(MAGIC)
        z.write(body)
        z.closeEntry()
    }

    private fun jsonStr(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ") + "\""

    private fun id(): String = UUID.randomUUID().toString().replace("-", "")

    private fun num(v: Float): String = String.format(Locale.US, "%.6f", v)

    private fun vec(x: Float, y: Float, z: Float): String = "{\"x\":${num(x)},\"y\":${num(y)},\"z\":${num(z)}}"
}
