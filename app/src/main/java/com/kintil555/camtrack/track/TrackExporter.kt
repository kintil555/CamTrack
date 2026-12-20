package com.kintil555.camtrack.track

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore

object TrackExporter {

    /**
     * JSON consumed by blender/camtrack_import.py.
     * x/y are normalized to the upright video frame, origin top-left.
     */
    fun toJson(s: SessionSnapshot, video: String?, orientation: String): String {
        val portrait = orientation == "portrait"
        val sb = StringBuilder(s.tracks.sumOf { it.n } * 24 + 256)
        val g = s.geometry
        val v3 = s.poseT.isNotEmpty()
        val v2 = !v3 && g != null && s.rotT.isNotEmpty()
        sb.append("{\"format\":\"camtrack\",\"version\":").append(if (v3) 3 else if (v2) 2 else 1)
        sb.append(",\"video\":").append(if (video == null) "null" else "\"$video\"")
        sb.append(",\"orientation\":\"").append(orientation).append('"')
        sb.append(",\"aspect_w\":").append(if (portrait) 9 else 16)
        sb.append(",\"aspect_h\":").append(if (portrait) 16 else 9)
        sb.append(",\"fps\":").append(r(s.fps))
        sb.append(",\"duration\":").append(r(s.duration))
        sb.append(",\"frames\":").append(s.frames)
        if (v3) {
            sb.append(",\"camera\":{\"hfov\":").append(r(s.fovH)).append(",\"vfov\":").append(r(s.fovV)).append('}')
            sb.append(",\"pose\":{\"t\":[")
            for (i in s.poseT.indices) { if (i > 0) sb.append(','); sb.append(r(s.poseT[i])) }
            sb.append("],\"p\":[")
            for (i in s.poseV.indices) { if (i > 0) sb.append(','); sb.append(r(s.poseV[i])) }
            sb.append("]}")
        } else if (v2 && g != null) {
            sb.append(",\"camera\":{\"focal_mm\":").append(r(g.focalMm))
            sb.append(",\"sensor_long_mm\":").append(r(g.sensorLongMm))
            sb.append(",\"sensor_short_mm\":").append(r(g.sensorShortMm)).append('}')
            sb.append(",\"rotation\":{")
            sb.append("\"t\":[")
            for (i in s.rotT.indices) { if (i > 0) sb.append(','); sb.append(r(s.rotT[i])) }
            sb.append("],\"q\":[")
            for (i in s.rotQ.indices) { if (i > 0) sb.append(','); sb.append(r(s.rotQ[i])) }
            sb.append("]}")
        }
        sb.append(",\"tracks\":[")
        s.tracks.forEachIndexed { i, tr ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":").append(tr.id)
            arr(sb, "t", tr.t, tr.n)
            arr(sb, "x", tr.x, tr.n)
            arr(sb, "y", tr.y, tr.n)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun r(v: Float): String = (Math.round(v * 100000f) / 100000f).toString()

    private fun arr(sb: StringBuilder, key: String, a: FloatArray, n: Int) {
        sb.append(",\"").append(key).append("\":[")
        for (i in 0 until n) {
            if (i > 0) sb.append(',')
            sb.append(r(a[i]))
        }
        sb.append(']')
    }

    /** Saves JSON to Downloads/CamTrack via MediaStore. */
    fun saveJson(ctx: Context, name: String, json: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.json")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CamTrack")
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) } ?: return null
        return uri
    }

    private const val EXPORT_PATH = "Download/Exports/CamTrack/"

    /**
     * Copies a project's json (and video, if any) to Download/Exports/CamTrack so it can be picked up
     * from any file manager or USB. Kept outside Download/CamTrack so the project list never shows duplicates.
     * Returns how many files were written.
     */
    fun saveToDownloads(ctx: Context, p: Project): Int {
        var n = 0
        if (copyToDownloads(ctx, p.json, "${p.name}.json", "application/json")) n++
        val v = p.video
        if (v != null && copyToDownloads(ctx, v, "${p.name}.mp4", "video/mp4")) n++
        return n
    }

    private fun copyToDownloads(ctx: Context, src: Uri, name: String, mime: String): Boolean = runCatching {
        val r = ctx.contentResolver
        val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        runCatching {
            r.delete(
                base,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(name, "Download/Exports/CamTrack%"),
            )
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, EXPORT_PATH)
        }
        val dst = r.insert(base, values) ?: return@runCatching false
        val ok = r.openInputStream(src)?.use { i ->
            r.openOutputStream(dst)?.use { o -> i.copyTo(o); true }
        } ?: false
        if (!ok) runCatching { r.delete(dst, null, null) }
        ok
    }.getOrDefault(false)

    fun share(ctx: Context, video: Uri?, json: Uri) {
        val uris = ArrayList<Uri>()
        if (video != null) uris.add(video)
        uris.add(json)
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Share CamTrack").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(chooser)
    }
}
