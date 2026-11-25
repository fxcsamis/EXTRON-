package com.jarvis.assistant.ui.camera

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.terminal.GeminiText
import com.jarvis.assistant.util.ActivityLauncherHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * The camera_look tool. Opens the full-screen camera if needed, takes a real photo, asks Gemini what is in it (what it
 * is, what it is for, how to use it, what to watch out for) and returns that answer, which is also shown on screen.
 */
object CameraLook {
    @Volatile private var current: CameraLookActivity? = null
    @Volatile private var readyAt = 0L

    fun onReady(a: CameraLookActivity) { current = a; readyAt = System.currentTimeMillis() }
    fun onGone(a: CameraLookActivity) { if (current === a) current = null }

    private const val SYSTEM =
        "You are the eyes of a voice assistant. The user holds something in front of the phone camera and asks about it. " +
        "From the photo: 1) say what it is, as precisely as you can (type, brand or model ONLY if it is really readable in the photo); " +
        "2) what it is used for; 3) how to use it, in a few short steps; 4) what it can and cannot do, plus anything worth knowing (materials, age, price range if you are fairly sure); " +
        "5) any safety warning or common mistake. Keep it clear and in plain spoken sentences, about 150 to 250 words, no markdown symbols. " +
        "If you cannot tell what it is, say what you can see and what would help (closer, brighter light, another angle). Never invent text, names or numbers that are not visible. " +
        "Answer in the language of the question."

    private fun result(ok: Boolean, msg: String) = JSONObject().put("success", ok).put("message", if (ok) "Looked through the camera." else msg)
        .also { if (ok) it.put("camera_description", msg) }

    suspend fun look(ctx: Context, args: JSONObject): JSONObject {
        val app = ctx.applicationContext
        com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy.ensureUnlockedForToolIfNeeded(app, "camera_look")
        if (app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            val granted = com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(app, "camera")
            if (!granted && app.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                val msg = if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
                    "The camera permission could not be granted via Shizuku."
                } else {
                    "The camera permission is not granted. Call permission_center(action=\"request\", which=\"camera\") and ask the user to tap Allow."
                }
                return result(false, msg)
            }
        }
        val key = AppPreferences(app).apiKey.trim()
        if (key.isEmpty()) return result(false, "No Gemini API key is set, so I cannot understand the picture.")
        val front = args.optString("camera", "back").equals("front", true)
        val question = args.optString("question").ifBlank { "What is this? What is it used for and how do I use it?" }

        val wantFull = args.optString("screen").equals("full", true) || args.optString("screen").equals("fullscreen", true)
        var act = current
        if (act == null) {
            ActivityLauncherHelper.startActivitySafely(
                app,
                Intent(app, CameraLookActivity::class.java)
                    .putExtra(CameraLookActivity.EXTRA_FRONT, front)
                    .putExtra(CameraLookActivity.EXTRA_FULL, wantFull)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            for (i in 0 until 40) {
                delay(250)
                act = current
                if (act != null) break
            }
            if (act == null) return result(false, "The camera screen did not open. Another app may be using the camera.")
            delay(700) // let the exposure settle
        } else if (wantFull) {
            val open = act
            withContext(Dispatchers.Main) { open?.setFullScreen(true) }
        }
        val a: CameraLookActivity = act ?: return result(false, "The camera screen is not available.")
        // CameraX and views must be touched on the main thread.
        withContext(Dispatchers.Main) { a.showWorking("LOOKING…") }
        val photo = withContext(Dispatchers.Main) { a.takePhoto() }
        if (photo == null || photo.isEmpty()) {
            withContext(Dispatchers.Main) { a.showReady() }
            return result(false, "The camera could not take a picture.")
        }
        withContext(Dispatchers.Main) { a.showWorking("THINKING…") }
        val r = withTimeoutOrNull(70_000L) {
            GeminiText.describeImage(app, key, photo, question, { m -> a.runOnUiThread { a.showProgress(m) } }, SYSTEM)
        } ?: GeminiText.Reply(null, "Gemini did not answer within 70 seconds (slow network or a busy model). Try again.")
        val text = r.text
        return if (text != null) {
            withContext(Dispatchers.Main) { a.showReady(); a.showResult(text) }
            result(true, text)
        } else {
            val err = r.error ?: "I could not understand the picture."
            withContext(Dispatchers.Main) { a.showReady(); a.showResult(err) }
            result(false, err)
        }
    }

    /** Floating window <-> full screen <-> closed. */
    suspend fun window(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "fullscreen").lowercase()
        val a = current
        if (a == null) {
            if (action == "close") return JSONObject().put("success", true).put("message", "The camera is not open.")
            val want = action.startsWith("full")
            val app = ctx.applicationContext
            ActivityLauncherHelper.startActivitySafely(
                app,
                Intent(app, CameraLookActivity::class.java).putExtra(CameraLookActivity.EXTRA_FULL, want).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            for (i in 0 until 40) { delay(250); if (current != null) break }
            return if (current != null) JSONObject().put("success", true).put("message", "The camera is open${if (want) " full screen" else " as a floating window"}.")
            else JSONObject().put("success", false).put("message", "The camera screen did not open.")
        }
        withContext(Dispatchers.Main) {
            when {
                action == "close" -> a.finish()
                action.startsWith("full") -> a.setFullScreen(true)
                else -> a.setFullScreen(false)
            }
        }
        return JSONObject().put("success", true).put("message", when {
            action == "close" -> "The camera is closed."
            action.startsWith("full") -> "The camera is now full screen."
            else -> "The camera is now a floating window."
        })
    }

    fun windowDeclaration(): JSONObject = JSONObject().put("name", "camera_window").put(
        "description",
        "Changes how the camera screen is shown. action=fullscreen makes it fill the whole screen (use for 'camera screen full screen koro'); action=popup shrinks it back to a floating window; action=close closes it. If the camera is not open yet it opens it in that mode."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject().put("action", JSONObject().put("type", "STRING").put("description", "fullscreen, popup or close"))
        )
    )

    fun declaration(): JSONObject = JSONObject().put("name", "camera_look").put(
        "description",
        "Turns on the phone camera full screen, takes a real photo of what the user is holding or pointing at, and explains it: what it is, what it is used for, how to use it, what it can and cannot do, and any warning. Use it for 'camera on koro', 'amar hate eta ki dekho', 'what is this', 'eta diye ki kora jay'. Read the returned camera_description to the user in their language; if it says it could not tell, say so honestly and suggest a closer or brighter view. Call it again for a follow-up question or a new object."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject()
                .put("question", JSONObject().put("type", "STRING").put("description", "What the user wants to know about the object, in their words. Leave empty for a full explanation."))
                .put("camera", JSONObject().put("type", "STRING").put("description", "back (default) or front"))
                .put("screen", JSONObject().put("type", "STRING").put("description", "popup (default: a floating window) or full (whole screen). Use full only if the user asked for it."))
        )
    )
}
