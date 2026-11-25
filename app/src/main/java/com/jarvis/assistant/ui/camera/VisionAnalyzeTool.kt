package com.jarvis.assistant.ui.camera

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.terminal.GeminiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Vision analysis tool (`analyze_image`) reusing [GeminiText.describeImage] and [CameraLook].
 * Supports `"camera"` (live capture), `"last_photo"` (MediaStore recent photo), and `"attached"`
 * (image chosen via Android Photo Picker in chat).
 */
object VisionAnalyzeTool {

    private const val MAX_DIMENSION_PX = 1280
    private const val JPEG_QUALITY = 85

    private const val SYSTEM_ANALYSIS =
        "You are the vision engine of ARKITAK. Analyze the provided image carefully and answer the user's prompt. " +
            "Describe only details genuinely visible in the image; read visible text verbatim if helpful, identify objects/UI/errors accurately, " +
            "and never hallucinate unreadable details. Answer concisely in the language of the prompt."

    data class PreparedImage(
        val jpegBytes: ByteArray,
        val width: Int,
        val height: Int,
        val sourceLabel: String
    )

    private fun ok(msg: String) = JSONObject().put("success", true).put("message", msg)
    private fun fail(msg: String) = JSONObject().put("success", false).put("message", msg)

    /**
     * Decodes any raster image stream (PNG, JPEG, WebP), downscales to [maxDimPx], strips EXIF
     * via re-encoding, and returns valid JPEG bytes + dimensions.
     */
    fun prepareImageJpeg(
        inputStream: InputStream,
        maxDimPx: Int = MAX_DIMENSION_PX,
        quality: Int = JPEG_QUALITY,
        sourceLabel: String = "image"
    ): PreparedImage? {
        val rawBytes = inputStream.readBytes()
        if (rawBytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        val maxSide = max(bounds.outWidth, bounds.outHeight)
        while (maxSide / sampleSize > maxDimPx * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
        var scaled: Bitmap? = null
        return try {
            val longest = max(decoded.width, decoded.height)
            val targetBitmap = if (longest > maxDimPx) {
                val ratio = maxDimPx.toFloat() / longest.toFloat()
                val dstW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val dstH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, dstW, dstH, true).also { scaled = it }
            } else {
                decoded
            }
            val baos = ByteArrayOutputStream()
            val encodedOk = targetBitmap.compress(
                Bitmap.CompressFormat.JPEG,
                quality.coerceIn(40, 95),
                baos
            )
            val jpeg = baos.toByteArray()
            if (!encodedOk || jpeg.isEmpty()) null
            else PreparedImage(jpeg, targetBitmap.width, targetBitmap.height, sourceLabel)
        } finally {
            if (scaled != null && scaled !== decoded) {
                scaled?.recycle()
            }
            decoded.recycle()
        }
    }

    fun hasMediaReadPermission(ctx: Context): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    }

    fun queryLastPhoto(ctx: Context): PreparedImage? {
        if (!hasMediaReadPermission(ctx)) return null
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED)
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        ctx.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val id = cursor.getLong(idCol)
                val contentUri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    id
                )
                return ctx.contentResolver.openInputStream(contentUri)?.use { stream ->
                    prepareImageJpeg(stream, sourceLabel = "last_photo")
                }
            }
        }
        return null
    }

    suspend fun analyze(ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val parsed = VisionAnalyzeArgs.parseAndValidate(
            rawPrompt = args.optString("prompt").ifBlank { args.optString("question") },
            rawSource = args.optString("source"),
            rawCameraFacing = args.optString("camera_facing").ifBlank { args.optString("camera") }
        ).getOrElse { return@withContext fail(it.message ?: "Invalid analyze_image arguments.") }

        if (parsed.source == VisionAnalyzeArgs.Source.CAMERA) {
            val camArgs = JSONObject()
                .put("question", parsed.prompt)
                .put("camera", parsed.cameraFacing)
            val camRes = CameraLook.look(app, camArgs)
            val desc = camRes.optString("camera_description")
            if (camRes.optBoolean("success", false) && desc.isNotBlank()) {
                return@withContext ok(desc)
                    .put("analysis", desc)
                    .put("source", VisionAnalyzeArgs.Source.CAMERA.wireName)
            }
            return@withContext camRes
        }

        val prepared = when (parsed.source) {
            VisionAnalyzeArgs.Source.ATTACHED -> {
                AttachedImageStore.getLatest(app)
                    ?: return@withContext fail("No attached image found. Tap the attach (+) button in Chat to select a photo first.")
            }
            VisionAnalyzeArgs.Source.LAST_PHOTO -> {
                if (!hasMediaReadPermission(app)) {
                    return@withContext fail("Media photo permission is not granted. Ask the user to grant photo access or attach the photo in Chat.")
                }
                queryLastPhoto(app)
                    ?: return@withContext fail("No recent photo was found in MediaStore.")
            }
            VisionAnalyzeArgs.Source.CAMERA -> error("Handled above")
        }

        val apiKey = AppPreferences(app).apiKey.trim()
        if (apiKey.isEmpty()) {
            return@withContext fail("No Gemini API key is set, so I cannot analyze this image.")
        }

        val reply = withTimeoutOrNull(70_000L) {
            GeminiText.describeImage(
                ctx = app,
                apiKey = apiKey,
                jpeg = prepared.jpegBytes,
                question = parsed.prompt,
                systemOverride = SYSTEM_ANALYSIS
            )
        } ?: GeminiText.Reply(null, "Image analysis timed out after 70 seconds.")

        val text = reply.text
        if (!text.isNullOrBlank()) {
            ok(text)
                .put("analysis", text)
                .put("source", parsed.source.wireName)
                .put("width", prepared.width)
                .put("height", prepared.height)
                .put("bytes", prepared.jpegBytes.size)
        } else {
            fail(reply.error ?: "Failed to analyze image.")
        }
    }

    fun declaration(): JSONObject {
        val props = JSONObject()
            .put(
                "prompt",
                JSONObject()
                    .put("type", "STRING")
                    .put("description", "What to analyze, identify, read, or check in the image")
            )
            .put(
                "source",
                JSONObject()
                    .put("type", "STRING")
                    .put("description", "Where to get the image: 'camera' (take a photo now), 'last_photo' (latest gallery photo), or 'attached' (image attached in chat)")
                    .put("enum", JSONArray(listOf("camera", "last_photo", "attached")))
            )
            .put(
                "camera_facing",
                JSONObject()
                    .put("type", "STRING")
                    .put("description", "Optional when source='camera': 'back' (default) or 'front'")
            )
        val params = JSONObject()
            .put("type", "OBJECT")
            .put("properties", props)
            .put("required", JSONArray(listOf("prompt", "source")))
        return JSONObject()
            .put("name", "analyze_image")
            .put(
                "description",
                "Analyzes an image using ARKITAK's Gemini vision model. source='camera' captures a live camera photo, source='last_photo' loads the most recent gallery image, and source='attached' analyzes the image attached in Chat."
            )
            .put("parameters", params)
    }
}
