package com.kintil555.camtrack.track

import android.content.ContentResolver
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tiny HTTP server (no dependencies) that serves saved projects to other devices on the same
 * Wi-Fi / hotspot. Every URL starts with a random token, so only someone given the address
 * shown in the app can fetch files.
 *
 *   /<token>/                 HTML page with download links
 *   /<token>/api/list         JSON list used by the Blender add-on
 *   /<token>/f/<name>.json    track file
 *   /<token>/f/<name>.mp4     video
 */
class LocalShareServer(private val resolver: ContentResolver, private val projects: List<Project>) {

    val token: String = UUID.randomUUID().toString().replace("-", "").take(10)

    @Volatile
    var port = 0
        private set

    private val byName = projects.associateBy { it.name }
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null

    @Volatile
    private var running = false

    /** Binds the first free port in 8080..8090 (any free port if all are taken). */
    fun start(): Int {
        val ss = (8080..8090).firstNotNullOfOrNull { p -> runCatching { ServerSocket(p) }.getOrNull() }
            ?: ServerSocket(0)
        server = ss
        port = ss.localPort
        running = true
        pool.execute {
            while (running) {
                val c = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                pool.execute {
                    runCatching { handle(c) }
                    runCatching { c.close() }
                }
            }
        }
        return port
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        pool.shutdownNow()
    }

    private fun handle(c: Socket) {
        c.soTimeout = 15_000
        val input = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val line = input.readLine() ?: return
        while (true) {
            val h = input.readLine() ?: break
            if (h.isEmpty()) break
        }
        val out = c.getOutputStream()
        val parts = line.split(' ')
        if (parts.size < 2 || (parts[0] != "GET" && parts[0] != "HEAD")) {
            return reply(out, 405, "text/plain; charset=utf-8", "Method not allowed".toByteArray(), false)
        }
        val head = parts[0] == "HEAD"
        val seg = parts[1].substringBefore('?').split('/').filter { it.isNotEmpty() }
            .map { URLDecoder.decode(it, "UTF-8") }
        if (seg.isEmpty() || seg[0] != token) {
            return reply(out, 403, "text/plain; charset=utf-8", "Forbidden".toByteArray(), head)
        }
        when {
            seg.size == 1 -> reply(out, 200, "text/html; charset=utf-8", indexHtml().toByteArray(), head)
            seg.size == 3 && seg[1] == "api" && seg[2] == "list" ->
                reply(out, 200, "application/json; charset=utf-8", listJson().toByteArray(), head)
            seg.size == 3 && seg[1] == "f" -> serveFile(out, seg[2], head)
            else -> reply(out, 404, "text/plain; charset=utf-8", "Not found".toByteArray(), head)
        }
    }

    private fun serveFile(out: OutputStream, file: String, head: Boolean) {
        val base = file.substringBeforeLast('.', "")
        val ext = file.substringAfterLast('.', "")
        val p = byName[base]
        val uri = when (ext) {
            "json" -> p?.json
            "mp4" -> p?.video
            else -> null
        }
        val fd = if (uri != null) runCatching { resolver.openAssetFileDescriptor(uri, "r") }.getOrNull() else null
        if (fd == null) return reply(out, 404, "text/plain; charset=utf-8", "Not found".toByteArray(), head)
        fd.use {
            val type = if (ext == "json") "application/json" else "video/mp4"
            val len = it.length
            val sb = StringBuilder("HTTP/1.1 200 OK\r\n")
            sb.append("Content-Type: ").append(type).append("\r\n")
            if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n")
            sb.append("Content-Disposition: attachment; filename=\"").append(file).append("\"\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (!head) it.createInputStream().use { s -> s.copyTo(out, 64 * 1024) }
            out.flush()
        }
    }

    private fun reply(out: OutputStream, code: Int, type: String, body: ByteArray, head: Boolean) {
        val text = when (code) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Method Not Allowed"
        }
        out.write(
            ("HTTP/1.1 $code $text\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
        )
        if (!head) out.write(body)
        out.flush()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun listJson(): String {
        val arr = JSONArray()
        for (p in projects) {
            arr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("json", "f/${enc(p.name)}.json")
                    .put("video", if (p.video != null) "f/${enc(p.name)}.mp4" else JSONObject.NULL)
                    .put("date", p.dateMs),
            )
        }
        return JSONObject().put("app", "camtrack").put("files", arr).toString()
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun indexHtml(): String {
        val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        val sb = StringBuilder()
        sb.append(
            "<!doctype html><html><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>CamTrack</title><style>" +
                "body{margin:0;background:#0f1418;color:#e3e8ec;font:16px system-ui,sans-serif;padding:24px}" +
                "h1{font-weight:500;margin:0 0 4px}p{color:#9aa7b0;margin:0 0 20px}" +
                ".c{background:#1b2024;border-radius:16px;padding:14px 18px;margin-bottom:12px;max-width:560px}" +
                ".n{font-weight:600}.d{color:#9aa7b0;font-size:13px;margin:2px 0 10px}" +
                "a{display:inline-block;margin-right:8px;padding:8px 14px;border-radius:20px;" +
                "background:#004c6a;color:#c3e8ff;text-decoration:none;font-size:14px}" +
                "</style></head><body><h1>CamTrack</h1><p>Tap a file to download it.</p>",
        )
        if (projects.isEmpty()) sb.append("<p>No projects yet.</p>")
        for (p in projects) {
            val n = esc(p.name)
            sb.append("<div class=\"c\"><div class=\"n\">").append(n).append("</div><div class=\"d\">")
                .append(esc(df.format(Date(p.dateMs)))).append("</div>")
                .append("<a href=\"f/").append(enc(p.name)).append(".json\">Tracks (.json)</a>")
            if (p.video != null) sb.append("<a href=\"f/").append(enc(p.name)).append(".mp4\">Video (.mp4)</a>")
            sb.append("</div>")
        }
        sb.append("</body></html>")
        return sb.toString()
    }

    companion object {
        /** IPv4 addresses of this device on Wi-Fi / hotspot / ethernet, private ranges first. */
        fun localIps(): List<String> {
            val all = runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<Inet4Address>()
                    .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            }.getOrDefault(emptyList())
            val (priv, other) = all.partition { it.isSiteLocalAddress }
            return (priv + other).mapNotNull { it.hostAddress }.distinct()
        }
    }
}
