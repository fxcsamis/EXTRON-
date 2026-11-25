package com.jarvis.assistant.automation.skills

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Verbs mapping 1:1 onto [com.jarvis.assistant.vision.VisualTaskOrchestrator] and
 * app-launch primitives so saved procedural skills reuse ARKITAK's exact UI action model.
 */
enum class SkillActionVerb {
    OPEN_APP,
    CLICK,
    TYPE,
    SCROLL,
    KEY;

    companion object {
        fun fromString(raw: String): SkillActionVerb? = when (raw.trim().uppercase(Locale.ROOT)) {
            "OPEN_APP" -> OPEN_APP
            "CLICK", "CLICK_UI_ELEMENT" -> CLICK
            "TYPE", "TYPE_TEXT" -> TYPE
            "SCROLL", "SCROLL_SCREEN" -> SCROLL
            "KEY", "PRESS_KEY" -> KEY
            else -> null
        }
    }
}

/**
 * Reusable UI action primitive matching [com.jarvis.assistant.vision.VisualTaskOrchestrator]
 * (`handleClick`, `handleType`, `handleScroll`, `handleKey`) and `open_app`.
 */
data class SkillAction(
    val verb: SkillActionVerb,
    val appName: String = "",
    val appNumber: Int? = null,
    val targetName: String = "",
    val elementId: Int? = null,
    val viewId: String = "",
    val description: String? = null,
    val isToggle: Boolean = false,
    val x: Int? = null,
    val y: Int? = null,
    val text: String = "",
    val submit: Boolean = false,
    val direction: String = "down",
    val distance: String = "small",
    val key: String = "back",
    val expectedPackage: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("verb", verb.name)
        if (appName.isNotBlank()) put("app_name", appName)
        if (appNumber != null) put("app_number", appNumber)
        if (targetName.isNotBlank()) put("target_name", targetName)
        if (elementId != null) put("element_id", elementId)
        if (viewId.isNotBlank()) put("view_id", viewId)
        if (!description.isNullOrBlank()) put("description", description)
        if (isToggle) put("is_toggle", true)
        if (x != null) put("x", x)
        if (y != null) put("y", y)
        if (text.isNotBlank()) put("text", text)
        if (submit) put("submit", true)
        if (verb == SkillActionVerb.SCROLL) {
            put("direction", direction)
            put("distance", distance)
        }
        if (verb == SkillActionVerb.KEY) {
            put("key", key)
        }
        if (expectedPackage.isNotBlank()) put("expected_package", expectedPackage)
    }

    fun toToolNameAndArgs(): Pair<String, JSONObject> = when (verb) {
        SkillActionVerb.OPEN_APP -> "open_app" to JSONObject().apply {
            put("app_name", appName)
            if (appNumber != null) put("app_number", appNumber)
        }
        SkillActionVerb.CLICK -> "click_ui_element" to JSONObject().apply {
            put("target_name", targetName)
            if (elementId != null) put("element_id", elementId)
            if (!description.isNullOrBlank()) put("description", description)
            if (isToggle) put("is_toggle", true)
            if (x != null) put("x", x)
            if (y != null) put("y", y)
        }
        SkillActionVerb.TYPE -> "type_text" to JSONObject().apply {
            put("text", text)
            if (targetName.isNotBlank()) put("target_input_name", targetName)
            put("submit", submit)
            if (x != null) put("x", x)
            if (y != null) put("y", y)
        }
        SkillActionVerb.SCROLL -> "scroll_screen" to JSONObject().apply {
            put("direction", direction)
            put("distance", distance)
        }
        SkillActionVerb.KEY -> "press_key" to JSONObject().apply {
            put("key", key)
        }
    }

    companion object {
        fun fromToolCall(name: String, args: JSONObject, foregroundPackage: String = ""): SkillAction? {
            return when (name.trim().lowercase(Locale.ROOT)) {
                "open_app" -> {
                    val app = args.optString("app_name", "").trim()
                    if (app.isBlank()) return null
                    SkillAction(
                        verb = SkillActionVerb.OPEN_APP,
                        appName = app,
                        appNumber = if (args.has("app_number")) args.optInt("app_number") else null,
                        expectedPackage = foregroundPackage.trim()
                    )
                }
                "click_ui_element" -> {
                    val target = args.optString("target_name", "").trim()
                    val x = if (args.has("x")) args.optInt("x") else null
                    val y = if (args.has("y")) args.optInt("y") else null
                    if (target.isBlank() && (x == null || y == null)) return null
                    SkillAction(
                        verb = SkillActionVerb.CLICK,
                        targetName = target,
                        elementId = if (args.has("element_id")) args.optInt("element_id") else null,
                        viewId = args.optString("view_id", "").trim(),
                        description = args.optString("description", "").takeIf { it.isNotBlank() },
                        isToggle = args.optBoolean("is_toggle", false),
                        x = x,
                        y = y,
                        expectedPackage = foregroundPackage.trim()
                    )
                }
                "type_text" -> {
                    val text = args.optString("text", "")
                    if (text.isBlank()) return null
                    SkillAction(
                        verb = SkillActionVerb.TYPE,
                        targetName = args.optString("target_input_name", "").trim(),
                        text = text,
                        submit = args.optBoolean("submit", false),
                        x = if (args.has("x")) args.optInt("x") else null,
                        y = if (args.has("y")) args.optInt("y") else null,
                        expectedPackage = foregroundPackage.trim()
                    )
                }
                "scroll_screen" -> SkillAction(
                    verb = SkillActionVerb.SCROLL,
                    direction = args.optString("direction", "down").ifBlank { "down" },
                    distance = args.optString("distance", "small").ifBlank { "small" },
                    expectedPackage = foregroundPackage.trim()
                )
                "press_key" -> SkillAction(
                    verb = SkillActionVerb.KEY,
                    key = args.optString("key", "back").ifBlank { "back" },
                    expectedPackage = foregroundPackage.trim()
                )
                else -> null
            }
        }

        fun fromJson(obj: JSONObject): SkillAction? {
            val verb = SkillActionVerb.fromString(obj.optString("verb", "")) ?: return null
            return SkillAction(
                verb = verb,
                appName = obj.optString("app_name", ""),
                appNumber = if (obj.has("app_number")) obj.optInt("app_number") else null,
                targetName = obj.optString("target_name", ""),
                elementId = if (obj.has("element_id")) obj.optInt("element_id") else null,
                viewId = obj.optString("view_id", ""),
                description = obj.optString("description", "").takeIf { it.isNotBlank() },
                isToggle = obj.optBoolean("is_toggle", false),
                x = if (obj.has("x")) obj.optInt("x") else null,
                y = if (obj.has("y")) obj.optInt("y") else null,
                text = obj.optString("text", ""),
                submit = obj.optBoolean("submit", false),
                direction = obj.optString("direction", "down"),
                distance = obj.optString("distance", "small"),
                key = obj.optString("key", "back"),
                expectedPackage = obj.optString("expected_package", "")
            )
        }
    }
}

/**
 * Learned procedural UI automation skill persisted across sessions.
 * Confidence follows Laplace smoothing `(successCount + 1) / (successCount + failureCount + 2)`.
 */
data class AutomationSkill(
    val id: String = UUID.randomUUID().toString(),
    val targetPackage: String,
    val goalDescription: String,
    val normalizedGoal: String = SkillMatcher.normalizeGoalText(goalDescription),
    val actions: List<SkillAction>,
    val successCount: Int = 1,
    val failureCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val confidence: Float = computeConfidence(1, 0),
    val stale: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
    val lastUsedAtMs: Long = createdAtMs
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("target_package", targetPackage)
        put("goal_description", goalDescription)
        put("normalized_goal", normalizedGoal)
        put("actions", JSONArray().apply { actions.forEach { put(it.toJson()) } })
        put("success_count", successCount)
        put("failure_count", failureCount)
        put("consecutive_failures", consecutiveFailures)
        put("confidence", confidence.toDouble())
        put("stale", stale)
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
        put("last_used_at_ms", lastUsedAtMs)
    }

    companion object {
        const val MIN_NON_TRIVIAL_STEPS = 2
        const val DEFAULT_MATCH_THRESHOLD = 0.55f
        const val MIN_ACTIVE_CONFIDENCE = 0.35f
        const val STALE_CONFIDENCE_THRESHOLD = 0.45f
        const val CONSECUTIVE_FAILURE_STALE_LIMIT = 2

        fun computeConfidence(successCount: Int, failureCount: Int): Float {
            val s = successCount.coerceAtLeast(0).toFloat()
            val f = failureCount.coerceAtLeast(0).toFloat()
            return ((s + 1f) / (s + f + 2f)).coerceIn(0f, 1f)
        }

        fun fromJson(obj: JSONObject): AutomationSkill? {
            val goal = obj.optString("goal_description", "").trim()
            if (goal.isBlank()) return null
            val arr = obj.optJSONArray("actions") ?: return null
            val parsedActions = buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    SkillAction.fromJson(item)?.let { add(it) }
                }
            }
            if (parsedActions.isEmpty()) return null
            val successes = obj.optInt("success_count", 1).coerceAtLeast(0)
            val failures = obj.optInt("failure_count", 0).coerceAtLeast(0)
            return AutomationSkill(
                id = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                targetPackage = obj.optString("target_package", "").trim().lowercase(Locale.ROOT),
                goalDescription = goal,
                normalizedGoal = obj.optString("normalized_goal", "").ifBlank {
                    SkillMatcher.normalizeGoalText(goal)
                },
                actions = parsedActions,
                successCount = successes,
                failureCount = failures,
                consecutiveFailures = obj.optInt("consecutive_failures", 0).coerceAtLeast(0),
                confidence = if (obj.has("confidence")) {
                    obj.optDouble("confidence", computeConfidence(successes, failures).toDouble()).toFloat()
                } else {
                    computeConfidence(successes, failures)
                },
                stale = obj.optBoolean("stale", false),
                createdAtMs = obj.optLong("created_at_ms", System.currentTimeMillis()),
                updatedAtMs = obj.optLong("updated_at_ms", System.currentTimeMillis()),
                lastUsedAtMs = obj.optLong("last_used_at_ms", System.currentTimeMillis())
            )
        }
    }
}
