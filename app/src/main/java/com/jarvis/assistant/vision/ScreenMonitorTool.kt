package com.jarvis.assistant.vision

import android.content.Context
import android.content.Intent
import com.jarvis.assistant.automation.accessibility.AutoAllow
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.ui.home.MainActivity
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Lets ARKITAK switch its own screen monitor (live screen sharing) on and off. Turning it on needs Android's
 * "start recording/casting" confirmation; ARKITAK presses that one for the person through Accessibility. If that
 * cannot be done on this phone, it says so and the one-shot look_at_screen tool still works without any confirmation.
 */
object ScreenMonitorTool {

    private fun ok(m: String) = JSONObject().put("success", true).put("message", m)
    private fun fail(m: String) = JSONObject().put("success", false).put("message", m)

    suspend fun handle(ctx: Context, args: JSONObject): JSONObject {
        val app = ctx.applicationContext
        val mgr = ScreenCaptureManager.getInstance()
        when (args.optString("action", "on").lowercase()) {
            "status" -> return ok(if (mgr.isSharing.value) "The screen monitor is ON." else "The screen monitor is OFF.")
            "off" -> {
                JarvisConversationService.stopScreenCapture()
                return ok("The screen monitor is off.")
            }
        }
        if (mgr.isSharing.value) return ok("The screen monitor is already on. I can see the screen.")
        if (!JarvisConversationService.isSessionOn.value || JarvisConversationService.connectionStatus.value != "LIVE") {
            return fail("The live session is not ready yet, so the screen monitor cannot start. Try again in a moment.")
        }
        MainActivity.pendingScreenShare = true
        app.startActivity(
            Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
        val svc = JarvisAccessibilityService.instance
        val on = { mgr.isSharing.value }
        if (svc != null) {
            AutoAllow.run(svc, "ARKITAK", 18_000L, on)
        } else {
            for (i in 0 until 45) { if (on()) break; delay(400) }
        }
        if (!on()) {
            MainActivity.pendingScreenShare = false
            return fail("Android's screen-capture confirmation was not accepted, so the monitor is not on. For a quick look without any confirmation, use look_at_screen.")
        }
        delay(600)
        // leave ARKITAK's own screen so the monitor shows what the user was looking at
        if (svc != null) {
            try { svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ScreenMonitorTool", e) }
        } else if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.pressKey(key = "back")
        }
        delay(700)
        return ok("The screen monitor is on. I can see your screen now.")
    }

    fun declaration(): JSONObject = JSONObject().put("name", "screen_monitor").put(
        "description",
        "Turns ARKITAK's own live screen monitor (screen sharing) on or off by itself. Use action=on when the user says 'screen a dakho', 'look at my screen', 'screen monitor on koro'; off when they ask to stop; status to check. It presses Android's confirmation for the user. If it reports it could not start, say so honestly and use look_at_screen for a one-time look."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject().put("action", JSONObject().put("type", "STRING").put("description", "on, off or status"))
        )
    )
}
