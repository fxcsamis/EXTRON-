package com.jarvis.assistant.longmem

import android.app.AlertDialog
import android.app.KeyguardManager
import androidx.activity.result.contract.ActivityResultContracts
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.util.Immersive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Memory Dashboard: everything ARKITAK remembers, in one place. See it, edit it, delete it, export it.
 * FLAG_SECURE: no screenshots or screen sharing of this screen (it can show private memories).
 */
class MemoryDashboardActivity : ComponentActivity() {

    private lateinit var content: LinearLayout
    private var authenticated = false
    private val authLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) { authenticated = true; render() } else finish()
    }
    private val bg = 0xFF0A0D14.toInt()
    private val purple = 0xFFB388FF.toInt()
    private val soft = 0xFFE9DBFF.toInt()
    private val dim = 0xFF8C70D6.toInt()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 14f, color: Int = soft, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun btn(text: String, onClick: () -> Unit) = Button(this).apply { this.text = text; textSize = 12f; setOnClickListener { onClick() } }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { setColor(0xFF121826.toInt()); setStroke(dp(1), 0xFF3A2F66.toInt()); cornerRadius = dp(12).toFloat() }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        Immersive.fullBleed(window, bg)
        val scroll = ScrollView(this).apply { setBackgroundColor(bg) }
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(30), dp(16), dp(30)) }
        scroll.addView(content, ViewGroup.LayoutParams(-1, -2))
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets -> v.setPadding(0, 0, 0, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom); insets }
        Immersive.apply(window)
        // Nobody can open the memory without the phone's own lock (PIN, pattern, password or fingerprint).
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (km.isDeviceSecure) {
            @Suppress("DEPRECATION")
            val i = km.createConfirmDeviceCredentialIntent("ARKITAK Memory", "Confirm it is you to see your memory")
            if (i != null) { authLauncher.launch(i); return }
        }
        authenticated = true
        render()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Immersive.apply(window)
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    private fun day(ms: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(ms))

    private fun render() {
        content.removeAllViews()
        if (!authenticated) return
        content.addView(label("ARKITAK // MEMORY", 22f, purple, true))
        val all = LongMemory.all(this)
        val days = LongMemory.historyDays(this)
        content.addView(label("${all.size} memories · ${days.size} days of conversation kept (${days.sumOf { it.second }} turns) · ${LongMemory.storageBytes(this) / 1024} KB used", 12f, dim))

        // ---- self-improvement (what ARKITAK measures about its own answers and what it learned)
        content.addView(label("Self-improvement", 16f, Color.WHITE, true).apply { setPadding(0, dp(14), 0, dp(2)) })
        val rep = com.jarvis.assistant.selfimprove.SelfImprove.report(this)
        content.addView(label(rep.optString("message"), 12f, dim))
        val weakTypes = rep.optJSONArray("weakest_answer_types")
        if (weakTypes != null && weakTypes.length() > 0) content.addView(label("Weakest: " + (0 until weakTypes.length()).joinToString { weakTypes.getString(it) }, 12f, dim))
        val badTools = rep.optJSONArray("tools")
        if (badTools != null) for (i in 0 until minOf(badTools.length(), 3)) {
            val t = badTools.getJSONObject(i)
            if (t.optInt("failure_percent") >= 30) content.addView(label("Tool ${t.optString("tool")}: failed ${t.optInt("failed")} of ${t.optInt("calls")} times", 12f, dim))
        }
        val learning = com.jarvis.assistant.selfimprove.SelfImprove.isEnabled(this)
        content.addView(btn(if (learning) "Learning from feedback: ON (tap to turn off)" else "Learning from feedback: OFF (tap to turn on)") {
            com.jarvis.assistant.selfimprove.SelfImprove.setEnabled(this, !learning); render()
        })
        for (l in com.jarvis.assistant.selfimprove.SelfImprove.lessonsList(this)) {
            val c = card()
            c.addView(label(l.text))
            c.addView(label("${l.status.uppercase()} · evidence ${l.evidence} · ${l.kind} · ${l.source}", 11f, dim))
            val lr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            lr.addView(btn(if (l.status == "active") "Turn off" else "Turn on") {
                com.jarvis.assistant.selfimprove.SelfImprove.setLesson(this, l.id, if (l.status == "active") "disable" else "enable"); render()
            })
            lr.addView(btn("Delete") { com.jarvis.assistant.selfimprove.SelfImprove.setLesson(this, l.id, "delete"); render() })
            c.addView(lr); content.addView(c)
        }

        val pend = LongMemory.pendingList(this)
        if (pend.isNotEmpty()) {
            content.addView(label("Waiting for your permission", 16f, Color.WHITE, true))
            for (m in pend) {
                val c = card()
                c.addView(label(m.text))
                c.addView(label("${m.cat} · sensitive: saved only if you say yes", 11f, dim))
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(btn("Remember") { LongMemory.approve(this, m.id); render() })
                row.addView(btn("Do not save") { LongMemory.reject(this, m.id); render() })
                c.addView(row); content.addView(c)
            }
        }

        for (cat in Cat.values()) {
            val list = LongMemory.byCat(this, cat)
            content.addView(label("${cat.title}  (${list.size})", 16f, Color.WHITE, true).apply { setPadding(0, dp(14), 0, dp(2)) })
            if (list.isEmpty()) { content.addView(label("Nothing saved yet.", 12f, dim)); continue }
            for (m in list) {
                val c = card()
                c.addView(label(m.text))
                c.addView(label("${"★".repeat(m.importance)} · ${day(m.updatedAt)} · ${if (m.verified) "confirmed" else "UNCONFIRMED guess"} · ${m.source}" +
                    (if (m.context.isNotBlank()) " · ${m.context.take(60)}" else ""), 11f, dim))
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
                row.addView(btn("Edit") { edit(m) })
                row.addView(btn("Delete") { confirm("Delete this memory?") { LongMemory.delete(this, m.id); render() } })
                c.addView(row); content.addView(c)
            }
        }

        content.addView(label("Last ${LongMemory.HISTORY_DAYS} days of conversation", 16f, Color.WHITE, true).apply { setPadding(0, dp(18), 0, dp(2)) })
        if (days.isEmpty()) content.addView(label("No conversation saved yet.", 12f, dim))
        for ((d, n) in days) {
            val c = card()
            c.addView(label("$d — $n turns", 14f))
            c.setOnClickListener { showDay(d) }
            content.addView(c)
        }

        content.addView(label("Recent actions ARKITAK took (audit log)", 16f, Color.WHITE, true).apply { setPadding(0, dp(18), 0, dp(2)) })
        val a = LongMemory.auditTail(this, 15)
        if (a.isEmpty()) content.addView(label("Nothing yet.", 12f, dim)) else a.reversed().forEach { content.addView(label(it, 11f, dim)) }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(18), 0, 0) }
        row.addView(btn("Export to Downloads") {
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    LongMemoryTools.handle("memory_export", this@MemoryDashboardActivity, org.json.JSONObject())
                }
                toast(r.optString("message"))
            }
        })
        row.addView(btn("Delete ALL memories") {
            confirm("Delete every saved memory? This cannot be undone.") { confirm("Really delete everything ARKITAK remembers about you?") { LongMemory.deleteAll(this); render() } }
        })
        content.addView(row)
        content.addView(btn("Close") { finish() })
    }

    private fun confirm(msg: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("Yes") { _, _ -> yes() }.setNegativeButton("No", null).show()
    }

    private fun edit(m: Mem) {
        val et = EditText(this).apply { setText(m.text); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; setPadding(dp(16), dp(10), dp(16), dp(10)) }
        AlertDialog.Builder(this).setTitle("Edit memory").setView(et)
            .setPositiveButton("Save") { _, _ -> if (LongMemory.update(this, m.id, et.text.toString())) render() else toast("Not saved (empty, or it contains a password/PIN)") }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showDay(d: String) {
        val turns = LongMemory.readDay(this, d)
        val tv = TextView(this).apply {
            text = turns.joinToString("\n\n") { "${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it.t))}  You: ${it.user}\nARKITAK: ${it.assistant}" }
            textSize = 13f; setPadding(dp(16), dp(10), dp(16), dp(10)); setTextIsSelectable(true)
        }
        AlertDialog.Builder(this).setTitle(d).setView(ScrollView(this).apply { addView(tv) }).setPositiveButton("Close", null)
            .setNeutralButton("Delete this day") { _, _ -> confirm("Delete the conversation of $d?") { java.io.File(java.io.File(LongMemory.root(this), "conversation_history"), "$d.jsonl").delete(); render() } }.show()
    }
}
