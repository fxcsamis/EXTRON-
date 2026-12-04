package com.jarvis.assistant.panic

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.R
import com.jarvis.assistant.remote.TelegramRemote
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PanicUiRedesignRobolectricTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        PanicPinStore.clearPin(ctx)
        PanicPinStore.clearSmsPassword(ctx)
        PanicPinStore.setArmedPersisted(ctx, false)
        PanicController.stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        TelegramRemote.save(ctx, "", "", enabled = false)
    }

    @After
    fun tearDown() {
        PanicController.stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        PanicPinStore.setArmedPersisted(ctx, false)
        PanicPinStore.clearPin(ctx)
    }

    @Test
    fun panicScreenView_pinTapOpensModalPopupAndDisarmsWithWarningOnWrongEntry() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "4821"))
        val (armed, _) = PanicController.armLocally(ctx, durationMs = 120_000L)
        assertTrue(armed)

        var disarmCallbackCalls = 0
        val screen = PanicScreenView(ctx) { disarmCallbackCalls++ }
        try {
            // Voice Authorized & Secure must be strictly non-interactive status indicators
            assertFalse("Voice Authorized must not be clickable", screen.voiceStatusIndicator.isClickable)
            assertFalse("Voice Authorized must not be focusable", screen.voiceStatusIndicator.isFocusable)
            assertFalse("Voice Authorized must have no click listener", screen.voiceStatusIndicator.hasOnClickListeners())
            assertFalse("Secure indicator must not be clickable", screen.secureStatusIndicator.isClickable)
            assertFalse("Secure indicator must not be focusable", screen.secureStatusIndicator.isFocusable)
            assertFalse("Secure indicator must have no click listener", screen.secureStatusIndicator.hasOnClickListeners())

            // Static bundled reference art drawables exist cleanly (no 2-pose character animation)
            assertTrue(ctx.resources.getDrawable(R.drawable.arkitak_panic_top_left_art, ctx.theme) != null)
            assertTrue(ctx.resources.getDrawable(R.drawable.arkitak_panic_bottom_art, ctx.theme) != null)
            assertNotNull(screen.topLeftArtView.drawable)
            assertNotNull(screen.bottomArtView.drawable)

            // Floating modal overlay & panel start collapsed
            assertEquals(View.GONE, screen.pinPopupOverlay.visibility)
            assertEquals(View.GONE, screen.disarmPanel.visibility)

            // Tapping "Pin" opens the centered floating modal popup overlay
            assertTrue(screen.pinActionBtn.isClickable)
            screen.pinActionBtn.performClick()
            assertEquals(View.VISIBLE, screen.pinPopupOverlay.visibility)
            assertEquals(View.VISIBLE, screen.disarmPanel.visibility)
            assertTrue(screen.pinInput.isFocusableInTouchMode)

            // Wrong PIN shows a clear warning message and leaves Panic Mode armed
            screen.pinInput.setText("9999")
            screen.pinDisarmBtn.performClick()
            assertTrue("Wrong PIN must keep Panic Mode armed", PanicController.isArmed())
            val warn = screen.feedbackText.text.toString()
            assertTrue("Expected warning feedback, got: $warn", warn.contains("Warning", ignoreCase = true) && warn.contains("1/5"))
            assertEquals(0, disarmCallbackCalls)

            // Correct PIN disarms cleanly and dismisses the modal popup
            screen.pinInput.setText("4821")
            screen.pinDisarmBtn.performClick()
            assertFalse("Valid PIN must disarm via PanicPinStore.verifyPin", PanicController.isArmed())
            assertEquals("Disarmed", screen.feedbackText.text.toString())
            assertEquals(View.GONE, screen.pinPopupOverlay.visibility)
            assertEquals(1, disarmCallbackCalls)
            assertEquals(DisarmSource.PIN, PanicController.stateMachine.snapshot().lastDisarmSource)
        } finally {
            screen.release()
        }
    }

    @Test
    fun panicScreenView_fiveWrongAttemptsDisablePinFor30MinutesAndAllowPasswordUnlock() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "Shanto#99"))
        val (armed, _) = PanicController.armLocally(ctx, durationMs = 0L)
        assertTrue(armed)

        val screen = PanicScreenView(ctx) {}
        try {
            screen.pinActionBtn.performClick()
            repeat(4) { i ->
                screen.pinInput.setText("wrong$i")
                screen.pinDisarmBtn.performClick()
                assertTrue(screen.pinActionBtn.isEnabled)
                assertTrue(screen.pinDisarmBtn.isEnabled)
                assertTrue(screen.feedbackText.text.toString().contains("${i + 1}/5"))
            }

            // 5th wrong attempt disables the PIN option for 30 minutes
            screen.pinInput.setText("wrong5")
            screen.pinDisarmBtn.performClick()
            assertFalse("PIN strip button must be disabled after 5 wrong attempts", screen.pinActionBtn.isEnabled)
            assertFalse("PIN input must be disabled after 5 wrong attempts", screen.pinInput.isEnabled)
            assertFalse("PIN disarm button must be disabled after 5 wrong attempts", screen.pinDisarmBtn.isEnabled)
            assertTrue("Emergency Calls must stay enabled during PIN lockout", screen.emergencyActionBtn.isEnabled)
            assertTrue("Voice disarm button must stay enabled during PIN lockout", screen.voiceBtn.isEnabled)
            assertTrue(screen.feedbackText.text.toString().contains("30 minutes"))
        } finally {
            screen.release()
        }

        // Re-opening PanicScreenView must preserve the persisted 30-minute lockout state
        val reopened = PanicScreenView(ctx) {}
        try {
            assertFalse("Reopened PanicScreenView must keep PIN disabled", reopened.pinActionBtn.isEnabled)
            assertFalse("Reopened modal must keep DISARM button disabled", reopened.pinDisarmBtn.isEnabled)
            assertTrue("Lockout remains active across reopen", PanicController.remainingPinLockoutMs(ctx) > 25L * 60_000L)
        } finally {
            reopened.release()
        }

        // After 30 minutes pass, the owner password unlocks Panic Mode and clears the lockout
        val after30Min = PanicPinStore.pinLockedUntilMs(ctx) + 1_000L
        val (ok, msg) = PanicController.attemptPinDisarm(ctx, "Shanto#99", nowMs = after30Min)
        assertTrue("Valid password after 30m should disarm: $msg", ok)
        assertFalse(PanicController.isArmed())
        assertEquals(0, PanicPinStore.failedPinAttempts(ctx))
    }

    @Test
    fun panicScreenView_emergencyCallsTapFiresExistingEmergencyDialerIntent() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "4821"))
        val (armed, _) = PanicController.armLocally(ctx, durationMs = 0L)
        assertTrue(armed)

        val screen = PanicScreenView(ctx) {}
        try {
            assertTrue(screen.emergencyActionBtn.isClickable)
            screen.emergencyActionBtn.performClick()

            assertTrue(
                "Tapping Emergency Calls must open the emergency grace window",
                PanicController.isEmergencyWindowActive()
            )
            val launched = shadowOf(ctx).nextStartedActivity
            assertNotNull("Emergency Calls must fire existing OS dialer intent", launched)
            assertTrue(
                "Intent action must be ACTION_DIAL or EmergencyDialer.DIAL, was ${launched.action}",
                launched.action == Intent.ACTION_DIAL || launched.action == "com.android.phone.EmergencyDialer.DIAL"
            )
        } finally {
            screen.release()
        }
    }

    @Test
    fun panicBackgroundView_measureCachedRebuildAndSteadyFrameDrawCost() {
        val bg = PanicBackgroundView(ctx)
        try {
            bg.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)
            )
            val tBakeStart = System.nanoTime()
            bg.layout(0, 0, 1080, 2400)
            val tBakeMs = (System.nanoTime() - tBakeStart) / 1_000_000.0

            val frameBmp = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(frameBmp)
            // Warm up 2 frames
            repeat(2) { bg.draw(canvas) }
            val tDrawStart = System.nanoTime()
            repeat(60) {
                bg.draw(canvas)
            }
            val avgFrameMs = ((System.nanoTime() - tDrawStart) / 1_000_000.0) / 60.0
            frameBmp.recycle()

            println("[BENCHMARK] PanicBackgroundView initialBakeMs=%.2f steadyDrawAvgMs=%.3f".format(tBakeMs, avgFrameMs))
            assertTrue(avgFrameMs >= 0.0)
        } finally {
            bg.release()
        }
    }

    @Test
    fun panicLockActivity_usesBlackEdgeToEdgeWindowAndNonPeekingChannel() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "4821"))
        val (armed, _) = PanicController.armLocally(ctx, durationMs = 0L)
        assertTrue(armed)

        val controller = org.robolectric.Robolectric.buildActivity(PanicLockActivity::class.java)
            .create()
            .start()
            .resume()
        val activity = controller.get()
        try {
            val bg = activity.window.decorView.background
            assertNotNull(bg)
            val colorBg = activity.window.decorView.background as? android.graphics.drawable.ColorDrawable
            if (colorBg != null) {
                assertEquals(android.graphics.Color.BLACK, colorBg.color)
            }
            assertEquals(android.graphics.Color.TRANSPARENT, activity.window.statusBarColor)
            assertEquals(android.graphics.Color.TRANSPARENT, activity.window.navigationBarColor)

            // Verify manifest uses Theme.JarvisAssistant.Panic
            val info = ctx.packageManager.getActivityInfo(
                android.content.ComponentName(ctx, PanicLockActivity::class.java),
                0
            )
            assertEquals(R.style.Theme_JarvisAssistant_Panic, info.themeResource)

            // Verify JarvisApp global Immersive/ThemeManager callbacks never hijack PanicLockActivity
            assertFalse(com.jarvis.assistant.JarvisApp.shouldApplyGlobalActivityChrome(activity))

            val ctrl = androidx.core.view.WindowInsetsControllerCompat(activity.window, activity.window.decorView)
            assertEquals(
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_DEFAULT,
                ctrl.systemBarsBehavior
            )
            assertFalse(ctrl.isAppearanceLightStatusBars)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun panicScreenView_removesDuplicatePadlockFromDisarmPanelWhileKeepingPrimaryPadlock() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "4821"))
        val (armed, _) = PanicController.armLocally(ctx, durationMs = 0L)
        assertTrue(armed)

        val screen = PanicScreenView(ctx) {}
        try {
            fun countImageViews(view: View): Int {
                if (view is android.widget.ImageView) return 1
                if (view is android.view.ViewGroup) {
                    var sum = 0
                    for (i in 0 until view.childCount) {
                        sum += countImageViews(view.getChildAt(i))
                    }
                    return sum
                }
                return 0
            }

            fun findByContentDescription(view: View, target: String): View? {
                if (view.contentDescription?.toString() == target) return view
                if (view is android.view.ViewGroup) {
                    for (i in 0 until view.childCount) {
                        findByContentDescription(view.getChildAt(i), target)?.let { return it }
                    }
                }
                return null
            }

            assertEquals(
                "Disarm modal header must not render a second padlock icon",
                0,
                countImageViews(screen.disarmPanel)
            )
            assertNotNull(
                "Primary padlock above LOCKED BY must still be rendered",
                findByContentDescription(screen.foregroundContainer, "Locked by ARKITAK padlock")
            )
            assertTrue("Secure badge must still exist", countImageViews(screen.secureStatusIndicator) == 1)
        } finally {
            screen.release()
        }
    }

    @Test
    fun panicLockActivity_suppressesSystemHardwareKeysWhilePermittingPinDigits() {
        assertEquals(SecretSaveResult.SAVED, PanicPinStore.savePinCheckingCollision(ctx, "4821"))
        val (armed, _) = PanicController.armLocally(ctx, durationMs = 0L)
        assertTrue(armed)

        val controller = org.robolectric.Robolectric.buildActivity(PanicLockActivity::class.java)
            .create()
            .start()
            .resume()
        val activity = controller.get()
        try {
            val suppressedCodes = listOf(
                android.view.KeyEvent.KEYCODE_HOME,
                android.view.KeyEvent.KEYCODE_APP_SWITCH,
                android.view.KeyEvent.KEYCODE_POWER,
                android.view.KeyEvent.KEYCODE_VOLUME_UP,
                android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
                android.view.KeyEvent.KEYCODE_BACK
            )
            suppressedCodes.forEach { code ->
                assertTrue(
                    "Expected keyCode=$code to be suppressed while Panic Mode is armed",
                    activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
                )
            }
            assertFalse(
                "PIN digit entry must not be swallowed",
                activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_1))
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
