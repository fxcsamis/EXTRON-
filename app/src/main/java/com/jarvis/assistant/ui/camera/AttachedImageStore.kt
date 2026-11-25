package com.jarvis.assistant.ui.camera

import android.content.Context
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Stores the latest image attached by the user from the chat Photo Picker so
 * `analyze_image(source="attached")` can inspect it from voice, chat, or Live sessions.
 */
object AttachedImageStore {

    private const val CACHE_FILE_NAME = "arkitak_last_attached.jpg"

    @Volatile
    private var latestInMemory: VisionAnalyzeTool.PreparedImage? = null

    fun setAttachedUri(ctx: Context, uri: Uri): VisionAnalyzeTool.PreparedImage? {
        val app = ctx.applicationContext
        val prepared = app.contentResolver.openInputStream(uri)?.use { stream ->
            VisionAnalyzeTool.prepareImageJpeg(stream, sourceLabel = "attached")
        } ?: return null
        savePrepared(app, prepared)
        return prepared
    }

    fun setAttachedBytes(ctx: Context, rawBytes: ByteArray): VisionAnalyzeTool.PreparedImage? {
        val app = ctx.applicationContext
        val prepared = VisionAnalyzeTool.prepareImageJpeg(
            ByteArrayInputStream(rawBytes),
            sourceLabel = "attached"
        ) ?: return null
        savePrepared(app, prepared)
        return prepared
    }

    fun getLatest(ctx: Context): VisionAnalyzeTool.PreparedImage? {
        latestInMemory?.let { return it }
        val file = File(ctx.applicationContext.cacheDir, CACHE_FILE_NAME)
        if (!file.exists() || file.length() <= 0L) return null
        val prepared = file.inputStream().use { stream ->
            VisionAnalyzeTool.prepareImageJpeg(stream, sourceLabel = "attached")
        } ?: return null
        latestInMemory = prepared
        return prepared
    }

    fun clear(ctx: Context) {
        latestInMemory = null
        try {
            File(ctx.applicationContext.cacheDir, CACHE_FILE_NAME).delete()
        } catch (_: Exception) {
        }
    }

    private fun savePrepared(app: Context, prepared: VisionAnalyzeTool.PreparedImage) {
        latestInMemory = prepared
        try {
            File(app.cacheDir, CACHE_FILE_NAME).writeBytes(prepared.jpegBytes)
        } catch (_: Exception) {
        }
    }
}
