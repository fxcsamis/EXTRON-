package com.jarvis.assistant.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramRouterTest {

    @Test
    fun duplicateUpdateIsAlwaysIgnored() {
        for (state in VoiceAppState.entries) {
            for (allowed in listOf(true, false)) {
                for (needsAgent in listOf(true, false)) {
                    for (a11y in listOf(true, false)) {
                        assertEquals(
                            TelegramRouteAction.IGNORE_DUPLICATE,
                            TelegramRouter.routeTelegramRequest(
                                state = state,
                                senderAllowed = allowed,
                                needsAgent = needsAgent,
                                accessibilityEnabled = a11y,
                                isDuplicateUpdate = true
                            )
                        )
                    }
                }
            }
        }
    }

    @Test
    fun unallowedSenderNeverTriggersAgentOrChat() {
        for (state in VoiceAppState.entries) {
            for (needsAgent in listOf(true, false)) {
                for (a11y in listOf(true, false)) {
                    assertEquals(
                        TelegramRouteAction.REJECT_UNALLOWED,
                        TelegramRouter.routeTelegramRequest(
                            state = state,
                            senderAllowed = false,
                            needsAgent = needsAgent,
                            accessibilityEnabled = a11y
                        )
                    )
                }
            }
        }
    }

    @Test
    fun nonAgentChatAlwaysStaysInChatLlm() {
        for (state in VoiceAppState.entries) {
            for (a11y in listOf(true, false)) {
                assertEquals(
                    TelegramRouteAction.ANSWER_CHAT,
                    TelegramRouter.routeTelegramRequest(
                        state = state,
                        senderAllowed = true,
                        needsAgent = false,
                        accessibilityEnabled = a11y
                    )
                )
            }
        }
    }

    @Test
    fun sleepWithAccessibilityRunsSilentAgent() {
        assertEquals(
            TelegramRouteAction.RUN_SILENT_AGENT,
            TelegramRouter.routeTelegramRequest(
                state = VoiceAppState.SLEEP,
                senderAllowed = true,
                needsAgent = true,
                accessibilityEnabled = true
            )
        )
    }

    @Test
    fun sleepWithoutAccessibilityAsksPermissionFirst() {
        assertEquals(
            TelegramRouteAction.REQUEST_ACCESSIBILITY,
            TelegramRouter.routeTelegramRequest(
                state = VoiceAppState.SLEEP,
                senderAllowed = true,
                needsAgent = true,
                accessibilityEnabled = false
            )
        )
    }

    @Test
    fun voiceActiveQueuesForSpokenOwnerConfirmation() {
        assertEquals(
            TelegramRouteAction.QUEUE_VOICE_CONFIRMATION,
            TelegramRouter.routeTelegramRequest(
                state = VoiceAppState.VOICE_ACTIVE,
                senderAllowed = true,
                needsAgent = true,
                accessibilityEnabled = true
            )
        )
        assertEquals(
            TelegramRouteAction.QUEUE_VOICE_CONFIRMATION,
            TelegramRouter.routeTelegramRequest(
                state = VoiceAppState.VOICE_ACTIVE,
                senderAllowed = true,
                needsAgent = true,
                accessibilityEnabled = false
            )
        )
    }

    @Test
    fun silentTaskBusyQueuesNextAgentRequest() {
        assertEquals(
            TelegramRouteAction.QUEUE_WHILE_SILENT_BUSY,
            TelegramRouter.routeTelegramRequest(
                state = VoiceAppState.SILENT_TASK,
                senderAllowed = true,
                needsAgent = true,
                accessibilityEnabled = true
            )
        )
    }

    @Test
    fun voiceAppStateResolutionMatchesServiceFlags() {
        assertEquals(VoiceAppState.SILENT_TASK, TelegramRouter.resolveVoiceAppState(isSessionOn = true, isStandby = false, isSilentTaskRunning = true))
        assertEquals(VoiceAppState.VOICE_ACTIVE, TelegramRouter.resolveVoiceAppState(isSessionOn = true, isStandby = false, isSilentTaskRunning = false))
        assertEquals(VoiceAppState.SLEEP, TelegramRouter.resolveVoiceAppState(isSessionOn = false, isStandby = true, isSilentTaskRunning = false))
        assertEquals(VoiceAppState.SLEEP, TelegramRouter.resolveVoiceAppState(isSessionOn = false, isStandby = false, isSilentTaskRunning = false))
    }

    @Test
    fun pendingQueueEnforcesFifoAndSixtySecondExpiry() {
        val queue = PendingTelegramQueue(ttlMs = 60_000L, maxSize = 2)
        val t0 = 1_000_000L
        val r1 = PendingTelegramRequest("1", "100", "open youtube", "open youtube", t0)
        val r2 = PendingTelegramRequest("2", "100", "send message", "send message", t0 + 10_000L)
        val r3 = PendingTelegramRequest("3", "100", "overflow", "overflow", t0 + 15_000L)

        assertEquals(PendingTelegramQueue.EnqueueResult.QUEUED, queue.enqueue(r1, t0))
        assertEquals(PendingTelegramQueue.EnqueueResult.QUEUED, queue.enqueue(r2, t0 + 10_000L))
        assertEquals(PendingTelegramQueue.EnqueueResult.FULL, queue.enqueue(r3, t0 + 15_000L))
        assertEquals(2, queue.size())

        // At 59,999ms, r1 is still valid
        assertTrue(queue.popExpired(t0 + 59_999L).isEmpty())
        assertEquals("1", queue.peekHead(t0 + 59_999L)?.id)

        // At exactly 60,000ms, r1 expires while r2 remains active
        val expired = queue.popExpired(t0 + 60_000L)
        assertEquals(listOf("1"), expired.map { it.id })
        assertEquals(1, queue.size())
        assertEquals("2", queue.consumeHead(t0 + 60_000L)?.id)
        assertEquals(0, queue.size())
    }

    @Test
    fun pendingQueueRejectsAlreadyExpiredRequest() {
        val queue = PendingTelegramQueue(ttlMs = 60_000L, maxSize = 5)
        val old = PendingTelegramRequest("old", "100", "stale", "stale", timestamp = 1_000L)
        assertEquals(PendingTelegramQueue.EnqueueResult.EXPIRED, queue.enqueue(old, nowMs = 61_000L))
        assertEquals(0, queue.size())
    }

    @Test
    fun updateIdDeduperEvictsOldestWhenBounded() {
        val deduper = UpdateIdDeduper(maxEntries = 3)
        assertFalse(deduper.markAndCheckDuplicate(10L))
        assertTrue(deduper.markAndCheckDuplicate(10L))
        assertFalse(deduper.markAndCheckDuplicate(11L))
        assertFalse(deduper.markAndCheckDuplicate(12L))
        assertFalse(deduper.markAndCheckDuplicate(13L)) // evicts 10L
        assertFalse(deduper.contains(10L))
        assertTrue(deduper.contains(13L))
    }

    @Test
    fun sensitiveToolPolicyCoversRequiredToolsAndDecisions() {
        val sensitive = listOf(
            "send_sms", "read_sms", "read_call_log", "add_contact",
            "call_control", "file_manager", "permission_center",
            "unlock_phone", "unlock_screen", "vault_read", "vault_write"
        )
        for (tool in sensitive) {
            assertTrue("Expected sensitive: $tool", SensitiveRemoteToolPolicy.isSensitive(tool))
        }
        assertFalse(SensitiveRemoteToolPolicy.isSensitive("open_app"))
        assertFalse(SensitiveRemoteToolPolicy.isSensitive("device_status"))

        assertTrue(SensitiveRemoteToolPolicy.isExplicitYes("YES"))
        assertTrue(SensitiveRemoteToolPolicy.isExplicitYes("ok."))
        assertTrue(SensitiveRemoteToolPolicy.isExplicitYes("হ্যাঁ"))
        assertTrue(SensitiveRemoteToolPolicy.isExplicitNo("no"))
        assertTrue(SensitiveRemoteToolPolicy.isExplicitNo("cancel!"))
        assertTrue(SensitiveRemoteToolPolicy.isExplicitNo("না"))
        assertNull(SensitiveRemoteToolPolicy.parseDecision("maybe later"))
    }

    @Test
    fun redactBotTokenStripsTokenWithoutTouchingMessage() {
        val raw = "Failed GET https://api.telegram.org/bot123456789:AAHxyz_fakeTokenValue12345678/getUpdates: timeout"
        val clean = TelegramRouter.redactBotToken(raw)
        assertFalse(clean.contains("123456789:AAH"))
        assertTrue(clean.contains("bot[REDACTED]"))
        assertTrue(clean.contains("timeout"))
    }
}
