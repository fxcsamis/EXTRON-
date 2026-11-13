package com.jarvis.assistant.remote

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject

/**
 * Settings + tool entry point for ARKITAK's Telegram remote-control link.
 * Stores the bot token / chat id (encrypted) and the on/off switch. The user types the token and chat id
 * themselves in [TelegramSettingsActivity]; they are never asked by voice.
 */
object TelegramRemote {
    private const val FILE = "arkitak_telegram_remote"
    private const val K_TOKEN = "bot_token"
    private const val K_CHAT = "chat_id"
    private const val K_ENABLED = "enabled"

    @Volatile private var cachedPrefs: SharedPreferences? = null

    private fun prefs(ctx: Context): SharedPreferences = cachedPrefs ?: synchronized(this) {
        cachedPrefs ?: buildPrefs(ctx).also { cachedPrefs = it }
    }

    private fun buildPrefs(ctx: Context): SharedPreferences {
        val app = ctx.applicationContext
        return try {
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app, FILE, key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            app.getSharedPreferences(FILE + "_fallback", Context.MODE_PRIVATE)
        }
    }

    fun token(ctx: Context): String = prefs(ctx).getString(K_TOKEN, "") ?: ""
    fun chatId(ctx: Context): String = prefs(ctx).getString(K_CHAT, "") ?: ""
    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ENABLED, false)
    fun isLinked(ctx: Context): Boolean = token(ctx).isNotBlank() && chatId(ctx).isNotBlank()

    fun save(ctx: Context, token: String, chatId: String, enabled: Boolean) {
        val tokenChanged = token.trim() != token(ctx)
        prefs(ctx).edit().putString(K_TOKEN, token.trim()).putString(K_CHAT, chatId.trim()).putBoolean(K_ENABLED, enabled).apply()
        if (tokenChanged) TelegramBridge.resetOffset(ctx)
        try { com.jarvis.assistant.powerguard.PowerGuard.syncCredentials(ctx) } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("TelegramRemote", e) }
        TelegramBridge.stop()
        TelegramRemoteService.ensure(ctx)
    }

    private fun ok(m: String) = JSONObject().put("success", true).put("message", m)
    private fun fail(m: String) = JSONObject().put("success", false).put("message", m)

    fun handleTool(ctx: Context, args: JSONObject): JSONObject {
        val app = ctx.applicationContext
        return when (args.optString("action", "status").lowercase()) {
            "open_settings" -> try {
                app.startActivity(Intent(app, TelegramSettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ok("Telegram remote settings opened. Type the bot token and chat id there yourself.")
            } catch (e: Exception) {
                fail("Could not open the Telegram remote settings: ${e.message}")
            }
            "on" -> if (!isLinked(app)) fail("Not linked yet. Call telegram_remote with action=open_settings so the user can enter the bot token and chat id.")
            else {
                prefs(app).edit().putBoolean(K_ENABLED, true).apply()
                TelegramRemoteService.ensure(app)
                ok("Telegram remote switched ON and the listener was started. This does not prove it is connected: call action=status for the real state.")
            }
            "off" -> {
                prefs(app).edit().putBoolean(K_ENABLED, false).apply()
                TelegramRemoteService.ensure(app)
                ok("Telegram remote is OFF.")
            }
            else -> ok(TelegramBridge.statusText(app)).put("linked", isLinked(app)).put("enabled", isEnabled(app))
        }
    }

    fun declaration(): JSONObject = JSONObject().put("name", "telegram_remote").put(
        "description",
        "ARKITAK's own Telegram remote-control link (NOT the Telegram messaging app). action=open_settings opens the screen where the user types the bot token and chat id; on / off switches the remote; status tells the REAL connection state (connected, or the exact error such as wrong token / user never pressed Start). Never say the remote works unless status says Connected. Never ask the user to speak the token or chat id."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject().put("action", JSONObject().put("type", "STRING").put("description", "open_settings, on, off or status"))
        )
    )
}
