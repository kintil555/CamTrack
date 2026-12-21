package com.kintil555.camtrack.track

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns

/** Converts a saved CamTrack recording into the file format of another app. */
object PlatformExporter {
    private const val EXPORT_PATH = "Download/Exports/CamTrack/"
    private const val MIME = "application/octet-stream"

    /** [note] carries target specific setup hints (Viontri: camera FOV and video plane size). */
    class Result(val uri: Uri?, val error: String?, val fileName: String?, val note: String? = null)

    /** Display name of a project json without the .json suffix. */
    fun projectName(ctx: Context, json: Uri): String = runCatching {
        ctx.contentResolver.query(json, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.removeSuffix(".json") else null
        }
    }.getOrNull() ?: "CamTrack"

    /** Writes the converted file for [target] to Download/Exports/CamTrack and returns where it went. */
    fun exportToDownloads(ctx: Context, target: ExportTarget, json: Uri, name: String): Result {
        if (target == ExportTarget.BLENDER) return Result(null, "Nothing to convert for Blender.", null)
        val text = runCatching {
            ctx.contentResolver.openInputStream(json)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull() ?: return Result(null, "Could not read the recording.", null)
        val path = CameraPathJson.parse(text)
            ?: return Result(null, "This recording has no camera motion to export.", null)

        val bytes = runCatching {
            when (target) {
                ExportTarget.VIONTRI -> ViontriExporter.toMiframes(path).toByteArray(Charsets.UTF_8)
                ExportTarget.MINE_IMATOR -> MineImatorExporter.toMiframes(path).toByteArray(Charsets.UTF_8)
                ExportTarget.PRISMA -> PrismaExporter.build(path, name)
                ExportTarget.BLENDER -> ByteArray(0)
            }
        }.getOrNull() ?: return Result(null, "Conversion failed.", null)

        val fileName = "$name.${target.extension}"
        val uri = runCatching {
            val r = ctx.contentResolver
            val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            runCatching {
                r.delete(
                    base,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                    arrayOf(fileName, "Download/Exports/CamTrack%"),
                )
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, MIME)
                put(MediaStore.MediaColumns.RELATIVE_PATH, EXPORT_PATH)
            }
            val dst = r.insert(base, values)
            if (dst == null) null else {
                val ok = r.openOutputStream(dst)?.use { it.write(bytes); true } ?: false
                if (ok) dst else { runCatching { r.delete(dst, null, null) }; null }
            }
        }.getOrNull() ?: return Result(null, "Failed to save $fileName.", fileName)
        val saved = fixName(ctx, uri, fileName)
        val note = when (target) {
            ExportTarget.VIONTRI -> ViontriExporter.setupInfo(path)
            ExportTarget.MINE_IMATOR -> MineImatorExporter.setupInfo(path)
            else -> null
        }
        return Result(uri, null, saved, note)
    }

    /**
     * MediaStore may append an extension (".bin") to a file whose MIME type is unknown, and Viontri
     * only accepts names that end in ".miframes". Renames the entry back when that happened.
     */
    private fun fixName(ctx: Context, uri: Uri, wanted: String): String {
        val r = ctx.contentResolver
        val actual = runCatching {
            r.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: return wanted
        if (actual == wanted) return wanted
        val ok = runCatching {
            r.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, wanted) }, null, null) > 0
        }.getOrDefault(false)
        return if (ok) wanted else actual
    }

    /** Shares the converted [file] and, when given, the recording's [video] (footage for the 3D scene). */
    fun share(ctx: Context, target: ExportTarget, file: Uri, video: Uri? = null) {
        val send = if (video == null) {
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, file)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(file, video))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        ctx.startActivity(
            Intent.createChooser(send, "Share for ${target.label}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
