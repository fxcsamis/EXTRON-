package com.jarvis.assistant.ui.settings

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.jarvis.assistant.util.Immersive
import com.jarvis.assistant.security.SecretVault

/**
 * Where the user types the phone password and app-lock passwords. Built in code, no layout file.
 * FLAG_SECURE keeps this screen out of screenshots, screen recording and screen share (so the assistant's own
 * look_at_screen and live screen share can never capture it). Saved passwords are never displayed again, only deleted.
 */
class VaultActivity : ComponentActivity() {

    private lateinit var content: LinearLayout

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 14f, color: Int = 0xFFB9C2D0.toInt(), bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun field(hint: String) = EditText(this).apply {
        this.hint = hint
        setHintTextColor(0xFF6B7585.toInt()); setTextColor(Color.WHITE)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine(true)
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        Immersive.fullBleed(window, 0xFF0A0D14.toInt())
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF0A0D14.toInt()) }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(24))
        }
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
        // the keyboard must not cover the fields now that the window is edge-to-edge
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            v.setPadding(0, 0, 0, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
            insets
        }
        Immersive.apply(window)
        render()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Immersive.apply(window)
    }

    private fun render() {
        content.removeAllViews()
        content.addView(label("ARKITAK Vault", 22f, 0xFFB388FF.toInt(), true))
        content.addView(label("Passwords are encrypted with this phone's Keystore. The AI never sees them: it can only say \"unlock\", and ARKITAK itself types the saved password. Saved passwords are never shown again."))

        if (!SecretVault.isAvailable(this)) {
            content.addView(label("The encrypted storage could not be opened on this phone, so nothing can be saved.", 15f, 0xFFFF6EE7.toInt(), true))
            return
        }

        content.addView(label("Phone unlock password / PIN", 16f, Color.WHITE, true))
        content.addView(label(if (SecretVault.hasPhone(this)) "Saved ✓" else "Not saved", 13f,
            if (SecretVault.hasPhone(this)) 0xFFD2B4FF.toInt() else 0xFF8C70D6.toInt()))
        val phoneField = field("Type the phone PIN or password")
        content.addView(phoneField)
        content.addView(button("Save phone password") {
            val v = cleanSecret(phoneField.text.toString())
            if (v.isEmpty()) toast("Type the password first")
            else if (SecretVault.savePhone(this, v)) { phoneField.setText(""); toast("Saved"); render() }
            else toast("Could not save")
        })
        if (SecretVault.hasPhone(this)) {
            content.addView(button("Delete phone password") { SecretVault.removePhone(this); toast("Deleted"); render() })
        }

        content.addView(label("App-lock passwords", 16f, Color.WHITE, true).apply { setPadding(0, dp(22), 0, dp(6)) })
        val appName = EditText(this).apply {
            hint = "App name, e.g. WhatsApp"; setHintTextColor(0xFF6B7585.toInt()); setTextColor(Color.WHITE); setSingleLine(true)
        }
        val appPass = field("Its app-lock password / PIN")
        content.addView(appName); content.addView(appPass)
        content.addView(button("Save app password") {
            val n = appName.text.toString(); val p = cleanSecret(appPass.text.toString())
            if (n.isBlank() || p.isEmpty()) toast("Type the app name and its password")
            else if (SecretVault.saveApp(this, n, p)) { toast("Saved"); render() }
            else toast("Could not save")
        })
        for (l in SecretVault.appLabels(this)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(label("🔒  $l", 15f, Color.WHITE), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(button("Delete") { SecretVault.removeApp(this, l); toast("Deleted"); render() })
            content.addView(row)
        }
        content.addView(label("Works with PIN pads and password boxes. Pattern and fingerprint/face-only locks cannot be operated by an app.", 12f, 0xFF6B7585.toInt()))
    }

    /** A keyboard can add a trailing space to a PIN; a digits-only PIN is saved without surrounding spaces. */
    private fun cleanSecret(raw: String): String {
        val t = raw.trim()
        return if (t.isNotEmpty() && t.all { it.isDigit() }) t else raw
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
