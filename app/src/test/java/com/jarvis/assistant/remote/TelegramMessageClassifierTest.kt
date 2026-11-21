package com.jarvis.assistant.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramMessageClassifierTest {

    @Test
    fun classifyTable_distinguishesPlainChatFromPhoneAgentTasks() {
        val cases = listOf(
            // Plain chat / greetings / acknowledgements / general questions -> CHAT
            "Hey" to MessageIntent.CHAT,
            "hi" to MessageIntent.CHAT,
            "hello arkitak!" to MessageIntent.CHAT,
            "how are you" to MessageIntent.CHAT,
            "thanks" to MessageIntent.CHAT,
            "thank you so much!" to MessageIntent.CHAT,
            "ok" to MessageIntent.CHAT,
            "lol" to MessageIntent.CHAT,
            "what's the weather" to MessageIntent.CHAT,
            "who invented the telephone?" to MessageIntent.CHAT,
            "how do I turn on dark mode in Android?" to MessageIntent.CHAT,
            "tell me a joke" to MessageIntent.CHAT,
            "kemon acho?" to MessageIntent.CHAT,
            "dhonnobad" to MessageIntent.CHAT,
            "do you play chess?" to MessageIntent.CHAT,
            // Real phone/device actions -> AGENT
            "play a song" to MessageIntent.AGENT,
            "send a message to X" to MessageIntent.AGENT,
            "turn on panic mode" to MessageIntent.AGENT,
            "turn on panic mode for 10 minutes" to MessageIntent.AGENT,
            "open YouTube" to MessageIntent.AGENT,
            "call Mom" to MessageIntent.AGENT,
            "turn off wifi" to MessageIntent.AGENT,
            "enable bluetooth" to MessageIntent.AGENT,
            "disable hotspot" to MessageIntent.AGENT,
            "set an alarm for 7 am" to MessageIntent.AGENT,
            "search for biryani on youtube" to MessageIntent.AGENT,
            "take a photo" to MessageIntent.AGENT,
            "read my unread notifications" to MessageIntent.AGENT,
            "youtube kholo" to MessageIntent.AGENT,
            "can you send a message to Mom saying I arrived" to MessageIntent.AGENT,
            "phone locked koro" to MessageIntent.AGENT,
            "phone lock koro" to MessageIntent.AGENT,
            "screen locked koro" to MessageIntent.AGENT,
            "Amer abbu ka call koro" to MessageIntent.AGENT,
            "abbu ke call dao" to MessageIntent.AGENT,
            "call lagao abbu ke" to MessageIntent.AGENT,
            "ফোন লক করো" to MessageIntent.AGENT
        )

        for ((message, expected) in cases) {
            assertEquals(
                "Misclassified message: '$message'",
                expected,
                TelegramMessageClassifier.classify(message)
            )
        }
    }
}
