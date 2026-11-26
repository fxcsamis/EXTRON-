package com.jarvis.assistant.terminal

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.jarvis.assistant.util.Immersive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The ARKITAK Terminal screen. Full screen (status and navigation bars hidden), output, input line, quick keys,
 * engine switch, Termux connection indicator and the setup menu.
 */
class TerminalActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AUTO_SETUP = "auto_setup"

        /** True while the terminal screen is in front (the floating status window is hidden then). */
        @Volatile var visible = false

        private const val PREFS = "terminal"
        private const val K_FONT = "font_sp"
        private const val GREEN = 0xFF2E7D32.toInt()
        private const val RED = 0xFFC62828.toInt()
        private const val GREY = 0xFF4B5563.toInt()
        private const val SLATE = 0xFF2D3748.toInt()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var rootView: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var outputView: TextView
    private lateinit var input: EditText
    private lateinit var engineChip: TextView
    private lateinit var bridgeChip: TextView
    private var historyIndex = -1
    private var fontSp = 12f
    private var fixDialogShowing = false
    private var recheckOnResume = false
    private var skipFixDialogOnce = false
    private var preflightStarted = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fontSp = getSharedPreferences(PREFS, MODE_PRIVATE).getFloat(K_FONT, 12f)

        // Solid dark window (no theme-colored band at the top), then draw edge to edge with the bars hidden.
        window.setBackgroundDrawable(ColorDrawable(0xFF0B0F14.toInt()))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WindowCompat.setDecorFitsSystemWindows(window, false)

        buildUi()
        setContentView(rootView)
        Immersive.apply(window)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                val p = dp(6)
                v.setPadding(p + bars.left, p + bars.top, p + bars.right, p + maxOf(bars.bottom, ime.bottom))
                WindowInsetsCompat.CONSUMED
            }
        }

        outputView.text = TerminalHub.snapshot()
        if (outputView.text.isBlank()) TerminalHub.append("ARKITAK Terminal. Type 'help'.\n")
        scope.launch { TerminalHub.events.collect { onEvent(it) } }
        refreshHeader()
        scrollToEnd()
        if (intent.getBooleanExtra(EXTRA_AUTO_SETUP, false)) {
            TerminalHub.append("First time here: connecting Termux gives you git, node, python, nmap and more.\n")
            showSetup()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) Immersive.apply(window)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        TerminalStatusOverlay.hide()
        refreshHeader()
        if (recheckOnResume) {
            recheckOnResume = false
            skipFixDialogOnce = true
            submit("bridge")
        } else if (!preflightStarted) {
            preflightStarted = true
            preflight()
        }
    }

    override fun onPause() {
        visible = false
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun pill(label: String, color: Int, textSp: Float = 13f, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = textSp
        typeface = Typeface.MONOSPACE
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(12).toFloat() }
        setOnClickListener { onClick() }
    }

    private fun setChip(chip: TextView, text: String, color: Int) {
        chip.text = text
        (chip.background as? GradientDrawable)?.setColor(color)
    }

    private fun buildUi() {
        rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B0F14.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = "ARKITAK"
            setTextColor(0xFF7FDBFF.toInt())
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bridgeChip = pill("Termux ?", GREY, 11f) { submit("bridge") }
        engineChip = pill("engine", SLATE, 11f) { cycleEngine() }
        header.addView(bridgeChip)
        header.addView(engineChip, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, 0, 0) })
        header.addView(pill("Setup", 0xFF1E88E5.toInt(), 11f) { showSetup() }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, 0, 0) })
        rootView.addView(header)

        outputView = TextView(this).apply {
            setTextColor(0xFFD6E2F0.toInt())
            textSize = fontSp
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        scroll = ScrollView(this).apply { addView(outputView) }
        rootView.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val keys = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun key(label: String, action: () -> Unit) {
            keys.addView(pill(label, 0xFF1F2937.toInt(), 12f, action), LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) })
        }
        key("Ctrl+C") { TerminalHub.session(this).cancel() }
        key("Up") { browseHistory(-1) }
        key("Dn") { browseHistory(1) }
        key("Tab") { insert("  ") }
        key("/") { insert("/") }
        key("~") { insert("~") }
        key("-") { insert("-") }
        key("|") { insert("|") }
        key("&") { insert("&") }
        key(">") { insert(">") }
        key("A-") { changeFont(-1f) }
        key("A+") { changeFont(1f) }
        key("clear") { submit("clear") }
        rootView.addView(HorizontalScrollView(this).apply { addView(keys); isHorizontalScrollBarEnabled = false })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        input = EditText(this).apply {
            hint = "command (type help)"
            setHintTextColor(0xFF6B7280.toInt())
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 4
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false
            }
        }
        row.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(pill("Run", 0xFF43A047.toInt()) { send() }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(6), 0, 0, 0) })
        rootView.addView(row)
    }

    private fun changeFont(delta: Float) {
        fontSp = (fontSp + delta).coerceIn(8f, 24f)
        outputView.textSize = fontSp
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putFloat(K_FONT, fontSp).apply()
    }

    private fun onEvent(text: String) {
        if (text == TerminalHub.CLEAR_MARK) {
            outputView.text = ""
            return
        }
        outputView.append(text)
        if (outputView.length() > 120_000) outputView.text = outputView.text.takeLast(80_000)
        scrollToEnd()
        refreshHeader()
    }

    private fun scrollToEnd() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun refreshHeader() {
        val s = TerminalHub.session(this)
        setChip(engineChip, s.engine.name.lowercase() + ">" + s.activeEngine().name.lowercase(), SLATE)
        when {
            !TermuxBridge.isInstalled(this) -> setChip(bridgeChip, "Termux -", GREY)
            !TermuxBridge.hasPermission(this) -> setChip(bridgeChip, "Termux !", RED)
            TermuxBridge.verified -> setChip(bridgeChip, "Termux OK", GREEN)
            TermuxBridge.lastIssue != TermuxBridge.Issue.NONE -> setChip(bridgeChip, "Termux !", RED)
            else -> setChip(bridgeChip, "Termux ?", GREY)
        }
    }

    private fun cycleEngine() {
        val s = TerminalHub.session(this)
        val all = TerminalSession.Engine.values()
        s.engine = all[(s.engine.ordinal + 1) % all.size]
        refreshHeader()
    }

    private fun insert(text: String) {
        val pos = input.selectionStart.coerceAtLeast(0)
        input.text.insert(pos, text)
    }

    private fun browseHistory(step: Int) {
        val h = TerminalHub.session(this).history
        if (h.isEmpty()) return
        historyIndex = if (historyIndex == -1) {
            if (step < 0) h.size - 1 else -1
        } else {
            (historyIndex + step).coerceIn(0, h.size - 1)
        }
        if (historyIndex >= 0) {
            input.setText(h[historyIndex])
            input.setSelection(input.text.length)
        }
    }

    // ------------------------------------------------------------------ running commands

    private fun send() {
        val line = input.text.toString().trim()
        if (line.isEmpty()) return
        input.setText("")
        submit(line)
    }

    private fun submit(line: String, confirmed: Boolean = false) {
        if (TerminalHub.isBusy()) {
            // The running command may be waiting on a prompt (e.g. "Do you want to continue? [Y/n]");
            // try delivering this as its answer before refusing.
            scope.launch {
                if (!TerminalHub.sendInput(this@TerminalActivity, line)) {
                    // Say it in the terminal itself (not only a toast), so a typed command never just "does nothing".
                    val r = TerminalHub.running.value
                    val who = if (r != null) "${r.source}: ${r.command}" else "a command"
                    TerminalHub.append("[busy] $who is still running, so \"$line\" was NOT run. Press Ctrl+C to stop it, then send it again.\n")
                    Toast.makeText(this@TerminalActivity, "A command is still running. Press Ctrl+C to stop it.", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        historyIndex = -1
        val deferred = TerminalHub.start(this, line, confirmed, 600_000L, "you")
        scope.launch {
            val outcome = deferred.await()
            if (outcome.needsConfirmation) confirmRisky(line, outcome.reason)
            afterCommand()
        }
    }

    private fun afterCommand() {
        refreshHeader()
        if (TermuxBridge.lastIssue == TermuxBridge.Issue.EXTERNAL_APPS_DISABLED) {
            if (skipFixDialogOnce) skipFixDialogOnce = false else showFixDialog()
        } else {
            skipFixDialogOnce = false
        }
    }

    private fun confirmRisky(line: String, reason: String) {
        AlertDialog.Builder(this)
            .setTitle("Risky command")
            .setMessage("$reason\n\n$line\n\nRun it anyway?")
            .setPositiveButton("Run") { _, _ -> submit(line, true) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Silent check when the screen opens, so the connection state is known before the first command. */
    private fun preflight() {
        if (!TermuxBridge.isReady(this) || TermuxBridge.verified) return
        setChip(bridgeChip, "Termux ...", GREY)
        scope.launch {
            val d = TermuxBridge.selfTest(applicationContext)
            refreshHeader()
            if (d.issue == TermuxBridge.Issue.EXTERNAL_APPS_DISABLED) showFixDialog()
        }
    }

    // ------------------------------------------------------------------ setup dialogs

    private fun showFixDialog() {
        if (fixDialogShowing || isFinishing) return
        fixDialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("Termux-এ একবার অনুমতি দিন")
            .setMessage(
                "Termux এখন বাইরের অ্যাপের কমান্ড আটকে দিচ্ছে। ঠিক করতে:\n\n" +
                    "১. নিচে \"Termux খুলুন\" চাপুন (কমান্ড কপি হবে)\n" +
                    "২. Termux-এ স্ক্রিন চেপে ধরে Paste করুন, তারপর Enter চাপুন\n" +
                    "৩. Termux পুরোপুরি বন্ধ করে (নোটিফিকেশনে Exit) আবার খুলুন\n" +
                    "৪. ARKITAK-এ ফিরে এলে নিজে থেকেই আবার পরীক্ষা হবে"
            )
            .setPositiveButton("Termux খুলুন") { _, _ ->
                recheckOnResume = true
                if (!TerminalSetup.copyAndOpenTermux(this)) {
                    recheckOnResume = false
                    Toast.makeText(this, "Termux খোলা যায়নি", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("আবার পরীক্ষা") { _, _ -> submit("bridge") }
            .setNegativeButton("বন্ধ", null)
            .setOnDismissListener { fixDialogShowing = false }
            .show()
    }

    private fun showSetup() {
        val sshCount = com.jarvis.assistant.terminal.ssh.SshHostStore.getInstance(this).listHosts().size
        val items = arrayOf(
            "1. Allow ARKITAK to run commands in Termux",
            "2. Open Termux (the one-time command is copied)",
            "3. Termux: display over other apps",
            "4. Termux: battery settings",
            "5. Check the Termux connection",
            "6. Install tools (git, node, python, nmap...)",
            "7. Install Claude Code",
            "8. Screen lock permission (Device Admin: ${TerminalSetup.deviceAdminStatus(this)})",
            "9. Read unseen messages (Notification access: ${TerminalSetup.notificationAccessStatus(this)})",
            "10. Remote SSH hosts ($sshCount configured)",
            "Show status"
        )
        AlertDialog.Builder(this)
            .setTitle("Terminal setup")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> TerminalSetup.requestRunCommandPermission(this)
                    1 -> {
                        recheckOnResume = true
                        if (!TerminalSetup.copyAndOpenTermux(this)) {
                            recheckOnResume = false
                            Toast.makeText(this, "Termux is not installed or could not be opened.", Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this, "Command copied. Paste it in Termux, press Enter, then restart Termux.", Toast.LENGTH_LONG).show()
                        }
                    }
                    2 -> try { TerminalSetup.openTermuxOverlaySettings(this) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TerminalActivity", e) }
                    3 -> try { TerminalSetup.openBatterySettings(this) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TerminalActivity", e) }
                    4 -> submit("bridge")
                    5 -> submit("setup tools")
                    6 -> submit("setup claude")
                    7 -> TerminalSetup.requestDeviceAdmin(this)
                    8 -> TerminalSetup.openNotificationAccessSettings(this)
                    9 -> com.jarvis.assistant.terminal.ssh.SshHostsUi.showManagerDialog(this)
                    else -> submit("status")
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
