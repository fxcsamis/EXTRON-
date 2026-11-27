package com.jarvis.assistant.ui.home

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.R
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.ui.setup.SetupActivity
import com.jarvis.assistant.util.Immersive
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityStartupTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SetupActivity.shownThisProcess = true
    }

    @Test
    fun mainActivityColdStartAttachesOnlyHomeTabSynchronouslyAndLazilyAddsOtherTabs() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        // Cold start on TAB_HOME must ONLY attach HomeFragment synchronously,
        // keeping heavy Settings/Chat/Updates fragments unattached until requested.
        assertNotNull(activity.supportFragmentManager.findFragmentByTag("TAB_0"))
        assertNull(activity.supportFragmentManager.findFragmentByTag("TAB_1"))
        assertNull(activity.supportFragmentManager.findFragmentByTag("TAB_2"))
        assertNull(activity.supportFragmentManager.findFragmentByTag("TAB_3"))

        // orbWebViewHost replaces synchronous XML WebView inflation
        val homeFrag = activity.supportFragmentManager.findFragmentByTag("TAB_0")
        assertNotNull(homeFrag?.view?.findViewById<android.view.View>(R.id.orbWebViewHost))

        // Selecting Settings lazily attaches TAB_2 and hides TAB_0 cleanly
        activity.selectTab(MainActivity.TAB_SETTINGS)
        shadowOf(Looper.getMainLooper()).idle()
        val settingsFrag = activity.supportFragmentManager.findFragmentByTag("TAB_2")
        assertNotNull(settingsFrag)
        assertTrue(settingsFrag!!.isAdded)
        assertFalse(settingsFrag.isHidden)
        assertTrue(homeFrag!!.isHidden)
    }

    @Test
    fun appPreferencesConstructsWithoutEagerKeystoreAndImmersiveHandlesUnattachedDecor() {
        val prefs = AppPreferences(context)
        prefs.warmUp()
        // Just verify prefs works cleanly without crashing in Robolectric
        prefs.userName = "King"
        assertTrue(prefs.userName == "King")

        val activity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        // Unattached decorView must safely post insets hide rather than failing or blocking
        Immersive.apply(activity.window)
    }
}
