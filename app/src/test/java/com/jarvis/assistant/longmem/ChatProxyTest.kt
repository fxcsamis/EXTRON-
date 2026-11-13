package com.jarvis.assistant.longmem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatProxyTest {
    @Test fun firstNameMatchesFullSender() = assertTrue(ChatProxy.nameMatches("Monjul Ahmed Roni", "monjul"))
    @Test fun differentPersonDoesNotMatch() = assertFalse(ChatProxy.nameMatches("Rima", "Monjul"))
    @Test fun banglaNameMatchesLatinSender() = assertTrue(ChatProxy.nameMatches("APU", "অপু"))
    @Test fun spellingOpuMatchesApu() = assertTrue(ChatProxy.nameMatches("APU", "Opu"))
    @Test fun emptyNamesNeverMatch() {
        assertFalse(ChatProxy.nameMatches("", "Meta"))
        assertFalse(ChatProxy.nameMatches("Meta", ""))
    }
    @Test fun splitContactsTrimsAndDedupes() =
        assertEquals(listOf("Meta", "Monjul Ahmed", "Rima"), ChatProxy.splitContacts("Meta, Monjul Ahmed ; Rima,  meta"))
}
