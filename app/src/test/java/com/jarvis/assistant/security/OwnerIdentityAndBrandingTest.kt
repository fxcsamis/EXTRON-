package com.jarvis.assistant.security

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.offline.OfflineCommands
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.util.PromptGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OwnerIdentityAndBrandingTest {

    private fun assertCleanBranding(text: String, label: String) {
        val lower = text.lowercase()
        assertFalse("$label must not mention jarvis", lower.contains("jarvis"))
        assertFalse("$label must not mention tech gpt", lower.contains("tech gpt"))
        assertFalse("$label must not mention techgpt", lower.contains("techgpt"))
        assertFalse("$label must not mention tachgpt", lower.contains("tachgpt"))
        assertFalse("$label must not mention tamcl", lower.contains("tamcl"))
    }

    private fun assertContainsFullOwnerProfile(text: String, label: String) {
        assertTrue("$label must contain ARKITAK", text.contains("ARKITAK"))
        assertTrue("$label must contain SHANTO", text.contains("SHANTO"))
        assertTrue("$label must contain Md Shanto", text.contains("Md Shanto"))
        assertTrue("$label must contain Shanto", text.contains("Shanto"))
        assertTrue("$label must contain Sami", text.contains("Sami"))
        assertTrue("$label must contain 2 January 2009", text.contains("2 January 2009"))
        assertTrue("$label must contain Male", text.contains("Male"))
    }

    @Test
    fun developerInfoContainsPermanentOwnerProfileAndCleanBranding() {
        val about = DeveloperInfo.aboutText()
        assertContainsFullOwnerProfile(about, "DeveloperInfo.aboutText")
        assertCleanBranding(about, "DeveloperInfo.aboutText")
        assertCleanBranding(DeveloperInfo.CREDIT_LINE, "DeveloperInfo.CREDIT_LINE")

        val promptFull = DeveloperInfo.ownerIdentityPromptSection(includeSensitiveDob = true)
        assertContainsFullOwnerProfile(promptFull, "ownerIdentityPromptSection(true)")
        assertCleanBranding(promptFull, "ownerIdentityPromptSection(true)")

        val promptPublic = DeveloperInfo.ownerIdentityPromptSection(includeSensitiveDob = false)
        assertTrue(promptPublic.contains("Md Shanto"))
        assertTrue(promptPublic.contains("Sami"))
        assertTrue(promptPublic.contains("Male"))
        assertFalse("External-facing profile should omit DOB", promptPublic.contains("2 January 2009"))
    }

    @Test
    fun promptGeneratorEmbedsPermanentOwnerProfileWithoutLegacyBranding() {
        val prompt = PromptGenerator.generateSystemPrompt(
            personality = "ARKITAK",
            userName = "My King"
        )
        assertContainsFullOwnerProfile(prompt, "PromptGenerator.generateSystemPrompt")
        assertCleanBranding(prompt, "PromptGenerator.generateSystemPrompt")
    }

    @Test
    fun telegramChatPromptEmbedsPermanentOwnerProfileWithoutLegacyBranding() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val prompt = TelegramBridge.buildTelegramChatSystemPrompt(ctx)
        assertContainsFullOwnerProfile(prompt, "TelegramBridge.buildTelegramChatSystemPrompt")
        assertCleanBranding(prompt, "TelegramBridge.buildTelegramChatSystemPrompt")
        assertTrue(prompt.contains("Offline Mode: "))
    }

    @Test
    fun offlineCommandsReturnOwnerProfileForOwnerAndDeveloperQueries() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        for (query in listOf("owner", "developer", "shanto", "sami")) {
            val reply = OfflineCommands.handle(ctx, query)
            assertNotNull("Expected offline owner card for '$query'", reply)
            assertContainsFullOwnerProfile(reply!!, "OfflineCommands($query)")
            assertCleanBranding(reply, "OfflineCommands($query)")
        }
    }

    @Test
    fun commandParserRecognizesArkitakPrefixWithoutJarvis() {
        val parsedApp = CommandParser.parse("hey arkitak open calculator")
        assertEquals(JarvisCommand.OpenApp("calculator"), parsedApp.command)

        val parsedRemember = CommandParser.parse("hey arkitak remember Shanto is Sami")
        assertEquals(JarvisCommand.Remember("Shanto is Sami"), parsedRemember.command)

        val parsedSleep = CommandParser.parse("hey arkitak sleep arkitak")
        assertEquals(JarvisCommand.GoToBackground, parsedSleep.command)

        val legacyJarvisSleep = CommandParser.parse("sleep jarvis")
        assertFalse(legacyJarvisSleep.command == JarvisCommand.GoToBackground)
    }
}
