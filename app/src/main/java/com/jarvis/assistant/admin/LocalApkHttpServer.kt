package com.jarvis.assistant.admin

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight embedded HTTP server powered by NanoHTTPD.
 *
 * Binds to the device's local Wi-Fi IPv4 address (or explicit loopback host in unit tests) and serves
 * ONLY `GET /arkitak.apk` backed by a staged copy of the app's own installed APK. Every other path or
 * HTTP method returns `404 Not Found`.
 */
class LocalApkHttpServer(
    private val bindHost: String,
    requestedPort: Int = DeviceOwnerPolicy.DEFAULT_PREFERRED_PORT,
    private val apkFile: File,
    private val deleteApkOnStop: Boolean = false,
    private val onLog: (String) -> Unit = {}
) : NanoHTTPD(bindHost, requestedPort) {

    val downloadUrl: String
        get() = "http://$bindHost:$listeningPort${DeviceOwnerPolicy.APK_PATH}"

    fun startServer(timeoutMs: Int = SOCKET_READ_TIMEOUT) {
        start(timeoutMs, false)
        emitLog("HTTP server listening on $downloadUrl (${apkFile.length()} bytes)")
    }

    override fun serve(session: IHTTPSession): Response {
        val method = session.method?.name
        val uri = session.uri
        val remote = session.remoteIpAddress ?: "unknown"

        if (!DeviceOwnerPolicy.isApkRoute(method, uri)) {
            emitLog("404 ${method ?: "?"} $uri from $remote")
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "404 Not Found")
        }

        if (!apkFile.isFile || !apkFile.canRead()) {
            emitLog("500 Missing staged APK for GET $uri from $remote")
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "APK unavailable")
        }

        val length = apkFile.length()
        emitLog("200 GET $uri ($length bytes) -> serving to $remote")
        return try {
            val stream = BufferedInputStream(FileInputStream(apkFile), 64 * 1024)
            newFixedLengthResponse(
                Response.Status.OK,
                "application/vnd.android.package-archive",
                stream,
                length
            ).apply {
                addHeader("Content-Disposition", "attachment; filename=\"arkitak.apk\"")
                addHeader("Cache-Control", "no-store")
            }
        } catch (t: Throwable) {
            emitLog("500 Stream error: ${t.message}")
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Stream error")
        }
    }

    fun stopAndCleanup() {
        try {
            stop()
            emitLog("HTTP server stopped ($bindHost)")
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping server: ${t.message}")
        } finally {
            if (deleteApkOnStop) {
                try {
                    if (apkFile.exists()) apkFile.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun emitLog(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val formatted = "[$stamp] $message"
        try { Log.i(TAG, formatted) } catch (_: Throwable) {}
        try { onLog(formatted) } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "LocalApkHttpServer"

        /**
         * Starts a server preferring [preferredPort] and automatically falling back to an ephemeral
         * port (`0`) if the preferred port is already occupied.
         */
        fun startWithFallback(
            bindHost: String,
            apkFile: File,
            preferredPort: Int = DeviceOwnerPolicy.DEFAULT_PREFERRED_PORT,
            deleteApkOnStop: Boolean = false,
            onLog: (String) -> Unit = {}
        ): LocalApkHttpServer {
            val primary = LocalApkHttpServer(bindHost, preferredPort, apkFile, deleteApkOnStop, onLog)
            return try {
                primary.startServer()
                primary
            } catch (_: Throwable) {
                try { primary.stop() } catch (_: Throwable) {}
                val fallback = LocalApkHttpServer(bindHost, 0, apkFile, deleteApkOnStop, onLog)
                fallback.startServer()
                fallback
            }
        }
    }
}

object LocalApkStager {

    /**
     * Copies the app's own installed APK (`packageCodePath` / `applicationInfo.sourceDir`) into a clean
     * staged cache file so NanoHTTPD can stream exact bytes consistently and calculate an identical SHA-256.
     */
    fun stageInstalledApk(ctx: Context): File {
        val sourcePath = ctx.applicationInfo?.sourceDir
            ?.takeIf { it.isNotBlank() }
            ?: ctx.packageCodePath
        val src = File(sourcePath)
        require(src.isFile && src.canRead()) {
            "Installed APK path is unreadable: $sourcePath"
        }
        val dest = File(ctx.cacheDir, "arkitak-provisioning.apk")
        FileInputStream(src).use { input ->
            FileOutputStream(dest).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
        return dest
    }
}
