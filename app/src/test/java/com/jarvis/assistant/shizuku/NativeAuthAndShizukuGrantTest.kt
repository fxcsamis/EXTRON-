package com.jarvis.assistant.shizuku

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.panic.PanicPinStore
import com.jarvis.assistant.ui.voice.NativeAuthHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NativeAuthAndShizukuGrantTest {

    @Test
    fun manifestDeclaresUseBiometricPermission() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        @Suppress("DEPRECATION")
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        val perms = pi.requestedPermissions?.toSet().orEmpty()
        assertTrue("Manifest must declare USE_BIOMETRIC", Manifest.permission.USE_BIOMETRIC in perms)
    }

    @Test
    fun nativeAuthHelperHandlesSecureKeyguardWithoutThrowingSecurityException() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        Shadows.shadowOf(km).setIsDeviceSecure(true)
        assertTrue(PanicPinStore.savePin(activity, "2468"))

        var callbackResult: Pair<Boolean, String>? = null
        val dummyLauncher = object : ActivityResultLauncher<Intent>() {
            override fun launch(input: Intent, options: ActivityOptionsCompat?) {}
            override fun unregister() {}
            override val contract: ActivityResultContract<Intent, *> = ActivityResultContracts.StartActivityForResult()
        }

        // Must never throw SecurityException on SDK 34 even when BiometricManager throws or returns error
        NativeAuthHelper.authenticateOwner(
            activity = activity,
            title = "Reset Voice Lock",
            subtitle = "Confirm device credential",
            keyguardLauncher = dummyLauncher,
            pendingCallbackSlot = {}
        ) { ok, msg ->
            callbackResult = ok to msg
        }

        if (callbackResult != null) {
            assertFalse(callbackResult!!.second.contains("SecurityException", ignoreCase = true))
        }
    }

    @Test
    fun shizukuGrantAutoOnReadyDoesNotPoisonCooldownBeforeConnecting() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ShizukuGrant.resetAutoCooldown()
        ShizukuGrant.autoOnReady(ctx)
        val field = ShizukuGrant::class.java.getDeclaredField("lastAuto").apply { isAccessible = true }
        assertEquals(0L, field.getLong(ShizukuGrant))
    }
}
