package com.jarvis.assistant.automation.browser

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Browser
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.automation.agent.ScreenSignatureCalculator
import com.jarvis.assistant.automation.skills.SkillReplayRunner
import com.jarvis.assistant.util.ActivityLauncherHelper
import com.jarvis.assistant.vision.UiElementInfo
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Reimplementation of Hermes browser automation (`browse_and_extract`) built on ARKITAK's
 * existing Accessibility + VisualTaskOrchestrator + Skill replay pipeline targeting Chrome
 * (with resolved system browser fallback).
 *
 * Architectural note: Direct Chrome DevTools Protocol (`browser_session_cdp.py`) is NOT
 * feasible on stock non-rooted Android without a desktop USB-debugging bridge, so `cdpSupported`
 * is explicitly reported as `false` and never faked.
 */
object BrowserAutomationEngine {

    const val CHROME_PACKAGE = "com.android.chrome"

    data class BrowserTargetResolution(
        val packageName: String?,
        val isChrome: Boolean
    )

    data class BrowserExtractionSnapshot(
        val foregroundPackage: String,
        val pageTitle: String,
        val urlBarText: String,
        val extractedLines: List<String>,
        val interactiveLabels: List<String>,
        val editableFields: List<String>,
        val skippedOmniboxNodes: Int
    ) {
        fun formattedSummary(maxChars: Int = 2_400): String = buildString {
            if (pageTitle.isNotBlank()) appendLine("Page: $pageTitle")
            if (urlBarText.isNotBlank()) appendLine("Address Bar: $urlBarText")
            if (extractedLines.isNotEmpty()) {
                appendLine("Extracted Content:")
                extractedLines.take(30).forEach { appendLine("- $it") }
            }
            if (interactiveLabels.isNotEmpty()) {
                appendLine("Interactive Controls: ${interactiveLabels.take(15).joinToString(" | ")}")
            }
            if (editableFields.isNotEmpty()) {
                appendLine("Form Fields: ${editableFields.take(10).joinToString(" | ")}")
            }
        }.trim().take(maxChars)
    }

    data class BrowseResult(
        val success: Boolean,
        val normalizedUrl: String,
        val browserPackage: String?,
        val launched: Boolean,
        val cdpSupported: Boolean = false,
        val accessibilityAvailable: Boolean,
        val skillMatched: Boolean,
        val skillSummary: String? = null,
        val snapshot: BrowserExtractionSnapshot? = null,
        val message: String
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("success", success)
            put("url", normalizedUrl)
            put("browser_package", browserPackage ?: "")
            put("launched", launched)
            put("cdp_supported", cdpSupported)
            put("accessibility_available", accessibilityAvailable)
            put("skill_matched", skillMatched)
            if (!skillSummary.isNullOrBlank()) put("skill_summary", skillSummary)
            if (snapshot != null) {
                put("foreground_package", snapshot.foregroundPackage)
                put("page_title", snapshot.pageTitle)
                put("address_bar", snapshot.urlBarText)
                put("extracted_text", JSONArray(snapshot.extractedLines))
                put("interactive_controls", JSONArray(snapshot.interactiveLabels))
                put("form_fields", JSONArray(snapshot.editableFields))
                put("current_screen_elements", snapshot.formattedSummary())
            }
            put("message", message)
        }
    }

    fun resolveBrowserTarget(context: Context, normalizedUrl: String = "https://example.com"): BrowserTargetResolution {
        val pm = context.packageManager
        val chromeInstalled = try {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(CHROME_PACKAGE, 0)
            pm.getLaunchIntentForPackage(CHROME_PACKAGE) != null ||
                pm.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).setPackage(CHROME_PACKAGE), 0) != null
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
        if (chromeInstalled) {
            return BrowserTargetResolution(packageName = CHROME_PACKAGE, isChrome = true)
        }

        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl))
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(viewIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(viewIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val pkg = resolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != "android" }
        return BrowserTargetResolution(
            packageName = pkg,
            isChrome = pkg == CHROME_PACKAGE
        )
    }

    fun buildBrowserLaunchIntent(
        context: Context,
        normalizedUrl: String,
        targetPackage: String?
    ): Intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
        if (!targetPackage.isNullOrBlank()) {
            setPackage(targetPackage)
        }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        putExtra(Browser.EXTRA_APPLICATION_ID, context.packageName)
        putExtra("com.android.browser.application_id", context.packageName)
    }

    /**
     * Separates Chrome/browser omnibox & system chrome nodes from actual page content using
     * [VisualTaskOrchestrator.isUrlBarElement] and view-id filtering.
     */
    fun extractAccessibleBrowserContent(
        elements: List<UiElementInfo>,
        orchestrator: VisualTaskOrchestrator = VisualTaskOrchestrator.getInstance(),
        foregroundPackage: String = ""
    ): BrowserExtractionSnapshot {
        var urlBarText = ""
        var skippedOmnibox = 0
        val extractedLines = LinkedHashSet<String>()
        val interactiveLabels = LinkedHashSet<String>()
        val editableFields = LinkedHashSet<String>()

        val toolbarHints = setOf(
            "home", "tabs", "switch or close tabs", "more options",
            "share", "bookmark this page", "close", "menu", "customize"
        )

        for (el in elements) {
            val label = el.primaryLabel.trim()
            if (orchestrator.isUrlBarElement(el)) {
                skippedOmnibox++
                if (urlBarText.isBlank() && label.isNotBlank()) {
                    urlBarText = label
                }
                continue
            }
            if (label.isBlank()) continue

            val vid = el.viewId.substringAfterLast('/').lowercase(Locale.ROOT)
            val isBrowserChromeNode = vid in setOf(
                "tab_switcher_button", "menu_button", "home_button",
                "toolbar", "toolbar_buttons", "progress", "incognito_badge"
            ) || (label.lowercase(Locale.ROOT) in toolbarHints && !el.className.contains("WebView", ignoreCase = true))

            if (isBrowserChromeNode) {
                skippedOmnibox++
                continue
            }

            if (el.isEditable || el.className.contains("EditText", ignoreCase = true)) {
                editableFields += label
            } else if (el.isClickable) {
                interactiveLabels += label
                extractedLines += label
            } else {
                extractedLines += label
            }
        }

        val pageTitle = extractedLines.firstOrNull().orEmpty()
        return BrowserExtractionSnapshot(
            foregroundPackage = foregroundPackage,
            pageTitle = pageTitle,
            urlBarText = urlBarText,
            extractedLines = extractedLines.toList(),
            interactiveLabels = interactiveLabels.toList(),
            editableFields = editableFields.toList(),
            skippedOmniboxNodes = skippedOmnibox
        )
    }

    suspend fun browseAndExtract(
        context: Context,
        rawUrl: String,
        goal: String = "",
        orchestrator: VisualTaskOrchestrator = VisualTaskOrchestrator.getInstance(),
        launcher: suspend (Intent) -> Boolean = { intent -> ActivityLauncherHelper.startActivitySafely(context, intent) },
        accessibilityRootProvider: () -> AccessibilityNodeInfo? = { JarvisAccessibilityService.instance?.getActiveRootNode() },
        uiWaiter: suspend (String?) -> Pair<AccessibilityNodeInfo?, List<UiElementInfo>> = { expectedPkg ->
            val wait = orchestrator.waitForUiState(expectedPackage = expectedPkg, timeoutMs = 8_000L)
            val root = wait.root ?: JarvisAccessibilityService.instance?.getActiveRootNode()
            val elements = wait.elements.ifEmpty { orchestrator.groundingEngine.scanScreen(root) }
            root to elements
        }
    ): BrowseResult {
        val validation = BrowserUrlValidator.validateAndSanitize(rawUrl)
        if (validation is BrowserUrlValidator.UrlValidationResult.Invalid) {
            return BrowseResult(
                success = false,
                normalizedUrl = rawUrl.trim(),
                browserPackage = null,
                launched = false,
                cdpSupported = false,
                accessibilityAvailable = JarvisAccessibilityService.instance != null,
                skillMatched = false,
                message = "Invalid URL rejected: ${validation.reason}"
            )
        }

        val valid = validation as BrowserUrlValidator.UrlValidationResult.Valid
        val resolution = resolveBrowserTarget(context, valid.normalizedUrl)
        if (resolution.packageName == null) {
            return BrowseResult(
                success = false,
                normalizedUrl = valid.normalizedUrl,
                browserPackage = null,
                launched = false,
                cdpSupported = false,
                accessibilityAvailable = JarvisAccessibilityService.instance != null,
                skillMatched = false,
                message = "No web browser is installed on this device to open ${valid.normalizedUrl}."
            )
        }

        AgentTaskEngine.begin(
            goal.ifBlank { "Browse ${valid.normalizedUrl}" },
            "browse-and-extract"
        )

        val intent = buildBrowserLaunchIntent(context, valid.normalizedUrl, resolution.packageName)
        val launched = launcher(intent)
        if (!launched) {
            AgentTaskEngine.failCurrentStep("Failed to launch browser ${resolution.packageName}.", blocked = true)
            return BrowseResult(
                success = false,
                normalizedUrl = valid.normalizedUrl,
                browserPackage = resolution.packageName,
                launched = false,
                cdpSupported = false,
                accessibilityAvailable = JarvisAccessibilityService.instance != null,
                skillMatched = false,
                message = "Could not open ${valid.normalizedUrl} in ${resolution.packageName}."
            )
        }

        delay(400L)

        // Reuse Step 2 Skill System if a matching site workflow is already saved.
        val skillGoal = listOf(valid.host, goal.trim()).filter { it.isNotBlank() }.joinToString(" ")
        val skillOutcome = runCatching {
            orchestrator.tryExecuteMatchingSkill(
                goal = skillGoal,
                targetPackage = resolution.packageName
            )
        }.getOrDefault(SkillReplayRunner.ReplayOutcome.NoMatchingSkill)

        val skillMatched = skillOutcome is SkillReplayRunner.ReplayOutcome.ReplayedSuccessfully
        val skillSummary = when (skillOutcome) {
            is SkillReplayRunner.ReplayOutcome.ReplayedSuccessfully ->
                "Replayed saved site skill '${skillOutcome.skill.goalDescription}' (${skillOutcome.executedSteps} steps)."
            is SkillReplayRunner.ReplayOutcome.FallbackRequired ->
                "Saved skill '${skillOutcome.skill.goalDescription}' needed fallback: ${skillOutcome.reason}"
            SkillReplayRunner.ReplayOutcome.NoMatchingSkill -> null
        }

        val initialRoot = accessibilityRootProvider()
        if (initialRoot == null && JarvisAccessibilityService.instance == null) {
            return BrowseResult(
                success = true,
                normalizedUrl = valid.normalizedUrl,
                browserPackage = resolution.packageName,
                launched = true,
                cdpSupported = false,
                accessibilityAvailable = false,
                skillMatched = skillMatched,
                skillSummary = skillSummary,
                snapshot = null,
                message = "Opened ${valid.normalizedUrl} in ${resolution.packageName}, but ARKITAK Accessibility Service is off so live page content cannot be inspected or filled yet (direct Chrome DevTools Protocol is unavailable on stock Android without USB debugging)."
            )
        }

        val expectedPkgToken = if (resolution.isChrome) "chrome" else resolution.packageName
        val (settledRoot, elements) = uiWaiter(expectedPkgToken)
        val effectiveRoot = settledRoot ?: accessibilityRootProvider()
        val effectiveElements = if (elements.isNotEmpty()) elements else orchestrator.groundingEngine.scanScreen(effectiveRoot)
        val fgPkg = effectiveRoot?.packageName?.toString().orEmpty().ifBlank { resolution.packageName }

        AgentTaskEngine.observe(
            ScreenSignatureCalculator.computeSignature(effectiveRoot),
            fgPkg,
            orchestrator.groundingEngine.formatElementsSummary(effectiveElements, effectiveRoot)
        )

        val snapshot = extractAccessibleBrowserContent(effectiveElements, orchestrator, fgPkg)
        val hasContent = snapshot.extractedLines.isNotEmpty() || snapshot.editableFields.isNotEmpty()
        if (hasContent) {
            AgentTaskEngine.finish(
                AgentTaskEngine.State.COMPLETED,
                "Extracted ${snapshot.extractedLines.size} item(s) from ${valid.host}"
            )
        }

        val msg = buildString {
            append("Opened ${valid.normalizedUrl} in $fgPkg via Accessibility automation (direct CDP is unavailable on stock non-rooted Android). ")
            if (!skillSummary.isNullOrBlank()) append(skillSummary).append(" ")
            if (hasContent) {
                append("Extracted ${snapshot.extractedLines.size} text/link node(s) and ${snapshot.editableFields.size} form field(s).")
            } else {
                append("The browser is open, but no page text nodes are exposed yet; wait a moment or call look_at_screen.")
            }
        }.trim()

        return BrowseResult(
            success = true,
            normalizedUrl = valid.normalizedUrl,
            browserPackage = resolution.packageName,
            launched = true,
            cdpSupported = false,
            accessibilityAvailable = true,
            skillMatched = skillMatched,
            skillSummary = skillSummary,
            snapshot = snapshot,
            message = msg
        )
    }
}
