package com.kintil555.camtrack.mocap

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/**
 * MediaPipe Pose Landmarker model. Uses the copy bundled in assets when the build included it
 * (CI downloads it), otherwise downloads it once into app storage.
 */
object PoseModel {
    const val FILE = "pose_landmarker_full.task"
    private const val URL_FULL =
        "https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_full/float16/latest/$FILE"
    private const val MIN_BYTES = 1_000_000L

    /** Blocking. Returns a direct buffer holding the model. [onProgress] gets 0..1 while downloading. */
    fun load(ctx: Context, onProgress: (Float) -> Unit): ByteBuffer {
        val bytes = fromAssets(ctx) ?: fromStorage(ctx, onProgress)
        val buf = ByteBuffer.allocateDirect(bytes.size)
        buf.put(bytes)
        buf.rewind()
        return buf
    }

    private fun fromAssets(ctx: Context): ByteArray? =
        runCatching { ctx.assets.open(FILE).use { it.readBytes() } }.getOrNull()?.takeIf { it.size >= MIN_BYTES }

    private fun fromStorage(ctx: Context, onProgress: (Float) -> Unit): ByteArray {
        val dir = File(ctx.filesDir, "models").apply { mkdirs() }
        val file = File(dir, FILE)
        if (file.length() >= MIN_BYTES) return file.readBytes()

        val tmp = File(dir, "$FILE.part")
        val conn = URL(URL_FULL).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            check(conn.responseCode == 200) { "Model download failed (HTTP ${conn.responseCode})" }
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val b = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(b)
                        if (n < 0) break
                        out.write(b, 0, n)
                        done += n
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        check(tmp.length() >= MIN_BYTES) { "Model download incomplete" }
        check(tmp.renameTo(file)) { "Cannot store model" }
        return file.readBytes()
    }
}
