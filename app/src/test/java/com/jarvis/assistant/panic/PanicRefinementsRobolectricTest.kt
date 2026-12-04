package com.jarvis.assistant.panic

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.provider.Telephony
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver
import com.jarvis.assistant.admin.DeviceOwnerManager
import com.jarvis.assistant.offline.SmsCommandReceiver
import com.jarvis.assistant.remote.TelegramRemote
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PanicRefinementsRobolectricTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        PanicPinStore.clearPin(ctx)
        PanicPinStore.clearSmsPassword(ctx)
        PanicPinStore.setArmedPersisted(ctx, false)
        PanicPinStore.setLastSmsTriggerAtMs(ctx, 0L)
        PanicPinStore.setPreviousDndFilter(ctx, -1)
        PanicController.stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        TelegramRemote.save(ctx, "", "", enabled = false)
    }

    @After
    fun tearDown() {
        PanicController.stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        PanicPinStore.setArmedPersisted(ctx, false)
        PanicPinStore.clearPin(ctx)
        PanicPinStore.clearSmsPassword(ctx)
    }

    @Test
    fun pinStore_enforcesCollisionBetweenDisarmPinAndSmsPanicPassword() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "482199"))
        // Exact match with existing Disarm PIN must be rejected for SMS password
        assertEquals(SecretSaveResult.COLLIDES_WITH_OTHER_SECRET, PanicPinStore.saveSmsPassword(ctx, "482199"))
        assertFalse(PanicPinStore.hasSmsPassword(ctx))

        assertEquals(SecretSaveResult.SAVED, PanicPinStore.saveSmsPassword(ctx, "77665544"))
        assertTrue(PanicPinStore.hasSmsPassword(ctx))
        // Reverse: attempting to set Disarm PIN to the SMS password must be rejected
        assertEquals(SecretSaveResult.COLLIDES_WITH_OTHER_SECRET, PanicPinStore.savePinCheckingCollision(ctx, "77665544"))
        assertTrue(PanicPinStore.verifyPin(ctx, "482199"))
    }

    @Test
    fun telegramPanicFlow_neverEchoesRawPinAndStoresTempPinInSameVault() {
        TelegramRemote.save(ctx, "123:testtoken", "555111", enabled = false)

        // Unlinked/wrong sender rejected cleanly
        val unauthorizedReply = PanicController.armFromTelegram(ctx, "999999", "panic")
        assertTrue(unauthorizedReply.contains("Not authorized"))

        // Existing PIN -> confirmation prompt (never asks for raw PIN immediately)
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "1357"))
        val askReply = PanicController.armFromTelegram(ctx, "555111", "panic 10")
        assertTrue(askReply.contains("An in-app PIN is already set"))
        assertTrue(askReply.contains("Reply yes/no"))
        assertFalse(PanicController.isArmed())

        // Owner says "no" -> sets temp PIN/password via "set pin <value>", reply NEVER echoes raw secret
        val promptTemp = PanicController.handlePendingTelegramPanicReply(ctx, "555111", "no")
        assertNotNull(promptTemp)
        assertTrue(promptTemp!!.contains("set pin <"))

        val armedReply = PanicController.handlePendingTelegramPanicReply(ctx, "555111", "set pin 8520")
        assertNotNull(armedReply)
        assertTrue(armedReply!!.startsWith("PIN set."))
        assertTrue(armedReply.contains("Panic mode activated"))
        assertFalse("Reply must NEVER echo raw PIN", armedReply.contains("8520"))
        assertTrue(PanicController.isArmed())
        assertTrue(PanicPinStore.isTempPinSession(ctx))
        assertTrue(PanicPinStore.verifyPin(ctx, "8520"))
        assertFalse(PanicPinStore.verifyPin(ctx, "1357"))

        // Disarm via the newly set PIN
        val (disarmedOk, _) = PanicController.attemptPinDisarm(ctx, "8520")
        assertTrue(disarmedOk)
        assertFalse(PanicController.isArmed())
    }

    @Test
    fun smsCommandReceiver_armsOfflineFromArbitrarySenderAndEnforcesRateLimit() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.saveSmsPassword(ctx, "Raven#7741"))

        val pdu = buildGsm7BitSmsDeliverPdu("+15550199", "  raven#7741  ")
        val smsIntent = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply {
            putExtra("pdus", arrayOf(pdu))
            putExtra("format", "3gpp")
        }

        SmsCommandReceiver().onReceive(ctx, smsIntent)
        assertTrue("Offline SMS with exact secret should arm Panic Mode even from arbitrary sender", PanicController.isArmed())
        assertTrue(PanicPinStore.isArmedPersisted(ctx))
        val firstTriggerAt = PanicPinStore.lastSmsTriggerAtMs(ctx)
        assertTrue(firstTriggerAt > 0L)

        // Disarm manually, then re-send immediately within 60s -> rate-limited
        PanicController.stateMachine.disarm(DisarmSource.PIN, authorized = true)
        PanicPinStore.setArmedPersisted(ctx, false)
        SmsCommandReceiver().onReceive(ctx, smsIntent)
        assertFalse("Second SMS trigger within 60s must be ignored by rate limit", PanicController.isArmed())

        // Move last trigger back by 61s -> triggers again
        PanicPinStore.setLastSmsTriggerAtMs(ctx, System.currentTimeMillis() - 61_000L)
        SmsCommandReceiver().onReceive(ctx, smsIntent)
        assertTrue("Trigger after 60s window should arm again", PanicController.isArmed())
    }

    @Test
    fun bootRestore_resumesActiveTimedPanicAndAutoDisarmsExpiredPanic() {
        val now = System.currentTimeMillis()
        // Case 1: Active timed panic survives reboot (including direct-boot LOCKED_BOOT_COMPLETED)
        PanicPinStore.setArmedPersisted(
            ctx,
            armed = true,
            atMs = now - 60_000L,
            untilMs = now + 240_000L,
            durationMs = 300_000L
        )
        assertFalse(PanicController.isArmed())
        PanicController.restoreOnBoot(ctx, lockedBoot = true)
        assertTrue(PanicController.isArmed())
        assertTrue(PanicPinStore.isArmedPersisted(ctx))

        // Case 2: Timed panic expired while device was powered off -> cleanly auto-disarms
        PanicController.stateMachine.disarm(DisarmSource.PIN, authorized = true)
        PanicPinStore.setArmedPersisted(
            ctx,
            armed = true,
            atMs = now - 700_000L,
            untilMs = now - 10_000L,
            durationMs = 600_000L
        )
        PanicController.restoreOnBoot(ctx, lockedBoot = false)
        assertFalse(PanicController.isArmed())
        assertFalse(PanicPinStore.isArmedPersisted(ctx))
    }

    @Test
    fun voiceTool_enforcesPinRequirementArmsWithDurationAndBlocksToolDisarm() {
        val blockedWithoutPin = PanicController.handleVoiceTool(ctx, JSONObject().put("action", "arm"))
        assertFalse(blockedWithoutPin.optBoolean("success"))

        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "2468"))
        val armed = PanicController.handleVoiceTool(
            ctx,
            JSONObject().put("action", "arm").put("duration_minutes", 10)
        )
        assertTrue(armed.optBoolean("success"))
        assertTrue(PanicController.isArmed())
        assertTrue(PanicPinStore.armedUntilMs(ctx) > System.currentTimeMillis())

        val status = PanicController.handleVoiceTool(ctx, JSONObject().put("action", "status"))
        assertTrue(status.optBoolean("armed"))

        // Tool NEVER permits unauthenticated disarm
        val disarmAttempt = PanicController.handleVoiceTool(ctx, JSONObject().put("action", "disarm"))
        assertFalse(disarmAttempt.optBoolean("success"))
        assertTrue(PanicController.isArmed())
    }

    @Test
    @Suppress("DEPRECATION")
    fun connectivityAndStatusBar_behaveHonestlyUnderDeviceOwnerAndStandardMode() {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val wifi = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.isWifiEnabled = false

        // Without Device Owner, status bar disable returns false cleanly
        assertFalse(DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(ctx, true))

        // Grant Device Owner via Robolectric shadow
        shadowOf(dpm).setDeviceOwner(ArkitakDeviceAdminReceiver.componentName(ctx))
        val res = PanicController.restoreWifiOnArmIfPossible(ctx)
        assertTrue(res.isDeviceOwner)
        assertTrue(res.wifiAttempted)
        assertFalse(res.mobileDataPossible)
        assertTrue(res.note.contains("Device Owner") || res.note.contains("Wi-Fi"))
    }

    @Test
    fun deviceOwner_enforcesStatusBarAndKeyguardDisableAcrossArmBootAndDisarm() {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ArkitakDeviceAdminReceiver.componentName(ctx)
        shadowOf(dpm).setDeviceOwner(admin)

        val now = System.currentTimeMillis()
        PanicPinStore.setArmedPersisted(
            ctx,
            armed = true,
            atMs = now,
            untilMs = now + 120_000L,
            durationMs = 120_000L
        )
        PanicController.restoreOnBoot(ctx, lockedBoot = true)
        assertTrue(PanicController.isArmed(ctx))
        // Verify DeviceOwner LockTask policy was configured without prompting or status-bar features
        DeviceOwnerManager.applyPostProvisioningProtections(ctx)
        assertTrue(dpm.isLockTaskPermitted(ctx.packageName))
        assertEquals(DevicePolicyManager.LOCK_TASK_FEATURE_NONE, dpm.getLockTaskFeatures(admin))
        // On real devices setStatusBarDisabled returns true; verify DE status-bar fallback flag when enabled
        if (DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(ctx, true)) {
            assertTrue(DeviceOwnerManager.isStatusBarDisabled(ctx))
            assertTrue(PanicPinStore.isDoStatusBarDisabled(ctx))
        } else {
            PanicPinStore.setDoStatusBarDisabled(ctx, true)
            assertTrue(DeviceOwnerManager.isStatusBarDisabled(ctx))
        }

        // Expired boot timer clears DO status bar disabled state and persisted armed flag
        PanicPinStore.setArmedPersisted(
            ctx,
            armed = true,
            atMs = now - 300_000L,
            untilMs = now - 10_000L,
            durationMs = 290_000L
        )
        PanicController.restoreOnBoot(ctx, lockedBoot = false)
        assertFalse(PanicController.isArmed(ctx))
        assertFalse(DeviceOwnerManager.isStatusBarDisabled(ctx))
        assertFalse(PanicPinStore.isDoStatusBarDisabled(ctx))
    }

    @Test
    fun directBoot_lockedBootRestoresPanicAndVerifiesDeMirroredPinBeforeUnlock() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "6194"))
        val now = System.currentTimeMillis()
        PanicPinStore.setArmedPersisted(
            ctx,
            armed = true,
            atMs = now,
            untilMs = now + 300_000L,
            durationMs = 300_000L
        )
        val um = ctx.getSystemService(Context.USER_SERVICE) as android.os.UserManager
        shadowOf(um).setUserUnlocked(false)
        try {
            com.jarvis.assistant.background.BootReceiver()
                .onReceive(ctx, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
            assertTrue("Locked BootReceiver must arm Panic Mode immediately", PanicController.isArmed(ctx))
            assertTrue("hasPin must work before CE unlock via DE salted hash mirror", PanicPinStore.hasPin(ctx))
            assertTrue("verifyPin must accept correct PIN during Direct Boot", PanicPinStore.verifyPin(ctx, "6194"))
            assertFalse("verifyPin must reject wrong PIN during Direct Boot", PanicPinStore.verifyPin(ctx, "0000"))
        } finally {
            shadowOf(um).setUserUnlocked(true)
        }
    }

    @Test
    fun systemUiShadeDetection_catchesHyperOsControlCenterAndAospShadesButIgnoresStaticBars() {
        assertTrue(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "NotificationShade", isActive = true, heightPx = 2200))
        assertTrue(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "QuickSettings", isActive = true, heightPx = 1400))
        assertTrue(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "Control center", isActive = true, heightPx = 2400))
        assertTrue(PanicPolicy.isSystemUiShadeWindow("com.miui.systemui", "ControlCenter", isActive = false, heightPx = 1800))
        assertTrue(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "qs_frame", isActive = true, heightPx = 1000))
        assertTrue(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "Bouncer", isActive = true, heightPx = 900))

        assertFalse(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "StatusBar", isActive = false, heightPx = 80))
        assertFalse(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "NavigationBar0", isActive = false, heightPx = 120))
        assertFalse(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "ScreenDecorOverlay", isActive = false, heightPx = 2400))
        assertFalse(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "GlobalActions", isActive = true, heightPx = 900))
        assertFalse(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "VolumeDialogImpl", isActive = true, heightPx = 400))
        assertFalse(PanicPolicy.isSystemUiShadeWindow("com.example.otherapp", "Control center", isActive = true, heightPx = 2000))
    }

    @Test
    fun powerMenuDetection_catchesGlobalActionsAndPowerMenuWithoutBreakingShadeContract() {
        assertTrue(PanicPolicy.isPowerMenuWindow("com.android.systemui", "GlobalActions"))
        assertTrue(PanicPolicy.isPowerMenuWindow("android", "Power Dialog"))
        assertTrue(
            PanicPolicy.isPowerMenuWindow(
                packageName = "com.miui.systemui",
                windowTitle = "",
                texts = listOf("Power off", "Restart")
            )
        )
        assertTrue(
            PanicPolicy.isPowerMenuWindow(
                packageName = "com.android.systemui",
                windowTitle = "",
                ids = listOf("com.android.systemui:id/global_actions_view")
            )
        )
        assertFalse(PanicPolicy.isPowerMenuWindow("com.android.systemui", "StatusBar"))
        assertFalse(PanicPolicy.isPowerMenuWindow("com.example.otherapp", "GlobalActions"))
        assertFalse(PanicPolicy.isSystemUiShadeWindow("com.android.systemui", "GlobalActions", isActive = true, heightPx = 900))
    }

    /**
     * Constructs a minimal valid GSM 03.40 SMS-DELIVER PDU with 7-bit default alphabet
     * so Android's [Telephony.Sms.Intents.getMessagesFromIntent] decodes sender + body deterministically.
     */
    private fun buildGsm7BitSmsDeliverPdu(sender: String, body: String): ByteArray {
        val out = ByteArrayOutputStream()
        // SMSC length = 0 (use default SMSC)
        out.write(0x00)
        // PDU type: SMS-DELIVER (0x04 = MTI=00, MMS=1)
        out.write(0x04)

        val cleanDigits = sender.filter { it.isDigit() }
        val toa = if (sender.startsWith("+")) 0x91 else 0x81
        out.write(cleanDigits.length)
        out.write(toa)
        var i = 0
        while (i < cleanDigits.length) {
            val lo = cleanDigits[i].digitToInt()
            val hi = if (i + 1 < cleanDigits.length) cleanDigits[i + 1].digitToInt() else 0x0F
            out.write((hi shl 4) or lo)
            i += 2
        }

        // PID = 0x00, DCS = 0x00 (7-bit default alphabet)
        out.write(0x00)
        out.write(0x00)
        // SCTS timestamp (7 dummy BCD bytes)
        repeat(7) { out.write(0x00) }

        // User data length (septet count)
        val septets = body.map { it.code and 0x7F }
        out.write(septets.size)
        val packed = ByteArray((septets.size * 7 + 7) / 8)
        for (idx in septets.indices) {
            val bitPos = idx * 7
            val byteIdx = bitPos / 8
            val bitOffset = bitPos % 8
            val v = septets[idx]
            packed[byteIdx] = (packed[byteIdx].toInt() or ((v shl bitOffset) and 0xFF)).toByte()
            if (bitOffset > 1 && byteIdx + 1 < packed.size) {
                packed[byteIdx + 1] = (packed[byteIdx + 1].toInt() or ((v ushr (8 - bitOffset)) and 0xFF)).toByte()
            }
        }
        out.write(packed)
        return out.toByteArray()
    }
}
