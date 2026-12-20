package com.kintil555.camtrack.track

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore

/** One saved recording: the track JSON plus the paired video, if any. */
data class Project(
    val name: String,
    val json: Uri,
    val video: Uri?,
    val dateMs: Long,
    val size: Long,
)

object ProjectRepo {

    /** Lists CamTrack_*.json saved by this app, newest first. */
    fun list(ctx: Context): List<Project> = runCatching {
        val r = ctx.contentResolver
        val videos = HashMap<String, Uri>()
        val vBase = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        r.query(
            vBase,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("Movies/CamTrack%"),
            null,
        )?.use { c ->
            val id = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nm = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            while (c.moveToNext()) videos[c.getString(nm)] = ContentUris.withAppendedId(vBase, c.getLong(id))
        }

        val out = ArrayList<Project>()
        val dBase = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        r.query(
            dBase,
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.SIZE,
            ),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf(Environment.DIRECTORY_DOWNLOADS + "/CamTrack%", "CamTrack_%.json"),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { c ->
            val id = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nm = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val dt = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val sz = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            while (c.moveToNext()) {
                val name = c.getString(nm).removeSuffix(".json")
                out.add(
                    Project(
                        name = name,
                        json = ContentUris.withAppendedId(dBase, c.getLong(id)),
                        video = videos["$name.mp4"],
                        dateMs = c.getLong(dt) * 1000L,
                        size = c.getLong(sz),
                    ),
                )
            }
        }
        out
    }.getOrDefault(emptyList())

    fun delete(ctx: Context, p: Project) {
        val r = ctx.contentResolver
        runCatching { r.delete(p.json, null, null) }
        p.video?.let { v -> runCatching { r.delete(v, null, null) } }
    }
}
