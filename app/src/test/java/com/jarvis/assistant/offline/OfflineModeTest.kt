package com.jarvis.assistant.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineModeTest {
    @Test fun lettersAndDigitsPasswordIsValid() = assertTrue(OfflineMode.isValidPassword("akt705645"))
    @Test fun upperCaseIsValidToo() = assertTrue(OfflineMode.isValidPassword("Akt705645"))
    @Test fun tooShortIsRejected() = assertFalse(OfflineMode.isValidPassword("ab12"))
    @Test fun spacesAndSymbolsAreRejected() {
        assertFalse(OfflineMode.isValidPassword("akt 705645"))
        assertFalse(OfflineMode.isValidPassword("akt-705645"))
    }
    @Test fun passwordIsCaseInsensitive() = assertEquals("akt705645", OfflineMode.canon(" Akt705645 "))
    @Test fun banglaDigitsBecomeAscii() = assertEquals("akt123456", OfflineMode.canon("akt১২৩৪৫৬"))
}
