package com.kintil555.camtrack.track

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Packs the bundled Blender importer as an installable add-on zip and saves it to the phone. */
object AddonExporter {
    const val ZIP_NAME = "CamTrack_Blender_Addon.zip"
    private const val ASSET = "camtrack_import.py"
    private const val REL_PATH = "Download/CamTrack/"

    /** Zip layout: camtrack_import/__init__.py (Blender: Preferences > Add-ons > Install from Disk). */
    fun buildZip(ctx: Context): ByteArray {
        val src = ctx.assets.open(ASSET).use { it.readBytes() }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("camtrack_import/__init__.py"))
            z.write(src)
            z.closeEntry()
        }
        return out.toByteArray()
    }

    /** Saves to Downloads/CamTrack, replacing a previous copy. Returns the file's Uri. */
    fun save(ctx: Context): Uri? {
        val bytes = buildZip(ctx)
        val r = ctx.contentResolver
        val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        runCatching {
            r.delete(
                base,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(ZIP_NAME, "${Environment.DIRECTORY_DOWNLOADS}/CamTrack%"),
            )
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, ZIP_NAME)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, REL_PATH)
        }
        val uri = r.insert(base, values) ?: return null
        r.openOutputStream(uri)?.use { it.write(bytes) } ?: return null
        return uri
    }

    fun share(ctx: Context, zip: Uri) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, zip)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(send, "Share Blender add-on").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
