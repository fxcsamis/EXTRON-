package com.jarvis.assistant.chat

import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Setup screen of the second LLM. Only the API key is needed: provider, base URL and model are picked automatically
 * (like the main ARKITAK key). "Advanced" holds optional overrides.
 */
class ChatLlmSettingsActivity : ComponentActivity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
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
            setSingleLine(true)
            inputType = if (pwd) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(TextView(this).apply { text = "Chat LLM (Second LLM)"; setTextColor(0xFFB388FF.toInt()); textSize = 22f })
        root.addView(TextView(this).apply {
            text = "Exclusively handles all conversations, Telegram replies, SMS & messaging tasks, and call assistant speech. " +
                "Just paste an API key: the provider, base URL and model are chosen automatically (Gemini, Groq, OpenRouter, DeepSeek, OpenAI, xAI, Cerebras). " +
                "Chat LLM is mandatory and completely separate from ARKITAK's Main LLM (never falls back to Main LLM)."
            setTextColor(0xFFB8A8E0.toInt()); textSize = 12f; setPadding(0, dp(6), 0, dp(6))
        })

        root.addView(label("Chat LLM API key (required, separate from Main LLM)"))
        val key = field("paste key here", ChatLlm.savedKey(this), true).also { root.addView(it) }
        val detected = TextView(this).apply { setTextColor(0xFF9BE8B0.toInt()); textSize = 12f; setPadding(0, dp(4), 0, 0); text = ChatLlm.previewKey(key.text.toString()) }
        root.addView(detected)
        key.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { detected.text = ChatLlm.previewKey(s?.toString().orEmpty()) }
        })
        root.addView(Button(this).apply {
            text = "Paste key from clipboard"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val t = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) key.setText(t) else Toast.makeText(this@ChatLlmSettingsActivity, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
            }
        })

        // ---- advanced (optional)
        val advBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val rAuto = RadioButton(this).apply { text = "Auto (recommended)"; setTextColor(0xFFE9DBFF.toInt()); id = View.generateViewId() }
        val rGemini = RadioButton(this).apply { text = "Gemini"; setTextColor(0xFFE9DBFF.toInt()); id = View.generateViewId() }
        val rOpenAi = RadioButton(this).apply { text = "OpenAI-compatible (needs base URL)"; setTextColor(0xFFE9DBFF.toInt()); id = View.generateViewId() }
        group.addView(rAuto); group.addView(rGemini); group.addView(rOpenAi)
        when (ChatLlm.savedMode(this)) {
            "gemini" -> rGemini.isChecked = true
            "openai" -> rOpenAi.isChecked = true
            else -> rAuto.isChecked = true
        }
        advBox.addView(label("Provider"))
        advBox.addView(group)
        advBox.addView(label("Model name (empty = automatic)"))
        val model = field("automatic", ChatLlm.savedModel(this), false).also { advBox.addView(it) }
        advBox.addView(label("Base URL (empty = automatic, must be https)"))
        val base = field("automatic", ChatLlm.savedBaseUrl(this), false).also { advBox.addView(it) }
        val hasAdvanced = model.text.isNotBlank() || base.text.isNotBlank() || !rAuto.isChecked
        if (hasAdvanced) advBox.visibility = View.VISIBLE
        root.addView(Button(this).apply {
            text = "Advanced (optional)"
            setOnClickListener { advBox.visibility = if (advBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        })
        root.addView(advBox)

        val status = TextView(this).apply {
            setTextColor(0xFFE9DBFF.toInt()); textSize = 13f; setPadding(0, dp(12), 0, dp(4))
            text = ChatLlm.describe(this@ChatLlmSettingsActivity)
        }.also { root.addView(it) }

        fun saveNow() {
            val mode = if (rOpenAi.isChecked) "openai" else if (rGemini.isChecked) "gemini" else "auto"
            ChatLlm.saveMode(this, mode, key.text.toString(), model.text.toString(), base.text.toString())
        }

        root.addView(Button(this).apply {
            text = "Save and test"
            setOnClickListener {
                saveNow()
                if (!ChatLlm.isConfigured(this@ChatLlmSettingsActivity)) {
                    status.text = ChatLlm.UNCONFIGURED_MESSAGE
                    return@setOnClickListener
                }
                status.text = "Testing..."
                uiScope.launch { status.text = ChatLlm.test(this@ChatLlmSettingsActivity) }
            }
        })
        root.addView(Button(this).apply {
            text = "Save"
            setOnClickListener {
                saveNow()
                Toast.makeText(this@ChatLlmSettingsActivity, "Saved.", Toast.LENGTH_SHORT).show()
                finish()
            }
        })
        setContentView(ScrollView(this).apply { setBackgroundColor(0xFF0A0D14.toInt()); addView(root) })
    }
}
