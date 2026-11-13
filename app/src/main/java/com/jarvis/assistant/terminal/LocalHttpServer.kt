package com.jarvis.assistant.terminal

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

/**
 * A small static-file web server that listens on 127.0.0.1 only (this phone, nothing else can connect).
 * Used for "serve" / "preview" in the Android engine. Path traversal outside the served folder is refused.
 */
object LocalHttpServer {

    private const val TAG = "LocalHttpServer"

    private class Server(val port: Int, val root: File, val socket: ServerSocket)

    private val servers = ConcurrentHashMap<Int, Server>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val MIME = mapOf(
        "html" to "text/html; charset=utf-8", "htm" to "text/html; charset=utf-8",
        "css" to "text/css; charset=utf-8", "js" to "text/javascript; charset=utf-8",
        "mjs" to "text/javascript; charset=utf-8", "json" to "application/json; charset=utf-8",
        "txt" to "text/plain; charset=utf-8", "xml" to "application/xml; charset=utf-8",
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif",
        "svg" to "image/svg+xml", "webp" to "image/webp", "ico" to "image/x-icon",
        "woff" to "font/woff", "woff2" to "font/woff2", "ttf" to "font/ttf",
        "mp4" to "video/mp4", "webm" to "video/webm", "mp3" to "audio/mpeg",
        "wasm" to "application/wasm", "pdf" to "application/pdf"
    )

    /** Starts serving [root]; returns the port actually used (the first free one from [preferredPort]). */
    fun start(root: File, preferredPort: Int = 8080): Int {
        require(root.isDirectory) { "${root.path} is not a folder" }
        val canonicalRoot = root.canonicalFile
        var lastError: Exception? = null
        var port = preferredPort
        while (port <= preferredPort + 20) {
            if (!servers.containsKey(port)) {
                try {
                    val socket = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
                    val server = Server(port, canonicalRoot, socket)
                    servers[port] = server
                    scope.launch { acceptLoop(server) }
                    return port
                } catch (e: Exception) {
                    lastError = e
                }
            }
            port++
        }
        throw IllegalStateException("no free port near $preferredPort (${lastError?.message})")
    }

    fun stop(port: Int): Boolean {
        val s = servers.remove(port) ?: return false
        try { s.socket.close() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LocalHttpServer", e) }
        return true
    }

    fun stopAll() {
        for (p in servers.keys.toList()) stop(p)
    }

    fun list(): List<Pair<Int, File>> = servers.values.map { it.port to it.root }.sortedBy { it.first }

    private fun acceptLoop(server: Server) {
        while (!server.socket.isClosed) {
            val client = try { server.socket.accept() } catch (_: Exception) { break }
            scope.launch {
                try {
                    handle(server, client)
                } catch (e: Exception) {
                    Log.d(TAG, "request failed: ${e.message}")
                } finally {
                    try { client.close() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LocalHttpServer", e) }
                }
            }
        }
    }

    private fun handle(server: Server, client: Socket) {
        client.soTimeout = 10_000
        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val requestLine = reader.readLine() ?: return
        var headerLines = 0
        while (headerLines < 100) {
            val l = reader.readLine() ?: break
            if (l.isEmpty()) break
            headerLines++
        }
        val out = client.getOutputStream()
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            respond(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad request".toByteArray(), false)
            return
        }
        val headOnly = parts[0] == "HEAD"
        if (parts[0] != "GET" && !headOnly) {
            respond(out, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Only GET is supported".toByteArray(), false)
            return
        }
        val rawPath = parts[1].substringBefore('?').substringBefore('#')
        val path = try {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            respond(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad path".toByteArray(), false)
            return
        }

        var file = File(server.root, path.trimStart('/')).canonicalFile
        val rootPath = server.root.path
        if (file.path != rootPath && !file.path.startsWith(rootPath + File.separator)) {
            respond(out, 403, "Forbidden", "text/plain; charset=utf-8", "Forbidden".toByteArray(), headOnly)
            return
        }
        if (file.isDirectory) {
            val index = File(file, "index.html")
            if (index.isFile) {
                file = index
            } else {
                respond(out, 200, "OK", "text/html; charset=utf-8", listing(file, server.root).toByteArray(), headOnly)
                return
            }
        }
        if (!file.isFile) {
            respond(out, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray(), headOnly)
            return
        }
        val mime = MIME[file.extension.lowercase()] ?: "application/octet-stream"
        writeHeader(out, 200, "OK", mime, file.length())
        if (!headOnly) file.inputStream().use { it.copyTo(out) }
        out.flush()
    }

    private fun writeHeader(out: OutputStream, code: Int, status: String, mime: String, length: Long) {
        val h = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: $length\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        out.write(h.toByteArray(Charsets.ISO_8859_1))
    }

    private fun respond(out: OutputStream, code: Int, status: String, mime: String, body: ByteArray, headOnly: Boolean) {
        writeHeader(out, code, status, mime, body.size.toLong())
        if (!headOnly) out.write(body)
        out.flush()
    }

    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun listing(dir: File, root: File): String {
        val rel = dir.path.removePrefix(root.path).ifEmpty { "/" }
        val sb = StringBuilder("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'>")
        sb.append("<title>").append(esc(rel)).append("</title><body style='font-family:monospace'><h3>").append(esc(rel)).append("</h3><ul>")
        val base = if (rel.endsWith("/")) rel else "$rel/"
        dir.listFiles()?.sortedBy { it.name.lowercase() }?.forEach { f ->
            val name = f.name + if (f.isDirectory) "/" else ""
            sb.append("<li><a href=\"").append(esc(base + name)).append("\">").append(esc(name)).append("</a></li>")
        }
        sb.append("</ul></body>")
        return sb.toString()
    }
}
