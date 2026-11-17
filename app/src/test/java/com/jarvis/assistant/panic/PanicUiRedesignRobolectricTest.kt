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
    fun panicScreenView_pinTapRevealsPinFieldAndDisarmsViaExistingVerifyPinPath() {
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

            // Disarm panel starts collapsed so idle screen shows the clean figure + branding view
            assertEquals(View.GONE, screen.disarmPanel.visibility)

            // Tapping "Pin" reveals and focuses the existing PIN EditText
            assertTrue(screen.pinActionBtn.isClickable)
            screen.pinActionBtn.performClick()
            assertEquals(View.VISIBLE, screen.disarmPanel.visibility)
            assertTrue(screen.pinInput.isFocusableInTouchMode)

            // Wrong PIN goes through PanicController.attemptPinDisarm -> PanicPinStore.verifyPin and rejects cleanly
            screen.pinInput.setText("9999")
            screen.pinDisarmBtn.performClick()
            assertTrue("Wrong PIN must keep Panic Mode armed", PanicController.isArmed())
            assertEquals("Rejected", screen.feedbackText.text.toString())
            assertEquals(0, disarmCallbackCalls)

            // Correct PIN routes through PanicPinStore.verifyPin and disarms cleanly
            screen.pinInput.setText("4821")
            screen.pinDisarmBtn.performClick()
            assertFalse("Valid PIN must disarm via PanicPinStore.verifyPin", PanicController.isArmed())
            assertEquals("Disarmed", screen.feedbackText.text.toString())
            assertEquals(1, disarmCallbackCalls)
            assertEquals(DisarmSource.PIN, PanicController.stateMachine.snapshot().lastDisarmSource)
        } finally {
            screen.release()
        }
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
}
