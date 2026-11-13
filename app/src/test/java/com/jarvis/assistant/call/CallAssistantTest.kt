package com.jarvis.assistant.call

import com.jarvis.assistant.audio.VoiceVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAssistantTest {
    private val none = CallAssistant.CallAuth(false, 0)

    @Test fun oneOwnerVoiceIsNotEnoughFromAnUnknownNumber() {
        val a = CallAssistant.updateCallAuth(none, VoiceVerdict.OWNER, numberIsOwner = false)
        assertFalse(a.authenticated)
        assertEquals(1, a.hits)
    }

    @Test fun twoOwnerVoicesProveTheOwner() {
        val a = CallAssistant.updateCallAuth(CallAssistant.updateCallAuth(none, VoiceVerdict.OWNER, false), VoiceVerdict.OWNER, false)
        assertTrue(a.authenticated)
    }

    @Test fun ownNumberNeedsOnlyOneMatchingVoice() =
        assertTrue(CallAssistant.updateCallAuth(none, VoiceVerdict.OWNER, numberIsOwner = true).authenticated)

    @Test fun anotherVoiceRemovesTheProofAtOnce() {
        val proven = CallAssistant.CallAuth(true, 3)
        assertEquals(CallAssistant.CallAuth(false, 0), CallAssistant.updateCallAuth(proven, VoiceVerdict.UNKNOWN, true))
    }

    @Test fun borderlineOrShortAudioChangesNothing() {
        val proven = CallAssistant.CallAuth(true, 2)
        assertEquals(proven, CallAssistant.updateCallAuth(proven, VoiceVerdict.UNSURE, false))
        assertEquals(proven, CallAssistant.updateCallAuth(proven, null, false))
        assertEquals(none, CallAssistant.updateCallAuth(none, null, false))
    }

    @Test fun strangerCanNeverBecomeOwnerThroughBorderlineAudio() =
        assertFalse(CallAssistant.updateCallAuth(none, VoiceVerdict.UNSURE, numberIsOwner = true).authenticated)

    @Test fun replyJsonIsParsed() {
        val p = CallAssistant.parseReply("```json\n{\"heard\":\"hi\",\"reply\":\"Hello\",\"lang\":\"BN\",\"caller_name\":\"Rina\",\"want_owner\":true,\"end\":false,\"note\":\"call back\"}\n```")
        assertNotNull(p)
        assertEquals("bn", p!!.lang)
        assertTrue(p.wantOwner)
        assertEquals("Rina", p.callerName)
    }

    @Test fun emptyReplyOrGarbageIsRejected() {
        assertNull(CallAssistant.parseReply("{\"heard\":\"x\",\"reply\":\"\"}"))
        assertNull(CallAssistant.parseReply("not json"))
    }

    @Test fun receptionistPromptForbidsPhoneControlAndCarriesTheBriefing() {
        val p = CallAssistant.receptionistPrompt("Sami", "He is in a meeting until 5 pm.", "English")
        assertTrue(p.contains("NOT Sami"))
        assertTrue(p.contains("flashlight"))
        assertTrue(p.contains("He is in a meeting until 5 pm."))
    }

    @Test fun endPhrasesAreRecognised() {
        assertTrue(CallAssistant.isEndPhrase("please hang up now"))
        assertFalse(CallAssistant.isEndPhrase("open youtube"))
    }

    @Test fun greetingsAreNotCommands() {
        assertTrue(CallAssistant.isGreetingOnly("Hello"))
        assertTrue(CallAssistant.isGreetingOnly("হ্যালো"))
        assertFalse(CallAssistant.isGreetingOnly("hello can you turn on the flashlight"))
    }

    @Test fun sameNumberIgnoresFormatting() {
        assertTrue(CallSettings.sameNumber("+8801712345678", "01712-345678"))
        assertFalse(CallSettings.sameNumber("01712345678", "01812345678"))
    }

    @Test fun numberListKeepsSpacesInsideNumbers() =
        assertEquals(2, CallSettings.splitNumbers("+880 1712 345678, 01811-223344").size)

    @Test fun wavHeaderIsCorrect() {
        val pcm = ByteArray(1000)
        val wav = CallAudio.pcmToWav(pcm)
        assertEquals(1044, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals(1000, (wav[40].toInt() and 0xFF) or ((wav[41].toInt() and 0xFF) shl 8))
    }
}
