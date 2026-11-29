package com.jarvis.assistant.preferences

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.data.preferences.CommanderProfile
import com.jarvis.assistant.util.PromptGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommanderPersonalityTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences(CommanderProfile.PREF_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun defaultTitleIsCommander_andRespectsExplicitCustomization() {
        assertEquals("Commander", CommanderProfile.effectiveTitle(ctx, ""))
        assertEquals("Commander", CommanderProfile.effectiveTitle(ctx, "My King"))
        assertEquals("Shanto", CommanderProfile.effectiveTitle(ctx, "Shanto"))

        val adapted = CommanderProfile.applyCommanderInstruction(ctx, "Call me Chief")
        assertNotNull(adapted)
        assertEquals("title", adapted!!.changedField)
        assertEquals("Chief", adapted.newValue)
        assertEquals("Chief", CommanderProfile.effectiveTitle(ctx, "Shanto"))
    }

    @Test
    fun dynamicToneAdaptation_andStandingDirectivesPersistIntoPrompt() {
        val concise = CommanderProfile.applyCommanderInstruction(ctx, "Be concise from now on")
        assertNotNull(concise)
        assertEquals(CommanderProfile.TONE_CONCISE, CommanderProfile.snapshot(ctx).toneMode)

        val detail = CommanderProfile.applyCommanderInstruction(ctx, "Please explain in detail")
        assertNotNull(detail)
        assertEquals(CommanderProfile.TONE_DETAILED, CommanderProfile.snapshot(ctx).toneMode)

        val serious = CommanderProfile.applyCommanderInstruction(ctx, "Switch to serious mode, no jokes")
        assertNotNull(serious)
        assertEquals(CommanderProfile.TONE_SERIOUS, CommanderProfile.snapshot(ctx).toneMode)

        val directive = CommanderProfile.applyCommanderInstruction(ctx, "From now on verify numbers twice before replying")
        assertNotNull(directive)
        assertEquals("directive", directive!!.changedField)
        assertTrue(CommanderProfile.snapshot(ctx).customDirectives.any { it.contains("verify numbers twice") })

        CommanderProfile.recordTopicThread(ctx, "Compare battery modes", "Explained adaptive vs stamina modes.")

        val block = CommanderProfile.promptBlock(ctx)
        assertTrue(block.contains("Commander"))
        assertTrue(block.contains("SERIOUS"))
        assertTrue(block.contains("verify numbers twice"))
        assertTrue(block.contains("Compare battery modes"))
    }

    @Test
    fun promptGenerator_centersOnCommander_andPreservesTwoLlmSeparation() {
        CommanderProfile.setPreferredTitle(ctx, "Commander", explicit = true)
        CommanderProfile.setToneMode(ctx, CommanderProfile.TONE_CONCISE)

        val prompt = PromptGenerator.generateSystemPrompt(
            personality = "Balanced",
            userName = "My King",
            commanderSection = CommanderProfile.promptBlock(ctx, "My King")
        )

        assertTrue(prompt.contains("Commander"))
        assertTrue(prompt.contains("CONCISE"))
        assertFalse(
            "Prompt should no longer force repetitive 'My King' butler addressal",
            prompt.contains("ALWAYS address the user as 'My King'")
        )
        assertFalse(
            "Section 3 honorific rule should no longer hardcode butler persona 'My King'",
            prompt.contains("address the user as \"My King\"")
        )
        assertTrue(
            "Requirement 6 strict Two-LLM architecture block must remain intact",
            prompt.contains("TWO-LLM ARCHITECTURE")
        )
    }

    @Test
    fun defaultCompanionPrompt_usesWarmTumiAndFlexibleAddressing_withoutLockingCommander() {
        val block = CommanderProfile.promptBlock(ctx, "")
        assertTrue(block.contains("NEVER stick to a single fixed title"))
        assertTrue(block.contains("তুমি"))

        val prompt = PromptGenerator.generateSystemPrompt(
            personality = "Balanced",
            userName = "",
            commanderSection = block
        )
        assertFalse(
            "Default prompt should NOT hardcode formal 'Apni' in Bengali",
            prompt.contains("আপনার জন্য")
        )
        assertFalse(
            "Default prompt should NOT force 'for your Commander'",
            prompt.contains("for your Commander")
        )
        assertTrue(prompt.contains("তুমি"))
        assertTrue(prompt.contains("My King"))
        assertTrue(prompt.contains("Boss"))
    }

    @Test
    fun liveInstruction_switchesBetweenTumiAndApni_andClearsFixedTitle() {
        val tumiRes = CommanderProfile.applyCommanderInstruction(ctx, "তুমি করে বলো")
        assertNotNull(tumiRes)
        assertEquals(CommanderProfile.PRONOUN_TUMI, CommanderProfile.bengaliPronounMode(ctx))

        val apniRes = CommanderProfile.applyCommanderInstruction(ctx, "apni kore bolo")
        assertNotNull(apniRes)
        assertEquals(CommanderProfile.PRONOUN_APNI, CommanderProfile.bengaliPronounMode(ctx))
        assertTrue(CommanderProfile.promptBlock(ctx).contains("আপনি"))

        CommanderProfile.setPreferredTitle(ctx, "Commander", explicit = true)
        assertTrue(CommanderProfile.isExplicitTitle(ctx))
        val flexRes = CommanderProfile.applyCommanderInstruction(ctx, "don't call me commander")
        assertNotNull(flexRes)
        assertFalse(CommanderProfile.isExplicitTitle(ctx))
    }
}
