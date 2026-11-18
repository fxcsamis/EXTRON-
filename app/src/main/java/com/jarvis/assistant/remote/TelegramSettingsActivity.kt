package com.jarvis.assistant.remote

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.chat.ChatLlmSettingsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Screen where the user types the Telegram bot token and chat id themselves. */
class TelegramSettingsActivity : ComponentActivity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var chatLlmStatus: TextView? = null

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        chatLlmStatus?.text = ChatLlm.describe(this)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0A0D14.toInt())
            setPadding(dp(20), dp(40), dp(20), dp(20))
        }
        fun label(t: String) = TextView(this).apply { text = t; setTextColor(0xFFE9DBFF.toInt()); textSize = 14f; setPadding(0, dp(12), 0, dp(4)) }
        fun field(hint: String, value: String, pwd: Boolean) = EditText(this).apply {
            this.hint = hint; setText(value); setTextColor(0xFFFFFFFF.toInt()); setHintTextColor(0xFF8C70D6.toInt())
            inputType = if (pwd) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        }
        root.addView(TextView(this).apply { text = "Telegram Remote"; setTextColor(0xFFB388FF.toInt()); textSize = 22f })
        root.addView(label("Bot token"))
        val token = field("123456:ABC...", TelegramRemote.token(this), true).also { root.addView(it) }
        root.addView(label("Chat id"))
        val chat = field("e.g. 123456789", TelegramRemote.chatId(this), false).also { root.addView(it) }
        val enabled = CheckBox(this).apply {
            text = "Enable remote"; setTextColor(0xFFE9DBFF.toInt()); isChecked = TelegramRemote.isEnabled(this@TelegramSettingsActivity)
        }.also { root.addView(it) }
        val status = TextView(this).apply {
            setTextColor(0xFFE9DBFF.toInt()); textSize = 13f; setPadding(0, dp(12), 0, dp(4))
            text = TelegramBridge.statusText(this@TelegramSettingsActivity)
        }.also { root.addView(it) }
        chatLlmStatus = TextView(this).apply {
            setTextColor(0xFFB8A8E0.toInt()); textSize = 12f; setPadding(0, dp(8), 0, dp(4))
            text = ChatLlm.describe(this@TelegramSettingsActivity)
        }.also { root.addView(it) }
        root.addView(Button(this).apply {
            text = "Configure Chat LLM (Second LLM)"
            setOnClickListener {
                startActivity(Intent(this@TelegramSettingsActivity, ChatLlmSettingsActivity::class.java))
            }
        })
        root.addView(Button(this).apply {
            text = "Test connection"
            setOnClickListener {
                status.text = "Testing..."
                uiScope.launch {
                    // Tests the values typed above (even if not saved yet): checks the token, then really sends a message.
                    status.text = TelegramBridge.selfTest(token.text.toString(), chat.text.toString())
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Save"
            setOnClickListener {
                TelegramRemote.save(this@TelegramSettingsActivity, token.text.toString(), chat.text.toString(), enabled.isChecked)
                Toast.makeText(this@TelegramSettingsActivity, "Saved. Connecting... (open this screen again to see the status)", Toast.LENGTH_LONG).show()
                finish()
            }
        })
        setContentView(ScrollView(this).apply { setBackgroundColor(0xFF0A0D14.toInt()); addView(root) })
    }
}
