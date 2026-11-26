package com.jarvis.assistant.automation.browser

import android.graphics.Rect
import com.jarvis.assistant.vision.UiElementInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserUrlValidatorTest {

    @Test
    fun `accepts valid https and http urls and normalizes case and default ports`() {
        val res1 = BrowserUrlValidator.validateAndSanitize("HTTPS://GitHub.COM:443/NousResearch/hermes-agent")
        assertTrue(res1 is BrowserUrlValidator.UrlValidationResult.Valid)
        val v1 = res1 as BrowserUrlValidator.UrlValidationResult.Valid
        assertEquals("https://github.com/NousResearch/hermes-agent", v1.normalizedUrl)
        assertEquals("github.com", v1.host)
        assertEquals("site:github.com", v1.skillSiteKey)
        assertFalse(v1.isLoopback)

        val res2 = BrowserUrlValidator.validateAndSanitize("http://127.0.0.1:8080/arkitak_browser_test.html?v=1")
        assertTrue(res2 is BrowserUrlValidator.UrlValidationResult.Valid)
        val v2 = res2 as BrowserUrlValidator.UrlValidationResult.Valid
        assertEquals("http://127.0.0.1:8080/arkitak_browser_test.html?v=1", v2.normalizedUrl)
        assertTrue(v2.isLoopback)
        assertEquals(8080, v2.port)
    }

    @Test
    fun `normalizes bare domain to https and bare loopback to http`() {
        val domain = BrowserUrlValidator.validateAndSanitize("docs.python.org/3/library")
        assertTrue(domain is BrowserUrlValidator.UrlValidationResult.Valid)
        assertEquals(
            "https://docs.python.org/3/library",
            (domain as BrowserUrlValidator.UrlValidationResult.Valid).normalizedUrl
        )

        val local = BrowserUrlValidator.validateAndSanitize("localhost:8080/index.html")
        assertTrue(local is BrowserUrlValidator.UrlValidationResult.Valid)
        val validLocal = local as BrowserUrlValidator.UrlValidationResult.Valid
        assertEquals("http://localhost:8080/index.html", validLocal.normalizedUrl)
        assertTrue(validLocal.isLoopback)
    }

    @Test
    fun `rejects dangerous non-web schemes`() {
        val dangerous = listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://com.android.contacts/contacts",
            "intent://scan/#Intent;scheme=zxing;end",
            "data:text/html,<script>alert(1)</script>",
            "chrome://settings/passwords",
            "ftp://files.example.com/archive.zip",
            "ssh://root@10.0.0.1"
        )
        for (raw in dangerous) {
            val res = BrowserUrlValidator.validateAndSanitize(raw)
            assertTrue("Expected '$raw' to be rejected", res is BrowserUrlValidator.UrlValidationResult.Invalid)
        }
    }

    @Test
    fun `rejects embedded credentials control characters whitespace and malformed hosts`() {
        val badInputs = listOf(
            "",
            "   ",
            "https://user:secret@example.com/admin",
            "https://example.com/\nLocation: evil",
            "https://example.com/with space",
            "//protocol-relative.example.com",
            "https://999.168.1.1/test",
            "http://example.com:70000/badport",
            "notadomain"
        )
        for (raw in badInputs) {
            val res = BrowserUrlValidator.validateAndSanitize(raw)
            assertTrue("Expected '$raw' to be invalid", res is BrowserUrlValidator.UrlValidationResult.Invalid)
        }
    }

    @Test
    fun `extractAccessibleBrowserContent separates omnibox and chrome chrome from page content`() {
        val elements = listOf(
            UiElementInfo(
                id = 1,
                text = "127.0.0.1:8080/arkitak_browser_test.html",
                contentDescription = "",
                viewId = "com.android.chrome:id/url_bar",
                className = "android.widget.EditText",
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = true,
                isScrollable = false,
                bounds = Rect(0, 0, 800, 100)
            ),
            UiElementInfo(
                id = 2,
                text = "",
                contentDescription = "Switch or close tabs",
                viewId = "com.android.chrome:id/tab_switcher_button",
                className = "android.widget.ImageButton",
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = false,
                isScrollable = false,
                bounds = Rect(800, 0, 900, 100)
            ),
            UiElementInfo(
                id = 3,
                text = "ARKITAK Local Test Page",
                contentDescription = "",
                viewId = "",
                className = "android.widget.TextView",
                isClickable = false,
                isCheckable = false,
                isChecked = false,
                isEditable = false,
                isScrollable = false,
                bounds = Rect(0, 120, 900, 200)
            ),
            UiElementInfo(
                id = 4,
                text = "ARKITAK-BROWSER-EXTRACT-OK: Local verification page loaded.",
                contentDescription = "",
                viewId = "",
                className = "android.widget.TextView",
                isClickable = false,
                isCheckable = false,
                isChecked = false,
                isEditable = false,
                isScrollable = false,
                bounds = Rect(0, 210, 900, 300)
            ),
            UiElementInfo(
                id = 5,
                text = "Enter note",
                contentDescription = "Operator Note",
                viewId = "note",
                className = "android.widget.EditText",
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = true,
                isScrollable = false,
                bounds = Rect(0, 320, 900, 400)
            ),
            UiElementInfo(
                id = 6,
                text = "Save Note",
                contentDescription = "",
                viewId = "",
                className = "android.widget.Button",
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = false,
                isScrollable = false,
                bounds = Rect(0, 420, 400, 500)
            )
        )

        val snapshot = BrowserAutomationEngine.extractAccessibleBrowserContent(
            elements = elements,
            foregroundPackage = BrowserAutomationEngine.CHROME_PACKAGE
        )

        assertEquals(2, snapshot.skippedOmniboxNodes)
        assertEquals("127.0.0.1:8080/arkitak_browser_test.html", snapshot.urlBarText)
        assertEquals("ARKITAK Local Test Page", snapshot.pageTitle)
        assertTrue(snapshot.extractedLines.any { it.contains("ARKITAK-BROWSER-EXTRACT-OK") })
        assertFalse(snapshot.extractedLines.any { it.contains("Switch or close tabs") })
        assertTrue(snapshot.interactiveLabels.contains("Save Note"))
        assertTrue(snapshot.editableFields.contains("Enter note"))
    }
}
