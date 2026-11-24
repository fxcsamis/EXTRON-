package com.jarvis.assistant.automation.agent

import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import kotlinx.coroutines.delay

/**
 * Closed-loop action verification engine.
 * Never assumes an action succeeded just because a gesture or API call returned true.
 * Performs rigorous before/after state comparison.
 */
object ActionVerifier {
    private const val TAG = "ActionVerifier"

    /**
     * Verifies that typing actually inserted the expected text into the target input field.
     */
    suspend fun verifyTyping(
        service: JarvisAccessibilityService,
        targetRect: Rect?,
        expectedText: String,
        retries: Int = 2
    ): VerificationResult {
        val cleanExpected = expectedText.trim()
        if (cleanExpected.isEmpty()) {
            return VerificationResult(isVerified = true, reason = "Empty text to type")
        }

        for (attempt in 0..retries) {
            delay(80)
            val root = service.getActiveRootNode() ?: service.getAppRootNode()
            if (root == null) {
                if (attempt < retries) continue
                return VerificationResult(
                    isVerified = false,
                    reason = "No active root node found to verify typed text"
                )
            }

            // 1. Check editable node at target rect
            var targetNode: AccessibilityNodeInfo? = null
            if (targetRect != null && targetRect.width() > 0) {
                targetNode = service.findEditableAtRect(root, targetRect)
            }

            // A target rectangle must resolve back to that same visible editable field.
            // Falling back to an unrelated focused/first editable field could verify
            // text in the wrong input and falsely report success.
            if (targetNode == null && targetRect == null) {
                targetNode = (root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: service.findNodeWithInputFocus(root))
                    ?.takeIf { service.isNodeEditable(it) && !service.isUrlBarNode(it) }
                    ?: service.findFirstEditableNode(root)
            }

            if (targetNode != null && targetNode.isVisibleToUser && service.isNodeEditable(targetNode) && !service.isUrlBarNode(targetNode)) {
                val actualText = service.fieldText(targetNode)
                // Do not log entered text: it may contain searches, messages, or credentials.
                Log.d(TAG, "Verify typing: target length=${actualText.length}, expected length=${cleanExpected.length}")
                val normalize = { value: String ->
                    value.replace("\r\n", "\n").replace(Regex("\\s+"), " ").trim()
                }

                if (normalize(actualText) == normalize(cleanExpected)) {
                    return VerificationResult(
                        isVerified = true,
                        reason = "Text verified in target field",
                        stateChanged = true,
                        actualValue = null
                    )
                }
            }

            // Fallback readback for Jetpack Compose / custom inputs where text renders in a child Text node
            val fgPkg = root.packageName?.toString().orEmpty()
            if (service.lastTypeVerified && fgPkg.isNotBlank() && fgPkg != service.packageName &&
                service.verifyTextVisibleAnywhere(cleanExpected)
            ) {
                return VerificationResult(
                    isVerified = true,
                    reason = "Text verified visible in active app window",
                    stateChanged = true,
                    actualValue = null
                )
            }
        }

        return VerificationResult(
            isVerified = false,
            reason = "Text mismatch: the target input value did not match the requested text",
            stateChanged = false,
            isRetryable = true
        )
    }
}

