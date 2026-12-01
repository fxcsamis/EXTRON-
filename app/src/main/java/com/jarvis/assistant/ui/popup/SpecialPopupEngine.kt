package com.jarvis.assistant.ui.popup

import android.content.Context
import android.content.Intent
import android.util.Log
import com.jarvis.assistant.util.ActivityLauncherHelper
import com.jarvis.assistant.util.Swallow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class SpecialPopupFollowUp(
    val label: String,
    val prompt: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("label", label)
        put("prompt", prompt)
    }

    companion object {
        fun fromJson(obj: JSONObject): SpecialPopupFollowUp? {
            val label = obj.optString("label", obj.optString("title", "")).trim()
            val prompt = obj.optString("prompt", obj.optString("query", label)).trim()
            if (label.isBlank() || prompt.isBlank()) return null
            return SpecialPopupFollowUp(label.take(44), prompt.take(300))
        }
    }
}

data class PendingDomPatch(
    val patchId: Int,
    val type: String, // "slots", "append_feature", "prepend_feature", "remove_feature", "data"
    val payloadJson: String
)

data class SpecialPopupState(
    val isOpen: Boolean = false,
    val designId: String = "",
    val title: String = "ARKITAK Canvas",
    val subtitle: String = "",
    val accentColorHex: String = "#38BDF8",
    val rawHtml: String = "",
    val rawCss: String = "",
    val rawScript: String = "",
    val stateData: JSONObject = JSONObject(),
    val followUps: List<SpecialPopupFollowUp> = emptyList(),
    val features: List<String> = emptyList(),
    val htmlRevision: Int = 0,
    val incrementalPatch: PendingDomPatch? = null,
    val isUpdating: Boolean = false,
    val updatingStatus: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Dynamic, AI-self-designed Special Popup engine.
 *
 * Unlike fixed native templates, ARKITAK can author bespoke HTML5 + CSS3 + SVG + Canvas + JavaScript UIs
 * on demand for any topic (Weather, Tools explorer, System health, Study quizzes, Finance, Schedules, etc.),
 * persist and inspect designs, evolve them incrementally with new features, push live DOM/data updates
 * without flicker, and receive two-way follow-up interactions directly from the popup UI.
 */
object SpecialPopupEngine {

    private const val TAG = "SpecialPopupEngine"
    private const val DESIGNS_DIR = "arkitak_special_popups/designs"
    private const val MAX_HTML_CHARS = 180_000
    private const val MAX_CSS_CHARS = 48_000
    private const val MAX_SCRIPT_CHARS = 48_000

    private val htmlRevisionGen = AtomicInteger(0)
    private val patchSeqGen = AtomicInteger(0)

    private val _state = MutableStateFlow(SpecialPopupState())
    val state: StateFlow<SpecialPopupState> = _state.asStateFlow()

    @Volatile
    private var visibleOnScreen: Boolean = false

    @Volatile
    internal var overlayPresenter: (Context) -> Boolean = { c ->
        SpecialPopupOverlay.showOrUpdate(c)
    }

    @Volatile
    internal var overlayDismisser: () -> Unit = {
        SpecialPopupOverlay.dismiss()
    }

    @Volatile
    internal var popupLauncher: (Context, Intent) -> Boolean = { c, i ->
        ActivityLauncherHelper.startActivitySafely(c, i)
    }

    @Volatile
    internal var followUpExecutor: (Context, String) -> Unit = { c, text ->
        com.jarvis.assistant.background.JarvisConversationService.sendTextMessage(c, text)
    }

    internal fun resetForTest() {
        overlayPresenter = { c -> SpecialPopupOverlay.showOrUpdate(c) }
        overlayDismisser = { SpecialPopupOverlay.dismiss() }
        popupLauncher = { c, i -> ActivityLauncherHelper.startActivitySafely(c, i) }
        followUpExecutor = { c, text ->
            com.jarvis.assistant.background.JarvisConversationService.sendTextMessage(c, text)
        }
        visibleOnScreen = false
        htmlRevisionGen.set(0)
        patchSeqGen.set(0)
        _state.value = SpecialPopupState()
    }

    fun setVisibleOnScreen(visible: Boolean) {
        visibleOnScreen = visible
    }

    fun isPopupActiveOrOpen(): Boolean = visibleOnScreen || _state.value.isOpen || SpecialPopupOverlay.isShowing()

    fun setUpdating(updating: Boolean, status: String = "") {
        _state.update { cur ->
            if (!cur.isOpen && !updating) cur
            else cur.copy(
                isUpdating = updating,
                updatingStatus = if (updating) status.ifBlank { "ARKITAK is updating UI..." } else ""
            )
        }
    }

    /**
     * Triggered from inside [SpecialPopupActivity] (native footer bar, follow-up chip, or `window.Arkitak.ask(...)`).
     */
    fun dispatchFollowUp(ctx: Context, promptText: String) {
        val clean = promptText.trim()
        if (clean.isBlank()) return
        setUpdating(true, "ARKITAK is preparing update...")
        try {
            followUpExecutor(ctx.applicationContext, clean)
        } catch (e: Exception) {
            setUpdating(false)
            Log.w(TAG, "Follow-up dispatch failed: ${e.message}")
        }
    }

    /**
     * Compact instruction appended ONLY to the LLM turn payload when the Special Popup is currently open,
     * ensuring follow-ups or UI modification requests update the live popup smoothly.
     */
    fun activePromptHint(): String? {
        val cur = _state.value
        if (!visibleOnScreen && !cur.isOpen) return null
        val featureList = if (cur.features.isEmpty()) "none" else cur.features.joinToString(", ")
        return "[ACTIVE SPECIAL POPUP ON SCREEN — id='${cur.designId}', title='${cur.title}', features=[$featureList]]: " +
            "The user is currently viewing your custom Special Popup. If their message asks for follow-up details, updated information, " +
            "new features, or a UI modification/redesign, update this popup cleanly via `special_popup(action='update' | 'append_feature', design_id='${cur.designId}', ...)` " +
            "(or `read_state` first if you need to inspect existing elements) and keep the chat text reply concise."
    }

    fun updateWidgetStateValue(ctx: Context, key: String, value: Any?) {
        val cleanKey = key.trim()
        if (cleanKey.isBlank()) return
        _state.update { cur ->
            val merged = JSONObject(cur.stateData.toString()).apply {
                when (value) {
                    null -> remove(cleanKey)
                    else -> put(cleanKey, value)
                }
            }
            val next = cur.copy(stateData = merged, updatedAtMs = System.currentTimeMillis())
            persistDesign(ctx, next)
            next
        }
    }

    fun closePopup() {
        visibleOnScreen = false
        _state.update { it.copy(isOpen = false, isUpdating = false, updatingStatus = "") }
        runCatching { overlayDismisser() }
    }

    /** Handles `special_popup` tool invocations from Live Voice, Typed Chat, or REST turns. */
    fun handleToolCommand(ctx: Context, args: JSONObject): JSONObject {
        val appCtx = ctx.applicationContext
        val action = args.optString("action", "create").trim().lowercase(Locale.ROOT)
        return when (action) {
            "close", "dismiss", "hide" -> {
                closePopup()
                JSONObject().apply {
                    put("success", true)
                    put("popupShown", false)
                    put("message", "Closed the Special Popup.")
                }
            }

            "read_state", "inspect", "get_design" -> {
                val requestedId = sanitizeId(args.optString("design_id", ""))
                val loaded = if (requestedId.isNotBlank() && !_state.value.designId.equals(requestedId, true)) {
                    loadDesign(appCtx, requestedId)
                } else {
                    _state.value
                }
                if (loaded == null || (loaded.designId.isBlank() && loaded.rawHtml.isBlank())) {
                    JSONObject().apply {
                        put("success", false)
                        put("isOpen", _state.value.isOpen)
                        put("message", "No active or saved Special Popup design found${if (requestedId.isNotBlank()) " for '$requestedId'" else ""}.")
                    }
                } else {
                    JSONObject().apply {
                        put("success", true)
                        put("isOpen", _state.value.isOpen && _state.value.designId == loaded.designId)
                        put("design_id", loaded.designId)
                        put("title", loaded.title)
                        put("subtitle", loaded.subtitle)
                        put("accent_color", loaded.accentColorHex)
                        put("features", JSONArray(loaded.features))
                        put("state_data", loaded.stateData)
                        put("follow_ups", JSONArray().apply { loaded.followUps.forEach { put(it.toJson()) } })
                        put("html_length", loaded.rawHtml.length)
                        put("html_snippet", loaded.rawHtml.take(12_000))
                        put("css_snippet", loaded.rawCss.take(4_000))
                        put("message", "Loaded design '${loaded.designId}' (${loaded.features.size} features).")
                    }
                }
            }

            "list_designs", "list" -> {
                val designs = listSavedDesigns(appCtx)
                JSONObject().apply {
                    put("success", true)
                    put("active_design_id", _state.value.designId)
                    put("isOpen", _state.value.isOpen)
                    put("count", designs.length())
                    put("designs", designs)
                    put("message", "Found ${designs.length()} saved Special Popup designs.")
                }
            }

            "open_saved" -> {
                val id = sanitizeId(args.optString("design_id", ""))
                val loaded = if (id.isBlank()) null else loadDesign(appCtx, id)
                if (loaded == null) {
                    JSONObject().apply {
                        put("success", false)
                        put("popupShown", false)
                        put("message", "Saved design '$id' not found.")
                    }
                } else {
                    val rev = htmlRevisionGen.incrementAndGet()
                    val opened = loaded.copy(
                        isOpen = true,
                        htmlRevision = rev,
                        incrementalPatch = null,
                        isUpdating = false,
                        updatingStatus = "",
                        updatedAtMs = System.currentTimeMillis()
                    )
                    _state.value = opened
                    val launched = launchPopupActivity(appCtx)
                    JSONObject().apply {
                        put("success", launched)
                        put("popupShown", launched)
                        put("design_id", opened.designId)
                        put("title", opened.title)
                        put("features", JSONArray(opened.features))
                        put("message", if (launched) "Reopened Special Popup '${opened.title}'." else "Failed to launch Special Popup.")
                    }
                }
            }

            "delete_design" -> {
                val id = sanitizeId(args.optString("design_id", ""))
                val deleted = if (id.isNotBlank()) designFile(appCtx, id).delete() else false
                if (deleted && _state.value.designId == id) {
                    closePopup()
                }
                JSONObject().apply {
                    put("success", deleted)
                    put("design_id", id)
                    put("message", if (deleted) "Deleted design '$id'." else "Design '$id' was not found.")
                }
            }

            "update", "modify", "evolve", "patch", "append_feature", "add_feature" -> {
                handleUpdateOrEvolve(appCtx, args, forceFeatureAppend = action == "append_feature" || action == "add_feature")
            }

            else -> {
                // "create", "open", "design", "show"
                handleCreateOrOpen(appCtx, args)
            }
        }
    }

    private fun handleCreateOrOpen(ctx: Context, args: JSONObject): JSONObject {
        val rawTitle = args.optString("title", "").trim().ifBlank { "ARKITAK Special Canvas" }.take(80)
        val rawSubtitle = args.optString("subtitle", "").trim().take(120)
        val requestedId = sanitizeId(args.optString("design_id", ""))
        val designId = requestedId.ifBlank {
            sanitizeId(rawTitle).ifBlank { "custom_${System.currentTimeMillis()}" }
        }
        val accent = normalizeHexColor(args.optString("accent_color", "#38BDF8"))
        val htmlBody = resolveHtmlInput(args, fallbackTitle = rawTitle, fallbackSubtitle = rawSubtitle, accentColor = accent)
        if (htmlBody.isBlank()) {
            return JSONObject().apply {
                put("success", false)
                put("popupShown", false)
                put("message", "Special Popup requires 'html' (or 'body_html' / 'sections') to render.")
            }
        }
        val css = args.optString("css", "").trim().take(MAX_CSS_CHARS)
        val script = args.optString("script", "").trim().take(MAX_SCRIPT_CHARS)
        val dataJson = parseDataJson(args.opt("data_json") ?: args.opt("data"))
        val followUps = parseFollowUps(args.optJSONArray("follow_ups"))
        val features = parseStringList(args.optJSONArray("features"))
        val saveDesign = args.optBoolean("save_design", true)

        val rev = htmlRevisionGen.incrementAndGet()
        val next = SpecialPopupState(
            isOpen = true,
            designId = designId,
            title = rawTitle,
            subtitle = rawSubtitle,
            accentColorHex = accent,
            rawHtml = htmlBody.take(MAX_HTML_CHARS),
            rawCss = css,
            rawScript = script,
            stateData = dataJson,
            followUps = followUps,
            features = features,
            htmlRevision = rev,
            incrementalPatch = null,
            isUpdating = false,
            updatingStatus = "",
            updatedAtMs = System.currentTimeMillis()
        )
        _state.value = next
        if (saveDesign) persistDesign(ctx, next)

        val launched = launchPopupActivity(ctx)
        return JSONObject().apply {
            put("success", launched)
            put("popupShown", launched)
            put("design_id", next.designId)
            put("title", next.title)
            put("features", JSONArray(next.features))
            put("followUpCount", next.followUps.size)
            put(
                "message",
                if (launched) {
                    "Opened custom Special Popup '${next.title}' (design_id='${next.designId}') on screen."
                } else {
                    "Failed to launch Special Popup on screen."
                }
            )
        }
    }

    private fun handleUpdateOrEvolve(
        ctx: Context,
        args: JSONObject,
        forceFeatureAppend: Boolean
    ): JSONObject {
        val requestedId = sanitizeId(args.optString("design_id", ""))
        val current = _state.value
        val base = when {
            requestedId.isNotBlank() && current.designId.equals(requestedId, true) -> current
            requestedId.isNotBlank() -> loadDesign(ctx, requestedId) ?: current
            current.designId.isNotBlank() -> current
            else -> null
        }

        if (base == null || (base.designId.isBlank() && base.rawHtml.isBlank())) {
            // Nothing prior exists -> seamlessly create a fresh popup instead of failing!
            return handleCreateOrOpen(ctx, args)
        }

        val targetId = requestedId.ifBlank { base.designId }
        val newTitle = args.optString("title", "").trim().ifBlank { base.title }.take(80)
        val newSubtitle = if (args.has("subtitle")) args.optString("subtitle", "").trim().take(120) else base.subtitle
        val newAccent = if (args.has("accent_color")) normalizeHexColor(args.optString("accent_color", base.accentColorHex)) else base.accentColorHex

        val explicitHtml = args.optString("html", args.optString("body_html", "")).trim()
        val appendHtmlRaw = args.optString("append_html", "").trim()
        val prependHtmlRaw = args.optString("prepend_html", "").trim()
        val featureHtml = if (forceFeatureAppend && appendHtmlRaw.isBlank()) explicitHtml else appendHtmlRaw
        val featureId = sanitizeId(args.optString("feature_id", ""))
        val removeFeatureId = sanitizeId(args.optString("remove_feature", ""))

        val newCss = if (args.has("css")) args.optString("css", "").trim().take(MAX_CSS_CHARS) else base.rawCss
        val appendCss = args.optString("append_css", "").trim()
        val combinedCss = if (appendCss.isNotBlank()) (newCss + "\n" + appendCss).trim().take(MAX_CSS_CHARS) else newCss

        val newScript = if (args.has("script")) args.optString("script", "").trim().take(MAX_SCRIPT_CHARS) else base.rawScript
        val appendScript = args.optString("append_script", "").trim()
        val combinedScript = if (appendScript.isNotBlank()) (newScript + "\n" + appendScript).trim().take(MAX_SCRIPT_CHARS) else newScript

        val incomingData = parseDataJson(args.opt("data_json") ?: args.opt("data"))
        val mergedData = mergeJsonObjects(base.stateData, incomingData)

        val slotsObj = parseDataJson(args.opt("update_slots") ?: args.opt("slots"))
        val followUps = if (args.has("follow_ups")) parseFollowUps(args.optJSONArray("follow_ups")) else base.followUps

        val updatedFeatures = LinkedHashSet(base.features)
        parseStringList(args.optJSONArray("features")).forEach { updatedFeatures.add(it) }
        if (featureId.isNotBlank() && featureHtml.isNotBlank()) {
            updatedFeatures.add(featureId)
        }
        if (removeFeatureId.isNotBlank()) {
            updatedFeatures.remove(removeFeatureId)
        }

        var workingHtml = base.rawHtml
        var requiresFullReload = false
        var incrementalPatch: PendingDomPatch? = null

        if (!forceFeatureAppend && explicitHtml.isNotBlank()) {
            workingHtml = explicitHtml.take(MAX_HTML_CHARS)
            requiresFullReload = true
        } else {
            if (args.has("sections") && featureHtml.isBlank() && prependHtmlRaw.isBlank()) {
                val structured = renderStructuredSections(
                    args = args,
                    title = newTitle,
                    subtitle = newSubtitle,
                    accent = newAccent
                )
                if (structured.isNotBlank()) {
                    workingHtml = structured
                    requiresFullReload = true
                }
            }

            if (removeFeatureId.isNotBlank()) {
                workingHtml = stripFeatureBlock(workingHtml, removeFeatureId)
                incrementalPatch = PendingDomPatch(
                    patchId = patchSeqGen.incrementAndGet(),
                    type = "remove_feature",
                    payloadJson = JSONObject().put("feature_id", removeFeatureId).toString()
                )
            }

            if (prependHtmlRaw.isNotBlank()) {
                val fid = featureId.ifBlank { "feature_${patchSeqGen.incrementAndGet()}" }
                updatedFeatures.add(fid)
                val wrapped = wrapFeatureSection(fid, prependHtmlRaw)
                workingHtml = injectIntoHtmlBody(stripFeatureBlock(workingHtml, fid), wrapped, prepend = true)
                if (args.has("css") || appendCss.isNotBlank() || args.has("script") || appendScript.isNotBlank()) {
                    requiresFullReload = true
                } else {
                    incrementalPatch = PendingDomPatch(
                        patchId = patchSeqGen.incrementAndGet(),
                        type = "prepend_feature",
                        payloadJson = JSONObject().put("feature_id", fid).put("html", wrapped).toString()
                    )
                }
            }

            if (featureHtml.isNotBlank()) {
                val fid = featureId.ifBlank { "feature_${patchSeqGen.incrementAndGet()}" }
                updatedFeatures.add(fid)
                val wrapped = wrapFeatureSection(fid, featureHtml)
                workingHtml = injectIntoHtmlBody(stripFeatureBlock(workingHtml, fid), wrapped, prepend = false)
                if (args.has("css") || appendCss.isNotBlank() || args.has("script") || appendScript.isNotBlank()) {
                    requiresFullReload = true
                } else {
                    incrementalPatch = PendingDomPatch(
                        patchId = patchSeqGen.incrementAndGet(),
                        type = "append_feature",
                        payloadJson = JSONObject().put("feature_id", fid).put("html", wrapped).toString()
                    )
                }
            }

            if (slotsObj.length() > 0) {
                workingHtml = applySlotsToSavedHtml(workingHtml, slotsObj)
                if (!requiresFullReload && incrementalPatch == null) {
                    incrementalPatch = PendingDomPatch(
                        patchId = patchSeqGen.incrementAndGet(),
                        type = "slots",
                        payloadJson = JSONObject()
                            .put("slots", slotsObj)
                            .put("data", mergedData)
                            .toString()
                    )
                }
            } else if (!requiresFullReload && incrementalPatch == null && incomingData.length() > 0) {
                incrementalPatch = PendingDomPatch(
                    patchId = patchSeqGen.incrementAndGet(),
                    type = "data",
                    payloadJson = mergedData.toString()
                )
            }

            if (args.has("css") || appendCss.isNotBlank() || args.has("script") || appendScript.isNotBlank() || args.has("accent_color")) {
                requiresFullReload = true
            }
        }

        val nextHtmlRev = if (requiresFullReload || base.htmlRevision == 0) {
            htmlRevisionGen.incrementAndGet()
        } else {
            base.htmlRevision
        }

        val launchIfClosed = args.optBoolean("launch_if_closed", true)
        val shouldBeOpen = visibleOnScreen || current.isOpen || launchIfClosed

        val next = base.copy(
            isOpen = shouldBeOpen,
            designId = targetId,
            title = newTitle,
            subtitle = newSubtitle,
            accentColorHex = newAccent,
            rawHtml = workingHtml.take(MAX_HTML_CHARS),
            rawCss = combinedCss,
            rawScript = combinedScript,
            stateData = mergedData,
            followUps = followUps,
            features = updatedFeatures.toList(),
            htmlRevision = nextHtmlRev,
            incrementalPatch = if (requiresFullReload) null else incrementalPatch,
            isUpdating = false,
            updatingStatus = "",
            updatedAtMs = System.currentTimeMillis()
        )
        _state.value = next
        if (args.optBoolean("save_design", true)) {
            persistDesign(ctx, next)
        }

        val launched = if (!visibleOnScreen && launchIfClosed) {
            launchPopupActivity(ctx)
        } else {
            visibleOnScreen || next.isOpen
        }

        return JSONObject().apply {
            put("success", true)
            put("popupShown", launched)
            put("design_id", next.designId)
            put("title", next.title)
            put("features", JSONArray(next.features))
            put("reloadedFullDom", requiresFullReload)
            put("message", "Updated Special Popup '${next.title}' (${next.features.size} features).")
        }
    }

    private fun launchPopupActivity(ctx: Context): Boolean {
        val canDrawOverlay = try {
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M ||
                android.provider.Settings.canDrawOverlays(ctx)
        } catch (_: Throwable) {
            false
        }
        if (canDrawOverlay) {
            val shownAsOverlay = try {
                overlayPresenter(ctx)
            } catch (e: Exception) {
                Log.w(TAG, "overlayPresenter failed: ${e.message}")
                false
            }
            if (shownAsOverlay) return true
        }
        val intent = SpecialPopupActivity.createIntent(ctx)
        return try {
            popupLauncher(ctx, intent)
        } catch (e: Exception) {
            Log.w(TAG, "popupLauncher failed: ${e.message}")
            false
        }
    }

    /**
     * Produces a self-contained, CSP-protected HTML5 document ready for [android.webkit.WebView],
     * injecting the two-way `window.Arkitak` bridge, `window.ARKITAK_STATE`, live DOM patcher,
     * and Cyber-Glass HUD defaults while giving ARKITAK's CSS/HTML complete creative freedom.
     */
    fun composeDocument(s: SpecialPopupState): String {
        val cspMeta = """<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: android.resource:; font-src 'self' data:;">"""
        val viewportMeta = """<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">"""
        val baseCss = """
            <style id="arkitak-base-style">
              :root {
                --ark-accent: ${s.accentColorHex};
                --ark-bg: #050C1B;
                --ark-card: rgba(14, 30, 62, 0.50);
                --ark-glass: rgba(18, 40, 82, 0.44);
                --ark-border: rgba(125, 211, 252, 0.24);
                --ark-text: #F1F7FF;
                --ark-muted: #93B5DC;
              }
              * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
              html, body {
                margin: 0; padding: 0;
                background: transparent;
                color: var(--ark-text);
                font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                line-height: 1.45;
                overflow-x: hidden;
              }
              body {
                padding: 14px 14px 20px 14px;
                background-image:
                  radial-gradient(circle at 12% 4%, rgba(56, 189, 248, 0.16), transparent 44%),
                  radial-gradient(circle at 92% 85%, rgba(129, 140, 248, 0.14), transparent 46%),
                  linear-gradient(rgba(125, 211, 252, 0.03) 1px, transparent 1px),
                  linear-gradient(90deg, rgba(125, 211, 252, 0.03) 1px, transparent 1px);
                background-size: auto, auto, 24px 24px, 24px 24px;
              }
              button, [role="button"], .ark-btn {
                cursor: pointer;
                min-height: 44px;
                font-family: inherit;
                transition: transform 0.14s ease, opacity 0.14s ease, box-shadow 0.18s ease;
              }
              button:active, [role="button"]:active, .ark-btn:active { transform: scale(0.97); opacity: 0.88; }
              .ark-card, .ark-glass, .ark-hero, .ark-tile {
                background: linear-gradient(145deg, rgba(18, 40, 80, 0.52), rgba(7, 16, 36, 0.68));
                backdrop-filter: blur(18px);
                -webkit-backdrop-filter: blur(18px);
                border: 1px solid var(--ark-border);
                box-shadow: 0 10px 28px rgba(0, 0, 0, 0.34), inset 0 1px 0 rgba(255, 255, 255, 0.14);
                border-radius: 18px;
                padding: 14px;
                margin-bottom: 12px;
                position: relative;
                overflow: hidden;
              }
              .ark-grid {
                display: grid;
                grid-template-columns: repeat(2, minmax(0, 1fr));
                gap: 10px;
                margin-bottom: 12px;
              }
              .ark-grid > .ark-card, .ark-grid > .ark-tile { margin-bottom: 0; }
              .ark-kpi {
                font-size: 30px;
                font-weight: 800;
                letter-spacing: -0.02em;
                background: linear-gradient(120deg, #FFFFFF 15%, var(--ark-accent) 95%);
                -webkit-background-clip: text;
                -webkit-text-fill-color: transparent;
              }
              .ark-label {
                font-size: 10.5px;
                text-transform: uppercase;
                letter-spacing: 0.12em;
                color: var(--ark-muted);
                font-weight: 700;
              }
              .ark-chip, .ark-badge {
                display: inline-flex; align-items: center; gap: 6px;
                padding: 6px 12px; border-radius: 999px;
                background: rgba(56, 189, 248, 0.14);
                border: 1px solid rgba(125, 211, 252, 0.36);
                box-shadow: 0 0 14px rgba(56, 189, 248, 0.14);
                color: var(--ark-text); font-size: 12px; font-weight: 600;
              }
              .ark-btn {
                display: inline-flex; align-items: center; justify-content: center; gap: 6px;
                padding: 10px 14px; border-radius: 14px;
                background: linear-gradient(135deg, rgba(56, 189, 248, 0.24), rgba(99, 102, 241, 0.22));
                border: 1px solid rgba(125, 211, 252, 0.42);
                color: #F8FAFC; font-weight: 700; font-size: 12.5px;
              }
              @keyframes arkPulse { 0%, 100% { opacity: 0.72; } 50% { opacity: 1; } }
              @keyframes arkFloat { 0%, 100% { transform: translateY(0px); } 50% { transform: translateY(-3px); } }
              .ark-pulse { animation: arkPulse 2.6s ease-in-out infinite; }
              .ark-float { animation: arkFloat 3.4s ease-in-out infinite; }
            </style>
        """.trimIndent()
        val customCssBlock = if (s.rawCss.isNotBlank()) "<style id=\"arkitak-custom-style\">\n${s.rawCss}\n</style>" else ""
        val escapedState = s.stateData.toString()
            .replace("</script", "<\\/script", ignoreCase = true)
        val bridgeScript = """
            <script id="arkitak-bridge-runtime">
              window.ARKITAK_DESIGN_ID = ${JSONObject.quote(s.designId)};
              window.ARKITAK_STATE = $escapedState;
              window.Arkitak = {
                ask: function(prompt) {
                  try { if (window.ArkitakNative && prompt) window.ArkitakNative.ask(String(prompt)); } catch (e) {}
                },
                sendData: function(eventName, payload) {
                  try {
                    var str = (typeof payload === 'string') ? payload : JSON.stringify(payload || {});
                    if (window.ArkitakNative) window.ArkitakNative.sendData(String(eventName || 'event'), str);
                  } catch (e) {}
                },
                setState: function(key, value) {
                  try {
                    window.ARKITAK_STATE[key] = value;
                    if (window.ArkitakNative) window.ArkitakNative.setState(String(key), JSON.stringify(value));
                  } catch (e) {}
                },
                getState: function() { return window.ARKITAK_STATE || {}; },
                toast: function(msg) {
                  try { if (window.ArkitakNative && msg) window.ArkitakNative.toast(String(msg)); } catch (e) {}
                },
                close: function() {
                  try { if (window.ArkitakNative) window.ArkitakNative.close(); } catch (e) {}
                }
              };
              window.__arkitakApplySlots = function(payload) {
                try {
                  if (payload && payload.data) {
                    Object.keys(payload.data).forEach(function(k) { window.ARKITAK_STATE[k] = payload.data[k]; });
                  }
                  var slots = (payload && payload.slots) ? payload.slots : {};
                  Object.keys(slots).forEach(function(id) {
                    var val = String(slots[id]);
                    var byId = document.getElementById(id);
                    if (byId) byId.innerHTML = val;
                    document.querySelectorAll('[data-slot="' + id.replace(/"/g, '\\"') + '"]').forEach(function(el) {
                      el.innerHTML = val;
                    });
                  });
                  if (typeof window.onArkitakUpdate === 'function') {
                    window.onArkitakUpdate(window.ARKITAK_STATE, slots);
                  }
                } catch (e) {}
              };
              window.__arkitakInjectFeature = function(featureId, htmlChunk, prepend) {
                try {
                  var old = document.querySelector('[data-ark-feature="' + featureId.replace(/"/g, '\\"') + '"]');
                  if (old && old.parentNode) old.parentNode.removeChild(old);
                  var host = document.getElementById('arkitak-root') || document.body;
                  var tpl = document.createElement('div');
                  tpl.innerHTML = htmlChunk;
                  var node = tpl.firstElementChild || tpl;
                  if (prepend && host.firstChild) host.insertBefore(node, host.firstChild);
                  else host.appendChild(node);
                } catch (e) {}
              };
              window.__arkitakRemoveFeature = function(featureId) {
                try {
                  var old = document.querySelector('[data-ark-feature="' + featureId.replace(/"/g, '\\"') + '"]');
                  if (old && old.parentNode) old.parentNode.removeChild(old);
                } catch (e) {}
              };
              window.__arkitakSetData = function(newData) {
                try {
                  window.ARKITAK_STATE = Object.assign({}, window.ARKITAK_STATE || {}, newData || {});
                  if (typeof window.onArkitakUpdate === 'function') {
                    window.onArkitakUpdate(window.ARKITAK_STATE, {});
                  }
                } catch (e) {}
              };
            </script>
        """.trimIndent()
        val customScriptBlock = if (s.rawScript.isNotBlank()) {
            "<script id=\"arkitak-custom-script\">\n${s.rawScript}\n</script>"
        } else ""

        val html = s.rawHtml.trim()
        val looksLikeFullDoc = html.contains("<html", ignoreCase = true) || html.contains("<!doctype", ignoreCase = true)
        return if (looksLikeFullDoc) {
            var doc = html
            val headInjection = "$viewportMeta\n$cspMeta\n$baseCss\n$customCssBlock\n$bridgeScript"
            doc = Regex("(?i)</head>").find(doc)?.let { m ->
                doc.replaceRange(m.range, "$headInjection\n</head>")
            } ?: Regex("(?i)<body[^>]*>").find(doc)?.let { m ->
                doc.replaceRange(m.range, "<head>$headInjection</head>\n${m.value}")
            } ?: "<head>$headInjection</head>\n$doc"
            if (customScriptBlock.isNotBlank()) {
                doc = Regex("(?i)</body>").find(doc)?.let { m ->
                    doc.replaceRange(m.range, "$customScriptBlock\n</body>")
                } ?: "$doc\n$customScriptBlock"
            }
            doc
        } else {
            """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              $viewportMeta
              $cspMeta
              $baseCss
              $customCssBlock
              $bridgeScript
            </head>
            <body>
              <div id="arkitak-root">
                $html
              </div>
              $customScriptBlock
            </body>
            </html>
            """.trimIndent()
        }
    }

    private fun resolveHtmlInput(
        args: JSONObject,
        fallbackTitle: String,
        fallbackSubtitle: String,
        accentColor: String
    ): String {
        val raw = args.optString("html", args.optString("body_html", "")).trim()
        if (raw.isNotBlank()) return raw
        return renderStructuredSections(args, fallbackTitle, fallbackSubtitle, accentColor)
    }

    private fun renderStructuredSections(
        args: JSONObject,
        title: String,
        subtitle: String,
        accent: String
    ): String {
        val summary = args.optString("summary", "").trim()
        val metrics = args.optJSONArray("metrics")
        val sections = args.optJSONArray("sections")
        if (summary.isBlank() && (metrics == null || metrics.length() == 0) && (sections == null || sections.length() == 0)) {
            return ""
        }
        return buildString {
            append("<div class=\"ark-card\" style=\"border-color:${escapeHtml(accent)}55\">")
            append("<div style=\"font-size:18px;font-weight:700;margin-bottom:4px\">${escapeHtml(title)}</div>")
            if (subtitle.isNotBlank()) {
                append("<div style=\"font-size:12px;color:#94B3D8;margin-bottom:8px\">${escapeHtml(subtitle)}</div>")
            }
            if (summary.isNotBlank()) {
                append("<div style=\"font-size:14px;color:#E2E8F0\">${escapeHtml(summary)}</div>")
            }
            append("</div>")

            if (metrics != null && metrics.length() > 0) {
                append("<div style=\"display:grid;grid-template-columns:repeat(auto-fit,minmax(120px,1fr));gap:8px;margin-bottom:12px\">")
                for (i in 0 until metrics.length()) {
                    val m = metrics.optJSONObject(i) ?: continue
                    val label = m.optString("label", "").trim()
                    val value = m.optString("value", "").trim()
                    val note = m.optString("note", "").trim()
                    append("<div class=\"ark-card\" style=\"margin-bottom:0;padding:10px\">")
                    append("<div style=\"font-size:11px;color:#94B3D8\">${escapeHtml(label)}</div>")
                    append("<div style=\"font-size:18px;font-weight:700;color:${escapeHtml(accent)}\">${escapeHtml(value)}</div>")
                    if (note.isNotBlank()) append("<div style=\"font-size:11px;color:#CBD5E1\">${escapeHtml(note)}</div>")
                    append("</div>")
                }
                append("</div>")
            }

            if (sections != null && sections.length() > 0) {
                for (i in 0 until sections.length()) {
                    val sec = sections.optJSONObject(i) ?: continue
                    val secId = sanitizeId(sec.optString("id", "sec_$i")).ifBlank { "sec_$i" }
                    val secTitle = sec.optString("title", "").trim()
                    val secBody = sec.optString("body", sec.optString("html", "")).trim()
                    append("<section data-ark-feature=\"$secId\" class=\"ark-card\">")
                    if (secTitle.isNotBlank()) {
                        append("<div style=\"font-size:13px;font-weight:700;color:${escapeHtml(accent)};margin-bottom:6px\">${escapeHtml(secTitle)}</div>")
                    }
                    append("<div style=\"font-size:13px;color:#E2E8F0\">$secBody</div>")
                    append("</section>")
                }
            }
        }
    }

    private fun wrapFeatureSection(featureId: String, rawFeatureHtml: String): String {
        return if (rawFeatureHtml.contains("data-ark-feature=", ignoreCase = true)) {
            rawFeatureHtml
        } else {
            "<section data-ark-feature=\"$featureId\">$rawFeatureHtml</section>"
        }
    }

    private fun stripFeatureBlock(html: String, featureId: String): String {
        val pattern = Regex("(?is)<section[^>]*data-ark-feature=[\"']${Regex.escape(featureId)}[\"'][^>]*>.*?</section>")
        return pattern.replace(html, "").trim()
    }

    private fun injectIntoHtmlBody(html: String, chunk: String, prepend: Boolean): String {
        return if (prepend) {
            val rootIdx = html.indexOf("<div id=\"arkitak-root\">", ignoreCase = true)
            if (rootIdx >= 0) {
                val end = rootIdx + "<div id=\"arkitak-root\">".length
                html.substring(0, end) + "\n" + chunk + html.substring(end)
            } else {
                Regex("(?i)<body[^>]*>").find(html)?.let { m ->
                    html.replaceRange(m.range, "${m.value}\n$chunk")
                } ?: "$chunk\n$html"
            }
        } else {
            Regex("(?i)</body>").find(html)?.let { m ->
                html.replaceRange(m.range, "\n$chunk\n</body>")
            } ?: "$html\n$chunk"
        }
    }

    private fun applySlotsToSavedHtml(html: String, slots: JSONObject): String {
        var out = html
        val keys = slots.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val newVal = slots.optString(id, "")
            val idPattern = Regex("(?is)(<([a-zA-Z0-9]+)\\b[^>]*\\bid=[\"']${Regex.escape(id)}[\"'][^>]*>)(.*?)(</\\2>)")
            idPattern.find(out)?.let { m ->
                out = out.replaceRange(m.range, "${m.groupValues[1]}$newVal${m.groupValues[4]}")
            }
        }
        return out
    }

    private fun parseDataJson(raw: Any?): JSONObject {
        return when (raw) {
            is JSONObject -> JSONObject(raw.toString())
            is String -> if (raw.isBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
    }

    private fun mergeJsonObjects(base: JSONObject, patch: JSONObject): JSONObject {
        val out = JSONObject(base.toString())
        val keys = patch.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out.put(k, patch.get(k))
        }
        return out
    }

    private fun parseFollowUps(arr: JSONArray?): List<SpecialPopupFollowUp> {
        if (arr == null) return emptyList()
        val list = ArrayList<SpecialPopupFollowUp>()
        for (i in 0 until arr.length()) {
            when (val item = arr.opt(i)) {
                is JSONObject -> SpecialPopupFollowUp.fromJson(item)?.let { list.add(it) }
                is String -> item.trim().takeIf { it.isNotBlank() }?.let {
                    list.add(SpecialPopupFollowUp(it.take(44), it))
                }
            }
            if (list.size >= 8) break
        }
        return list
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    private fun sanitizeId(raw: String): String =
        raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_\\-]+"), "_")
            .trim('_')
            .take(48)

    private fun normalizeHexColor(raw: String): String {
        val clean = raw.trim()
        return if (Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$").matches(clean)) clean else "#38BDF8"
    }

    private fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun designDir(ctx: Context): File =
        File(ctx.applicationContext.filesDir, DESIGNS_DIR).apply { if (!exists()) mkdirs() }

    private fun designFile(ctx: Context, designId: String): File =
        File(designDir(ctx), "${sanitizeId(designId).ifBlank { "default" }}.json")

    private fun persistDesign(ctx: Context, s: SpecialPopupState) {
        if (s.designId.isBlank()) return
        try {
            val json = JSONObject().apply {
                put("designId", s.designId)
                put("title", s.title)
                put("subtitle", s.subtitle)
                put("accentColorHex", s.accentColorHex)
                put("rawHtml", s.rawHtml)
                put("rawCss", s.rawCss)
                put("rawScript", s.rawScript)
                put("stateData", s.stateData)
                put("followUps", JSONArray().apply { s.followUps.forEach { put(it.toJson()) } })
                put("features", JSONArray(s.features))
                put("updatedAtMs", s.updatedAtMs)
            }
            designFile(ctx, s.designId).writeText(json.toString())
        } catch (t: Throwable) {
            Swallow.log(TAG, t)
        }
    }

    internal fun loadDesign(ctx: Context, designId: String): SpecialPopupState? {
        return try {
            val file = designFile(ctx, designId)
            if (!file.exists()) return null
            val obj = JSONObject(file.readText())
            SpecialPopupState(
                isOpen = false,
                designId = obj.optString("designId", designId),
                title = obj.optString("title", "ARKITAK Canvas"),
                subtitle = obj.optString("subtitle", ""),
                accentColorHex = normalizeHexColor(obj.optString("accentColorHex", "#38BDF8")),
                rawHtml = obj.optString("rawHtml", ""),
                rawCss = obj.optString("rawCss", ""),
                rawScript = obj.optString("rawScript", ""),
                stateData = obj.optJSONObject("stateData") ?: JSONObject(),
                followUps = parseFollowUps(obj.optJSONArray("followUps")),
                features = parseStringList(obj.optJSONArray("features")),
                updatedAtMs = obj.optLong("updatedAtMs", 0L)
            )
        } catch (t: Throwable) {
            Swallow.log(TAG, t)
            null
        }
    }

    private fun listSavedDesigns(ctx: Context): JSONArray {
        val arr = JSONArray()
        val files = designDir(ctx).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        for (f in files) {
            if (!f.name.endsWith(".json")) continue
            try {
                val obj = JSONObject(f.readText())
                arr.put(JSONObject().apply {
                    put("design_id", obj.optString("designId", f.nameWithoutExtension))
                    put("title", obj.optString("title", ""))
                    put("subtitle", obj.optString("subtitle", ""))
                    put("features", obj.optJSONArray("features") ?: JSONArray())
                    put("updatedAtMs", obj.optLong("updatedAtMs", f.lastModified()))
                })
            } catch (_: Exception) {
            }
        }
        return arr
    }
}
