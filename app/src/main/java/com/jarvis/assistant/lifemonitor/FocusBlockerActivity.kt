package com.jarvis.assistant.lifemonitor

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.jarvis.assistant.ui.popup.HudDialogBuilder
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Phase 8 — Non-destructive Temporary Focus / Panic Focus Guard screen.
 * Appears when a distraction app (Social/Reels/Gaming) is opened during Class, Office,
 * or Temporary Focus Panic Mode. Always preserves Emergency Call & Emergency Override.
 */
class FocusBlockerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BLOCKED_PKG = "blocked_pkg"
        const val EXTRA_FOCUS_MODE = "focus_mode"
        const val EXTRA_FOCUS_TITLE = "focus_title"
        const val EXTRA_END_MS = "focus_end_ms"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)

        val blockedPkg = intent.getStringExtra(EXTRA_BLOCKED_PKG).orEmpty()
        val mode = intent.getStringExtra(EXTRA_FOCUS_MODE).orEmpty().ifBlank { "FOCUS" }
        val title = intent.getStringExtra(EXTRA_FOCUS_TITLE).orEmpty().ifBlank { "Active Focus Session" }
        val endMs = intent.getLongExtra(EXTRA_END_MS, 0L)
        val remainingMin = ((endMs - System.currentTimeMillis()).coerceAtLeast(0L) / 60_000L).toInt()

        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }

        val tvBadge = TextView(this).apply {
            text = "ARKITAK FOCUS GUARD • $mode"
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val tvTitle = TextView(this).apply {
            text = title
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, (10 * dp).toInt(), 0, (8 * dp).toInt())
        }
        val tvBody = TextView(this).apply {
            val remLine = if (remainingMin > 0) "বাকি সময়: প্রায় $remainingMin মিনিট।\n" else ""
            text = "তুমি এখন '$mode' সেশনে আছো, King।\n$remLine\nসাময়িকভাবে '$blockedPkg' সীমিত করা হয়েছে যাতে তোমার মনোযোগ নষ্ট না হয়। জরুরি প্রয়োজন বা অসুস্থতায় নিচের Emergency Override ব্যবহার করতে পারো।"
            textSize = 15f
            setPadding(0, 0, 0, (22 * dp).toInt())
        }

        val btnReturn = Button(this).apply {
            text = "Return to Focus (ফোকাসে ফিরে যাও)"
            isAllCaps = false
            minimumHeight = (50 * dp).toInt()
            setOnClickListener {
                startActivity(
                    Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
                finish()
            }
        }

        val btnEmergencyCall = Button(this).apply {
            text = "Emergency Call / Dialer"
            isAllCaps = false
            minimumHeight = (48 * dp).toInt()
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Throwable) {
                }
            }
        }

        val btnOverride = Button(this).apply {
            text = "Emergency Override (জরুরি কারণে বন্ধ করো)"
            isAllCaps = false
            minimumHeight = (48 * dp).toInt()
            setOnClickListener {
                HudDialogBuilder(this@FocusBlockerActivity)
                    .setTitle("Emergency Override")
                    .setMessage("জরুরি ফোন কল, অসুস্থতা বা গুরুত্বপূর্ণ প্রয়োজনে Focus Restriction এখনই বন্ধ করতে চাও?")
                    .setPositiveButton("হ্যাঁ, Override করো") { _, _ ->
                        CoroutineScope(Dispatchers.Main).launch {
                            FocusAndDisciplineController.endFocusSession(
                                applicationContext,
                                confirmedByUser = true,
                                isEmergencyOverride = true,
                                overrideReason = "Owner Emergency Override from FocusBlocker"
                            )
                            finish()
                        }
                    }
                    .setNegativeButton("থাক, ফোকাসে থাকবো", null)
                    .show()
            }
        }

        root.addView(tvBadge)
        root.addView(tvTitle)
        root.addView(tvBody)
        root.addView(btnReturn)
        root.addView(btnEmergencyCall)
        root.addView(btnOverride)
        setContentView(root)
    }
}
