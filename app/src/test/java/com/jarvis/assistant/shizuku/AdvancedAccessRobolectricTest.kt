package com.jarvis.assistant.shizuku

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.R
import com.jarvis.assistant.ui.permission.AdvancedAccessActivity
import com.jarvis.assistant.ui.permission.PermissionActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdvancedAccessRobolectricTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShizukuCoordinator.resetForTest(context)
        ShizukuPermissionManager.store(context).clearAllForTest()
    }

    @After
    fun tearDown() {
        ShizukuPermissionManager.store(context).clearAllForTest()
        ShizukuCoordinator.resetForTest(context)
    }

    @Test
    fun permissionActivity_placesAdvancedAccessCardAtVeryEndWithExactDescription() {
        val activity = Robolectric.buildActivity(PermissionActivity::class.java).setup().get()
        val scroll = (activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup)
            .getChildAt(0) as NestedScrollView
        val column = scroll.getChildAt(0) as LinearLayout

        // find the injected extra section directly after cardAccessibilityPermission
        val a11yIndex = (0 until column.childCount).first { column.getChildAt(it).id == R.id.cardAccessibilityPermission }
        val extraSection = column.getChildAt(a11yIndex + 1) as LinearLayout

        // Last child is the info note; the card right before it must be Advanced Access
        val lastCard = extraSection.getChildAt(extraSection.childCount - 2) as LinearLayout
        val texts = collectTextViews(lastCard).map { it.text.toString() }

        assertTrue("Advanced Access heading must be present at end card: $texts", texts.any { it == "Advanced Access" })
        assertTrue(
            "Exact description must match requirement: $texts",
            texts.any { it == "Optional: Advanced Android System Control through Wireless ADB Pairing and Shizuku." }
        )
    }

    @Test
    fun advancedAccessActivity_rendersAllStatesAndPendingAppDashboard() {
        val controller = Robolectric.buildActivity(AdvancedAccessActivity::class.java).setup()
        val activity = controller.get()

        val tvState = activity.findViewById<TextView>(R.id.tvConnectionState)
        val tvEmpty = activity.findViewById<TextView>(R.id.tvEmptyRequests)
        val container = activity.findViewById<LinearLayout>(R.id.containerAppRequests)

        assertEquals("Not Connected", tvState.text.toString())
        assertEquals(View.VISIBLE, tvEmpty.visibility)
        assertEquals("No pending Shizuku access requests", tvEmpty.text.toString())
        assertEquals(0, container.childCount)

        ShizukuCoordinator.transitionForTest(ShizukuConnectionState.PAIRED, "Paired, start server next")
        Robolectric.flushForegroundThreadScheduler()
        assertEquals("Paired", tvState.text.toString())

        ShizukuPermissionManager.onIncomingPermissionRequest(
            context = context,
            uid = 10411,
            pid = 4001,
            requestCode = 9,
            packageName = "com.termux",
            appLabel = "Termux"
        )
        Robolectric.flushForegroundThreadScheduler()

        assertEquals(View.GONE, tvEmpty.visibility)
        assertEquals(1, container.childCount)
        val rowTexts = collectTextViews(container.getChildAt(0)).map { it.text.toString() }
        assertTrue(rowTexts.any { it == "Termux" })
        assertTrue(rowTexts.any { it.contains("com.termux") && it.contains("10411") })
    }

    @Test
    fun setupActivity_placesAdvancedAccessCardAtVeryEnd() {
        val controller = Robolectric.buildActivity(com.jarvis.assistant.ui.setup.SetupActivity::class.java).setup()
        val activity = controller.get()
        activity.showPermissionScreenForTest()
        Robolectric.flushForegroundThreadScheduler()

        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val allTexts = collectTextViews(root).map { it.text.toString() }
        assertTrue("SetupActivity must render ADVANCED ACCESS card: $allTexts", allTexts.any { it == "ADVANCED ACCESS" })
        assertTrue(
            "SetupActivity must include exact description: $allTexts",
            allTexts.any { it == "Optional: Advanced Android System Control through Wireless ADB Pairing and Shizuku." }
        )
        assertEquals("ADVANCED ACCESS", allTexts.lastOrNull { it == "ADVANCED ACCESS" || it == "TERMUX: LINK CHECK" })
    }

    @Test
    fun shizukuStarter_buildLaunchCommandIncludesSessionDetachment() {
        val cmd = com.jarvis.assistant.shizuku.server.ShizukuStarter.buildLaunchCommand(context)
        assertTrue(cmd.contains("trap '' HUP"))
        assertTrue(cmd.contains("exec setsid"))
        assertTrue(cmd.contains("exec nohup"))
        assertTrue(cmd.contains("--nice-name=shizuku_server"))
        assertTrue(cmd.contains("ArkitakShizukuServerMain"))
        assertTrue(cmd.endsWith("echo LAUNCHED"))
    }

    private fun collectTextViews(root: View): List<TextView> {
        val out = mutableListOf<TextView>()
        if (root is TextView) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                out.addAll(collectTextViews(root.getChildAt(i)))
            }
        }
        return out
    }
}
