package com.kintil555.camtrack.track

import android.content.ContentUris
import android.content.ContentValues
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

    /** Prefix every project file carries so [list] can find it. */
    const val PREFIX = "CamTrack_"

    /** The part of a project name the user sees and edits. */
    fun displayName(name: String): String = name.removePrefix(PREFIX)

    /** Cleans user input into a file-safe project name, or null when nothing usable is left. */
    fun cleanName(input: String): String? {
        val t = input.trim().replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").trim(' ', '.', '_').take(60)
        return t.ifEmpty { null }
    }

    /**
     * Renames a project: the track JSON and, if present, the paired video.
     * Returns null on success or a short error message.
     */
    fun rename(ctx: Context, p: Project, input: String): String? {
        val base = cleanName(input) ?: return "Enter a project name."
        val newName = PREFIX + displayName(base)
        if (newName == p.name) return null
        val r = ctx.contentResolver
        if (exists(ctx, MediaStore.Downloads.EXTERNAL_CONTENT_URI, "$newName.json", Environment.DIRECTORY_DOWNLOADS + "/CamTrack%")) {
            return "A project named $newName already exists."
        }
        if (p.video != null && exists(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "$newName.mp4", "Movies/CamTrack%")) {
            return "A video named $newName.mp4 already exists."
        }
        fun setName(uri: Uri, file: String): Boolean = runCatching {
            r.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, file) }, null, null) > 0
        }.getOrDefault(false)

        if (!setName(p.json, "$newName.json")) return "Could not rename the project."
        val video = p.video
        if (video != null && !setName(video, "$newName.mp4")) {
            setName(p.json, "${p.name}.json")
            return "Could not rename the video."
        }
        return null
    }

    private fun exists(ctx: Context, base: Uri, displayName: String, pathLike: String): Boolean = runCatching {
        ctx.contentResolver.query(
            base,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf(displayName, pathLike),
            null,
        )?.use { it.count > 0 } ?: false
    }.getOrDefault(false)
}
