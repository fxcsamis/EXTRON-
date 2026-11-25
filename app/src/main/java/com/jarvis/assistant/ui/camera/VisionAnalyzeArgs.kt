package com.jarvis.assistant.ui.camera

import java.util.Locale

/**
 * Pure-Kotlin argument parsing & validation for `analyze_image(prompt, source)`
 * ported from Hermes Agent `vision_tools.py`.
 */
object VisionAnalyzeArgs {

    enum class Source(val wireName: String) {
        CAMERA("camera"),
        LAST_PHOTO("last_photo"),
        ATTACHED("attached")
    }

    data class Parsed(
        val prompt: String,
        val source: Source,
        val cameraFacing: String = "back"
    )

    private const val DEFAULT_PROMPT = "Describe what is in this image clearly and accurately."

    fun parseAndValidate(
        rawPrompt: String?,
        rawSource: String?,
        rawCameraFacing: String? = null
    ): Result<Parsed> {
        val prompt = rawPrompt?.trim().orEmpty().ifEmpty { DEFAULT_PROMPT }
        val srcNorm = rawSource?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val source = when (srcNorm) {
            "", "camera", "cam", "back_camera", "front_camera", "live_camera" -> Source.CAMERA
            "last_photo", "lastphoto", "latest_photo", "recent_photo", "gallery", "photo" -> Source.LAST_PHOTO
            "attached", "attachment", "attached_image", "chat_image", "uploaded" -> Source.ATTACHED
            else -> return Result.failure(
                IllegalArgumentException(
                    "Invalid image source '$rawSource'. Allowed sources: 'camera', 'last_photo', 'attached'."
                )
            )
        }
        val facingRaw = rawCameraFacing?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val facing = when {
            facingRaw == "front" || srcNorm == "front_camera" -> "front"
            facingRaw.isEmpty() || facingRaw == "back" || srcNorm == "back_camera" -> "back"
            else -> return Result.failure(
                IllegalArgumentException("Invalid camera facing '$rawCameraFacing'. Allowed: 'back' or 'front'.")
            )
        }
        return Result.success(Parsed(prompt = prompt, source = source, cameraFacing = facing))
    }
}
