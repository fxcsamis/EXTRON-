package com.jarvis.assistant.util

import android.content.Context
import org.json.JSONObject

/**
 * Battery / heat settings that the user can change by voice. Defaults:
 *  - idle: after 10 minutes without the user speaking, the live conversation ends and ARKITAK drops to the cheap
 *    offline wake-word standby (no microphone streaming to Gemini, no Wi-Fi lock);
 *  - self-protection: when the phone overheats, ARKITAK cools it and then switches itself fully off for about 45 minutes,
 *    checks the temperature when it wakes up, and goes back to sleep again if the phone is still hot.
 */
object PowerSettings {
    private const val PREFS = "arkitak_power"
    private const val K_IDLE = "idle_minutes"
    private const val K_PROTECT_ON = "protect_on"
    private const val K_PROTECT_MIN = "protect_minutes"

    private fun p(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun idleMinutes(c: Context): Int = p(c).getInt(K_IDLE, 10).coerceIn(1, 240)
    fun protectionEnabled(c: Context): Boolean = p(c).getBoolean(K_PROTECT_ON, true)
    fun protectionMinutes(c: Context): Int = p(c).getInt(K_PROTECT_MIN, 45).coerceIn(10, 180)

    fun handle(ctx: Context, args: JSONObject): JSONObject {
        val e = p(ctx).edit()
        val changed = ArrayList<String>()
        if (args.has("idle_minutes")) {
            val m = args.optInt("idle_minutes", 10).coerceIn(1, 240)
            e.putInt(K_IDLE, m); changed.add("goes to standby after $m minutes of silence")
        }
        if (args.has("protection_minutes")) {
            val m = args.optInt("protection_minutes", 45).coerceIn(10, 180)
            e.putInt(K_PROTECT_MIN, m); changed.add("rests $m minutes when the phone overheats")
        }
        if (args.has("protection")) {
            val on = args.optBoolean("protection", true)
            e.putBoolean(K_PROTECT_ON, on); changed.add("self-protection mode ${if (on) "ON" else "OFF"}")
        }
        e.apply()
        val now = "Now: standby after ${idleMinutes(ctx)} min of silence; self-protection ${if (protectionEnabled(ctx)) "ON" else "OFF"} (rests ${protectionMinutes(ctx)} min)."
        return JSONObject().put("success", true)
            .put("message", if (changed.isEmpty()) now else "Saved: ${changed.joinToString("; ")}. $now")
    }

    fun declaration(): JSONObject = JSONObject().put("name", "power_settings").put(
        "description",
        "Shows or changes ARKITAK's battery and heat behaviour. idle_minutes = how many minutes without the user speaking before the live conversation ends and ARKITAK goes to low-power standby (default 10). protection = turn the overheating self-protection mode on/off; protection_minutes = how long ARKITAK switches itself off after cooling the phone (default 45). Call with no arguments to read the current values."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject()
                .put("idle_minutes", JSONObject().put("type", "INTEGER").put("description", "Minutes of silence before standby (1-240)"))
                .put("protection", JSONObject().put("type", "BOOLEAN").put("description", "Self-protection mode on or off"))
                .put("protection_minutes", JSONObject().put("type", "INTEGER").put("description", "Minutes ARKITAK rests after cooling (10-180)"))
        )
    )
}
