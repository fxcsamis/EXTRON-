package com.jarvis.assistant.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jarvis.assistant.BuildConfig
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * DEBUG-only helper allowing fake Telegram updates to be injected via `adb shell am broadcast`
 * without hitting Telegram servers or logging real credentials. Excluded completely from release builds.
 *
 * Example:
 *   adb shell am broadcast -a com.jarvis.assistant.DEBUG_INJECT_TELEGRAM \
 *     --es text "what is the capital of Japan?" --el update_id 9001
 */
class DebugTelegramInjectReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (!BuildConfig.DEBUG || intent?.action != ACTION_DEBUG_INJECT) return

        val app = context.applicationContext
        val rawJson = intent.getStringExtra(EXTRA_RAW_JSON)?.trim()
        val update = if (!rawJson.isNullOrEmpty()) {
            try {
                JSONObject(rawJson)
            } catch (e: Exception) {
                Log.w(TAG, "Invalid raw_json extra: ${e.message}")
                return
            }
        } else {
            val chatId = parseChatId(intent, app)
            val updateId = if (intent.hasExtra(EXTRA_UPDATE_ID)) {
                intent.getLongExtra(EXTRA_UPDATE_ID, syntheticSeq.getAndIncrement())
            } else {
                syntheticSeq.getAndIncrement()
            }
            val callbackData = intent.getStringExtra(EXTRA_CALLBACK_DATA)?.trim()
            if (!callbackData.isNullOrEmpty()) {
                JSONObject().apply {
                    put("update_id", updateId)
                    put("callback_query", JSONObject().apply {
                        put("id", "dbg_cb_$updateId")
                        put("from", JSONObject().put("id", chatId))
                        put("message", JSONObject().put("chat", JSONObject().put("id", chatId)))
                        put("data", callbackData)
                    })
                }
            } else {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                JSONObject().apply {
                    put("update_id", updateId)
                    put("message", JSONObject().apply {
                        put("message_id", updateId)
                        put("chat", JSONObject().put("id", chatId))
                        put("text", text)
                    })
                }
            }
        }

        val accepted = TelegramBridge.injectUpdate(app, update)
        Log.i(TAG, "Injected debug update_id=${update.optLong("update_id")} accepted=$accepted")
    }

    private fun parseChatId(intent: Intent, app: Context): Long {
        val str = intent.getStringExtra(EXTRA_CHAT_ID)?.trim()?.toLongOrNull()
        if (str != null) return str
        if (intent.hasExtra(EXTRA_CHAT_ID)) return intent.getLongExtra(EXTRA_CHAT_ID, 0L)
        return TelegramRemote.chatId(app).trim().toLongOrNull() ?: 0L
    }

    companion object {
        private const val TAG = "DebugTelegramInject"
        const val ACTION_DEBUG_INJECT = "com.jarvis.assistant.DEBUG_INJECT_TELEGRAM"
        const val EXTRA_TEXT = "text"
        const val EXTRA_CHAT_ID = "chat_id"
        const val EXTRA_UPDATE_ID = "update_id"
        const val EXTRA_CALLBACK_DATA = "callback_data"
        const val EXTRA_RAW_JSON = "raw_json"

        private val syntheticSeq = AtomicLong(9_000_000L)
    }
}
