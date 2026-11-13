package com.jarvis.assistant.vision

import android.content.Context
import android.os.Build
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.terminal.GeminiText

/**
 * "Understand by looking": takes a real screenshot and asks Gemini about it. This is the fallback for screens the
 * accessibility tree cannot describe (images, video, games, apps that hide their labels). The answer is only ever what
 * Gemini actually reported for that screenshot, or an honest reason why no screenshot could be taken.
 */
object ScreenVision {
    data class Look(val ok: Boolean, val text: String)

    suspend fun look(ctx: Context, question: String): Look {
        val key = AppPreferences(ctx).apiKey.trim()
        if (key.isEmpty()) return Look(false, "No Gemini API key is set, so the screen cannot be looked at.")
        if (JarvisAccessibilityService.instance == null) {
            return Look(false, "The Accessibility service is off, so a screenshot cannot be taken. Turn it on in Hands-free settings.")
        }
        // Higher resolution than the live-stream frames (1280 px) so small text stays readable.
        val jpeg = JarvisAccessibilityService.captureScreenJpeg(quality = 80, maxDim = 1280f)
        if (jpeg == null || jpeg.isEmpty()) {
            val why = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) "Screenshots through Accessibility need Android 11 or newer." else
                "The screenshot came back empty (the app may block screenshots, e.g. a password or banking screen)."
            return Look(false, why)
        }
        val r = GeminiText.describeImage(ctx, key, jpeg, question.ifBlank { DEFAULT_QUESTION })
        return if (r.text != null) Look(true, r.text) else Look(false, r.error ?: "Could not look at the screen.")
    }

    const val DEFAULT_QUESTION = "Describe what is on this phone screen and list the buttons and options I can tap."
}
