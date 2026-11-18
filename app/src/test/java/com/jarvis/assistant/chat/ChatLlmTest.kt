package com.jarvis.assistant.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ChatLlmTest {
    @Test fun modelRoleBecomesAssistant() = assertEquals("assistant", ChatLlm.openAiRole("model"))
    @Test fun userRoleStaysUser() = assertEquals("user", ChatLlm.openAiRole("user"))
    @Test fun retryDelayIsReadFromMessage() = assertEquals(12_500L, ChatLlm.retryDelayMs("Please retry in 12.5s."))
    @Test fun retryDelayIsReadFromJson() = assertEquals(30_000L, ChatLlm.retryDelayMs("\"retryDelay\": \"30s\""))
    @Test fun noDelayMeansZero() = assertEquals(0L, ChatLlm.retryDelayMs("quota exceeded"))
    @Test fun keyTypesAreDescribed() {
        assert(ChatLlm.previewKey("").contains("no Main LLM fallback"))
        assert(ChatLlm.previewKey("AIzaSyXXXX").contains("Gemini"))
        assert(ChatLlm.previewKey("gsk_abc").contains("Groq"))
        assert(ChatLlm.previewKey("sk-or-v1-abc").contains("OpenRouter"))
    }

    @Test fun parseGeminiTelegramReturnsPlainChatWithoutDelegation() {
        val raw = """
            {"candidates":[{"content":{"parts":[{"text":"Good morning, King! How can I help today?"}]}}]}
        """.trimIndent()
        val out = ChatLlm.parseGeminiTelegram(raw)
        assertNotNull(out)
        assertEquals("Good morning, King! How can I help today?", out?.text)
        assertNull(out?.delegatedTask)
    }

    @Test fun parseGeminiTelegramExtractsDelegateToolCall() {
        val raw = """
            {"candidates":[{"content":{"parts":[
              {"thought":true,"text":"I should delegate this"},
              {"functionCall":{"name":"delegate_to_arkitak","args":{"task_description":"Open WhatsApp and check unread messages"}}}
            ]}}]}
        """.trimIndent()
        val out = ChatLlm.parseGeminiTelegram(raw)
        assertNotNull(out)
        assertEquals("Open WhatsApp and check unread messages", out?.delegatedTask)
    }

    @Test fun parseOpenAiTelegramExtractsDelegateToolCall() {
        val raw = """
            {"choices":[{"message":{"content":null,"tool_calls":[
              {"id":"call_1","type":"function","function":{"name":"delegate_to_arkitak","arguments":"{\"task_description\":\"Turn on the phone flashlight\"}"}}
            ]}}]}
        """.trimIndent()
        val out = ChatLlm.parseOpenAiTelegram(raw)
        assertNotNull(out)
        assertEquals("Turn on the phone flashlight", out?.delegatedTask)
    }

    @Test fun parseOpenAiTelegramExtractsFallbackTag() {
        val raw = """
            {"choices":[{"message":{"content":"[DELEGATE_TO_ARKITAK: Read last 3 SMS messages]"}}]}
        """.trimIndent()
        val out = ChatLlm.parseOpenAiTelegram(raw)
        assertNotNull(out)
        assertEquals("Read last 3 SMS messages", out?.delegatedTask)
    }

    @Test fun delegateDeclarationsDefineRequiredTaskDescription() {
        val gemini = ChatLlm.delegateToArkitakGeminiDeclaration()
        assertEquals("delegate_to_arkitak", gemini.getString("name"))
        assertEquals("task_description", gemini.getJSONObject("parameters").getJSONArray("required").getString(0))

        val openai = ChatLlm.delegateToArkitakOpenAiTool()
        assertEquals("function", openai.getString("type"))
        assertEquals("delegate_to_arkitak", openai.getJSONObject("function").getString("name"))
    }
}
