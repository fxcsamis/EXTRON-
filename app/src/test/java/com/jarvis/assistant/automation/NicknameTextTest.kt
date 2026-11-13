package com.jarvis.assistant.automation.nickname

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NicknameTextTest {
    @Test fun commandWordsAreRemoved() = assertEquals(listOf("barsat"), NicknameText.tokens("Amar Barsat gan ta chalao"))
    @Test fun banglaCommandWordsAreRemoved() = assertEquals(1, NicknameText.tokens("Barsat গানটি চালাও").size)
    @Test fun spellingVariantsMatch() = assertTrue(NicknameText.sameWord("barsat", "barsaat"))
    @Test fun skeletonIgnoresVowels() = assertEquals(NicknameText.skeleton("barsat"), NicknameText.skeleton("barsaat"))
    @Test fun fileNameNoiseIsDropped() =
        assertEquals(listOf("barsaat", "banjaare"), NicknameText.fileTokens("Barsaat_-_Banjaare__Official_Video_(256k).mp3"))
    @Test fun nicknameScoreForVariant() = assertTrue(NicknameText.nickScore("barsat", "barsaat") >= 0.85)
    @Test fun differentWordsDoNotMatch() = assertTrue(NicknameText.nickScore("barsat", "tumhe") < 0.85)
}
