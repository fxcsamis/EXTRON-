package com.jarvis.assistant.background

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.R
import com.jarvis.assistant.audio.JarvisSoundEffects
import com.jarvis.assistant.remote.TelegramRemoteService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ArkitakStatusIconAndSoundRobolectricTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun statusBarDrawable_isMonochromeAlphaMaskSilhouetteWithTransparentMargins() {
        val drawable = ContextCompat.getDrawable(ctx, R.drawable.ic_stat_arkitak)
        assertNotNull("ic_stat_arkitak drawable must exist", drawable)

        val bmp = android.graphics.BitmapFactory.decodeResource(ctx.resources, R.drawable.ic_stat_arkitak)
        assertNotNull("ic_stat_arkitak bitmap must decode", bmp)
        val w = bmp.width
        val h = bmp.height
        assertTrue("Expected positive icon dimensions", w >= 24 && h >= 24)

        // Corners must be transparent so Android status bar never renders a white square
        assertEquals(0, Color.alpha(bmp.getPixel(0, 0)))
        assertEquals(0, Color.alpha(bmp.getPixel(w - 1, 0)))
        assertEquals(0, Color.alpha(bmp.getPixel(0, h - 1)))
        assertEquals(0, Color.alpha(bmp.getPixel(w - 1, h - 1)))

        var opaqueCount = 0
        var nonWhiteOpaqueCount = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val px = bmp.getPixel(x, y)
                val a = Color.alpha(px)
                if (a > 200) {
                    opaqueCount++
                    if (a == 255 && (Color.red(px) < 250 || Color.green(px) < 250 || Color.blue(px) < 250)) {
                        nonWhiteOpaqueCount++
                    } else if (Color.red(px) < a - 4 || Color.green(px) < a - 4 || Color.blue(px) < a - 4) {
                        nonWhiteOpaqueCount++
                    }
                }
            }
        }
        assertTrue("Silhouette should contain solid figure pixels ($opaqueCount / ${w * h})", opaqueCount > (w * h) / 10)
        assertTrue("Silhouette should not fill entire icon box ($opaqueCount / ${w * h})", opaqueCount < (w * h) * 85 / 100)
        assertEquals("Opaque pixels should be pure white alpha mask", 0, nonWhiteOpaqueCount)
    }

    @Test
    fun conversationServiceNotification_usesArkitakStatusIconAndVisibleSilentDefaultChannel() {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            android.app.NotificationChannel("jarvis_conversation", "Legacy", NotificationManager.IMPORTANCE_LOW)
        )

        val service = Robolectric.buildService(JarvisConversationService::class.java).get()
        service.createChannel()
        val notif = service.buildNotification()

        assertNull("Legacy IMPORTANCE_LOW channel should be migrated away", nm.getNotificationChannel("jarvis_conversation"))
        val channel = nm.getNotificationChannel("arkitak_live_status")
        assertNotNull("Active ARKITAK channel must exist", channel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel!!.importance)
        assertNull("Status bar notification must stay silent (no sound)", channel.sound)
        assertFalse("Status bar notification must not vibrate", channel.shouldVibrate())

        assertEquals(R.drawable.ic_stat_arkitak, notif.smallIcon.resId)
        assertEquals(Notification.VISIBILITY_PUBLIC, notif.visibility)
        assertTrue((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0)
    }

    @Test
    fun telegramRemoteAndMicRecoveryNotifications_useArkitakStatusIcon() {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val tgService = Robolectric.buildService(TelegramRemoteService::class.java).get()
        val tgNotif = tgService.buildNotification()
        val tgChannel = nm.getNotificationChannel("arkitak_telegram_status")
        assertNotNull(tgChannel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, tgChannel!!.importance)
        assertEquals(R.drawable.ic_stat_arkitak, tgNotif.smallIcon.resId)

        MicRecovery.post(ctx)
        val posted = shadowOf(nm).allNotifications
        assertTrue("MicRecovery notification should be posted", posted.isNotEmpty())
        assertEquals(R.drawable.ic_stat_arkitak, posted.last().smallIcon.resId)
    }

    @Test
    fun wakeSound_isSmoothClicklessChargingStyleChimeWithNoClipping() {
        val samples = JarvisSoundEffects.wakeSoundSamplesSnapshot()
        // 520ms at 44100 Hz = 22932 samples
        assertEquals((44100 * 520) / 1000, samples.size)

        // First and last samples must be smooth near-zero (clickless raised-cosine attack and tail fade)
        assertTrue("Start must begin at zero without pop (${samples.first()})", abs(samples.first().toInt()) < 50)
        assertTrue("End must settle smoothly near zero (${samples.last()})", abs(samples.last().toInt()) < 50)

        var maxAbs = 0
        var sumAbs = 0L
        for (s in samples) {
            val v = abs(s.toInt())
            if (v > maxAbs) maxAbs = v
            sumAbs += v
        }
        assertTrue("Chime must have audible peak ($maxAbs)", maxAbs in 8000 until 32767)
        assertTrue("Chime must sustain smoothly across duration", sumAbs / samples.size > 1200)
    }
}
