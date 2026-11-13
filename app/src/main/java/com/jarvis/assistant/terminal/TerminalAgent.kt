package com.jarvis.assistant.terminal

import android.content.Context
import android.os.SystemClock
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.jarvis.assistant.ui.popup.SystemPopupOverlay
import com.jarvis.assistant.ui.popup.SystemPopupOverlay.Line
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lets ARKITAK carry out a multi-step terminal task by itself: plan the next command, run it, read the
 * real output, decide the next step, and keep going until the goal is done or truly blocked -- instead of
 * stopping after one step and waiting to be asked again.
 *
 * Access: the agent can run ANY command, in the same Termux shell the person types in. Nothing is simulated: every
 * line in the popup and in the terminal is the real output of the real command, with its real exit code and time.
 *
 * Safety model (deliberately NOT configurable from the chat):
 *  - Ordinary and moderate-risk commands (installs, builds, git, file edits, nmap on the user's own network...)
 *    run with no pause at all.
 *  - A command CommandRisk flags as risky (sudo, a force git push, reset --hard, curl|sh, chmod -R, an app
 *    uninstall, a reboot...) is announced first, then waits [RISKY_GRACE_MS] so the user can say stop.
 *  - A command CommandRisk.forbidden() flags (wiping the whole phone/home/Termux, formatting storage, a fork bomb,
 *    removing Termux or ARKITAK itself) is irreversible, so the agent never runs it on its own: it shows a red popup
 *    and runs it only if the person taps RUN ANYWAY on that popup for that exact command.
 */
object TerminalAgent {

    private const val MAX_STEPS = 50
    private const val MAX_MINUTES = 45
    const val RISKY_GRACE_MS = 6_000L
    private const val MAX_SAME_BLOCK_IN_A_ROW = 3

    enum class Status { IDLE, PLANNING, RUNNING, WAITING_GRACE, DONE, BLOCKED, STOPPED, FAILED }

    data class State(
        val status: Status,
        val goal: String = "",
        val step: Int = 0,
        val lastCommand: String = "",
        val summary: String = ""
    )

    @Volatile var state: State = State(Status.IDLE)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stopRequested = AtomicBoolean(false)
    private var job: Job? = null
    private val PREVIEW_URL_RE = Regex("""https?://127\.0\.0\.1:\d+\S*""")

    private val SYSTEM = """
        You are the planning brain for ARKITAK Terminal, an autonomous agent that completes a task on an
        Android phone step by step by running real shell commands (Termux engine when connected: git, node,
        npm, python, pkg, nmap, curl...; otherwise Android's own limited shell) and reading their real output.

        Every turn you see the goal, the engine, the working folder, and the full result of the command you
        asked for last turn (or "(first turn)"). Reply with ONLY one JSON object, no other text:
        {"action":"run","command":"<one shell command line>","note":"<=15 words, what this step does"}
        {"action":"done","note":"<=30 words, what was accomplished, for the user"}
        {"action":"blocked","note":"<=30 words, what is missing or failed and why you cannot continue"}

        Rules:
        - One command per turn. Never chain unrelated steps with && hoping they all work; chain only steps
          that truly belong together (e.g. "cd x && npm install").
        - Judge success and failure from the REAL output and exit code you were given, never assume.
        - If a command fails, read the error and try a sensible fix (install a missing tool with pkg/npm/pip,
          create a missing folder, adjust a flag...) before giving up with "blocked".
        - If a command you asked for comes back refused for safety, do not repeat the same command: use
          "blocked" and explain what the user needs to decide, or find a different, safer way to the same goal.
        - There is no interactive prompt channel: never run a command that can stop and wait for a [Y/n]-style
          answer. Always add the non-interactive flag (pkg/apt: -y with DEBIAN_FRONTEND=noninteractive; npm: --yes
          where relevant; anything else: its documented non-interactive flag).
        - Never invent output, file contents, or success; only report what the terminal actually returned.
        - Say "done" only once the goal is genuinely achieved, not after a step that merely seems promising.
    """.trimIndent()

    fun requestStop() {
        stopRequested.set(true)
    }

    fun isRunning(): Boolean = state.status in setOf(Status.PLANNING, Status.RUNNING, Status.WAITING_GRACE)

    /** Starts a task in the background; returns immediately. Only one task runs at a time. */
    fun start(ctx: Context, goal: String): Boolean {
        if (isRunning()) return false
        val app = ctx.applicationContext
        stopRequested.set(false)
        state = State(Status.PLANNING, goal = goal)
        job = scope.launch { run(app, goal) }
        return true
    }

    private fun note(text: String) {
        TerminalHub.append("[agent] $text\n")
    }

    private fun speak(text: String) {
        JarvisConversationService.sendSystemNote("[SYSTEM] $text")
    }

    private fun popup(text: String, kind: Line = Line.NOTE) = SystemPopupOverlay.pushCodeLine(text, kind)

    private fun seconds(sinceMs: Long): String = "%.1f".format((SystemClock.elapsedRealtime() - sinceMs) / 1000.0)

    /** Red popup for a command the agent never runs by itself. True only if the person taps RUN ANYWAY. */
    private suspend fun askToAllow(app: Context, command: String, why: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        note("This command $why. Waiting for you to tap RUN ANYWAY or CANCEL on the popup: $command")
        speak("ARKITAK wants to run a step that cannot be undone: $command. It $why. It will only run if you tap RUN ANYWAY on the screen.")
        SystemPopupOverlay.showCritical(
            app, "DANGEROUS STEP",
            listOf(command, "This command $why. It cannot be undone.", "RUN ANYWAY চাপলে তবেই চলবে, না চাপলে চলবে না।"),
            id = "ARKITAK // TASK",
            onAck = { answer.complete(false) },
            actions = listOf(SystemPopupOverlay.Action("RUN ANYWAY") { answer.complete(true) }),
            ackLabel = "CANCEL"
        )
        var waited = 0L
        while (!answer.isCompleted && waited < 90_000L) {
            if (stopRequested.get()) break
            delay(200L)
            waited += 200L
        }
        return answer.isCompleted && answer.await()
    }

    private suspend fun run(app: Context, goal: String) {
        val openUrl: (String) -> Unit = { url ->
            try {
                com.jarvis.assistant.util.ActivityLauncherHelper.startActivitySafely(
                    app,
                    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TerminalAgent", e) }
        }
        note("Starting task: $goal")
        SystemPopupOverlay.startCodeGen(app, tag = "CODE GEN", onPreviewClicked = openUrl)
        popup("goal: $goal")

        val apiKey = AppPreferences(app).apiKey.trim()
        if (apiKey.isEmpty()) {
            finish(Status.FAILED, goal, 0, "No Gemini API key is set, so the agent has nothing to plan with. Add it in Settings.")
            return
        }

        // Real check of the engine before the first step, so a broken Termux link is shown at once and not as a silent wait.
        if (TermuxBridge.isReady(app)) {
            if (!TermuxBridge.verified) {
                SystemPopupOverlay.setCodeStatus("CHECKING TERMUX")
                val d = TermuxBridge.selfTest(app)
                d.lines.forEach { popup(it, if (d.ok) Line.OUT else Line.ERR) }
                if (!d.ok) {
                    val hint = TermuxBridge.guidance(d.issue)
                    finish(Status.FAILED, goal, 0, "Termux did not run the test command. " + hint.ifBlank { "Open Setup in the terminal and run step 5." })
                    return
                }
            } else {
                popup("Termux link: verified", Line.OUT)
            }
        } else {
            popup("Termux is not ready (not installed, or the RUN_COMMAND permission is missing). Using Android's own limited shell.", Line.ERR)
        }

        var detectedPreviewUrl: String? = null
        val turns = ArrayList<Pair<String, String>>()
        var lastResultText = "(first turn)"
        var sameBlockStreak = 0
        var lastBlockedCommand = ""
        val startedAt = System.currentTimeMillis()

        for (step in 1..MAX_STEPS) {
            if (stopRequested.get()) {
                finish(Status.STOPPED, goal, step, "Stopped by the user.")
                return
            }
            if (System.currentTimeMillis() - startedAt > MAX_MINUTES * 60_000L) {
                finish(Status.FAILED, goal, step, "Stopped automatically after $MAX_MINUTES minutes to avoid running forever.")
                return
            }

            state = State(Status.PLANNING, goal, step)
            SystemPopupOverlay.setCodeStatus("PLANNING · STEP $step")
            val session = TerminalHub.session(app)
            val context = "GOAL: $goal\nENGINE: ${session.activeEngine().name.lowercase()}\nFOLDER: ${session.cwd()}\nLAST RESULT:\n$lastResultText"
            turns.add("user" to context)
            if (turns.size > 16) { turns.removeAt(0); turns.removeAt(0) }

            val askedAt = SystemClock.elapsedRealtime()
            val reply = GeminiText.chat(app, apiKey, SYSTEM, turns) { msg -> popup(msg) }
            val text = reply.text
            if (text == null) {
                finish(Status.FAILED, goal, step, reply.error ?: "The planner did not answer.")
                return
            }
            popup("planner answered in ${seconds(askedAt)}s")
            turns.add("model" to text)

            val parsed = try { JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")) } catch (e: Exception) { null }
            val action = parsed?.optString("action")
            when (action) {
                "done" -> {
                    finish(Status.DONE, goal, step, parsed?.optString("note").orEmpty().ifBlank { "Task finished." }, detectedPreviewUrl)
                    return
                }
                "blocked" -> {
                    finish(Status.BLOCKED, goal, step, parsed?.optString("note").orEmpty().ifBlank { "The agent could not continue." }, detectedPreviewUrl)
                    return
                }
                "run" -> {
                    val command = parsed?.optString("command").orEmpty().trim()
                    if (command.isEmpty()) {
                        lastResultText = "(no command was given; reply again with a valid action)"
                        popup("planner sent no command; asking again", Line.ERR)
                        continue
                    }
                    val stepNote = parsed?.optString("note").orEmpty().ifBlank { command }
                    note("$stepNote\n$ $command")
                    popup(stepNote)
                    popup("$ $command", Line.CMD)

                    var approvedForbidden = false
                    val forbidden = CommandRisk.forbidden(command)
                    if (forbidden != null) {
                        SystemPopupOverlay.setCodeStatus("WAITING FOR YOUR TAP · STEP $step", Line.ERR)
                        val allowed = askToAllow(app, command, forbidden)
                        SystemPopupOverlay.startCodeGen(app, tag = "CODE GEN", reset = false, onPreviewClicked = openUrl)
                        if (stopRequested.get()) {
                            finish(Status.STOPPED, goal, step, "Stopped before the step ran: $command")
                            return
                        }
                        if (!allowed) {
                            sameBlockStreak = if (command == lastBlockedCommand) sameBlockStreak + 1 else 1
                            lastBlockedCommand = command
                            popup("not allowed by you; the command was not run", Line.ERR)
                            if (sameBlockStreak >= MAX_SAME_BLOCK_IN_A_ROW) {
                                finish(Status.BLOCKED, goal, step, "Kept asking for a command you did not allow ($forbidden): $command")
                                return
                            }
                            lastResultText = "NOT RUN: this command $forbidden and the user did not allow it. Find a different, safer way, or stop with \"blocked\" and tell the user what to decide."
                            continue
                        }
                        approvedForbidden = true
                        popup("allowed by you", Line.OK)
                    }

                    val verdict = CommandRisk.assess(command)
                    if (!approvedForbidden && verdict.needsConfirmation) {
                        state = State(Status.WAITING_GRACE, goal, step, command)
                        val secs = RISKY_GRACE_MS / 1000
                        note("About to run this in ${secs}s (${verdict.reason}). Say stop now to cancel it.")
                        speak("ARKITAK is about to run a riskier terminal step: $command (${verdict.reason}). It will start in $secs seconds unless you say stop.")
                        SystemPopupOverlay.showWarning(
                            app, "RISKY STEP",
                            listOf(command, verdict.reason, "${secs}s পরে চালানো হবে — থামাতে চাইলে এখনই \"stop\" বলুন"),
                            id = "ARKITAK // TASK"
                        )
                        var waited = 0L
                        while (waited < RISKY_GRACE_MS) {
                            if (stopRequested.get()) {
                                finish(Status.STOPPED, goal, step, "Stopped before the risky step ran: $command")
                                return
                            }
                            delay(200L)
                            waited += 200L
                        }
                        SystemPopupOverlay.startCodeGen(app, tag = "CODE GEN", reset = false, onPreviewClicked = openUrl)
                    }

                    state = State(Status.RUNNING, goal, step, command)
                    SystemPopupOverlay.setCodeStatus("RUNNING · STEP $step")
                    val ranAt = SystemClock.elapsedRealtime()
                    val deferred = TerminalHub.start(app, command, confirmed = true, timeoutMs = 300_000L, source = "ARKITAK", allowForbidden = approvedForbidden)
                    val outcome = deferred.await()
                    val took = seconds(ranAt)
                    if (outcome.exitCode == 0) {
                        popup("exit 0 · ${took}s", Line.OK)
                        SystemPopupOverlay.setCodeStatus("STEP $step OK", Line.OK)
                    } else {
                        popup("exit ${outcome.exitCode} · ${took}s", Line.ERR)
                        SystemPopupOverlay.setCodeStatus("STEP $step FAILED (exit ${outcome.exitCode})", Line.ERR)
                    }
                    lastResultText = "exit_code=${outcome.exitCode}\n" + outcome.output.take(3000)
                    PREVIEW_URL_RE.find(outcome.output)?.let { detectedPreviewUrl = it.value.trimEnd('.', ',', ')') }
                }
                else -> {
                    lastResultText = "(could not understand the last reply; it must be exactly one JSON object with action run/done/blocked)"
                    popup("planner reply was not valid JSON; asking again", Line.ERR)
                }
            }
        }
        finish(Status.FAILED, goal, MAX_STEPS, "Stopped after $MAX_STEPS steps without finishing, to avoid an endless loop.")
    }

    private fun finish(status: Status, goal: String, step: Int, summary: String, previewUrl: String? = null) {
        state = State(status, goal, step, summary = summary)
        note("[$status] $summary")
        if (status == Status.STOPPED) {
            SystemPopupOverlay.close()
        } else {
            SystemPopupOverlay.finishCodeGen(
                previewUrl, listOf(summary),
                label = if (status == Status.DONE) "DONE" else status.name,
                success = status == Status.DONE
            )
        }
        speak("[SYSTEM] Terminal task finished with status $status: $summary Tell the user in one or two short sentences.")
    }
}
