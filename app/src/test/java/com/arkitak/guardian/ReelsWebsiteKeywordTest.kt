package com.arkitak.guardian

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.ScheduleRecurrence
import com.arkitak.guardian.data.ScheduleRuleEntity
import com.arkitak.guardian.data.ScheduleRuleType
import com.arkitak.guardian.keyword.KeywordBlocker
import com.arkitak.guardian.reels.ReelBlocker
import com.arkitak.guardian.website.DnsPacketCodec
import com.arkitak.guardian.website.WebsiteBlockerDetector
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReelsWebsiteKeywordTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        ReelBlocker.clearAllCooldowns()
        WebsiteBlockerDetector.clearAllCooldowns()
        KeywordBlocker.clearAllCooldowns()
        GuardianRepository.resetAllForTest(context)
    }

    @After
    fun tearDown() = runBlocking {
        ReelBlocker.clearAllCooldowns()
        WebsiteBlockerDetector.clearAllCooldowns()
        KeywordBlocker.clearAllCooldowns()
        GuardianRepository.resetAllForTest(context)
    }

    private fun nodeWithChild(
        pkg: String,
        childId: String = "",
        childText: String = "",
        editable: Boolean = false,
        password: Boolean = false
    ): AccessibilityNodeInfo {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = pkg }
        val child = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            if (childId.isNotBlank()) viewIdResourceName = childId
            if (childText.isNotBlank()) text = childText
            isEditable = editable
            isPassword = password
            if (editable) className = "android.widget.EditText"
        }
        shadowOf(root).addChild(child)
        return root
    }

    @Test
    fun reelsBlockerDetectsAcrossAllPlatformsAndRespectsIgInboxSetting() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()

        // Facebook Reels
        val fbRoot = nodeWithChild("com.facebook.katana", "com.facebook.katana:id/fb_reels_viewer")
        val fb = ReelBlocker.detectShortVideoSurface(context, "com.facebook.katana", "Main", fbRoot)
        assertTrue(fb.detected)
        assertEquals("Facebook", fb.platform)

        // Snapchat Spotlight
        val snapRoot = nodeWithChild("com.snapchat.android", "com.snapchat.android:id/spotlight_player")
        val snap = ReelBlocker.detectShortVideoSurface(context, "com.snapchat.android", "Main", snapRoot)
        assertTrue(snap.detected)
        assertEquals("Snapchat", snap.platform)

        // Browser Shorts URL
        val chromeShortsRoot = nodeWithChild("com.android.chrome", "com.android.chrome:id/url_bar", "https://m.youtube.com/shorts/xyz")
        val browserShorts = ReelBlocker.detectShortVideoSurface(context, "com.android.chrome", "ChromeActivity", chromeShortsRoot)
        assertTrue(browserShorts.detected)
        assertEquals("Browser", browserShorts.platform)

        // Instagram inbox preserved when reelsAllowIgInbox = true
        val igInbox = nodeWithChild("com.instagram.android", "com.instagram.android:id/reply_bar_container")
        assertFalse(ReelBlocker.detectShortVideoSurface(context, "com.instagram.android", "Main", igInbox).detected)

        // Disable YouTube Shorts -> allowed
        repo.dataStore.update { it[GuardianKeys.REELS_YOUTUBE_ENABLED] = false }
        val ytRoot = nodeWithChild("com.google.android.youtube", "com.google.android.youtube:id/reel_recycler")
        assertFalse(ReelBlocker.detectShortVideoSurface(context, "com.google.android.youtube", "Watch", ytRoot).detected)
    }

    @Test
    fun reelsBlockerDetectsDeepYouTubeShortsLithoAndAllTikTokVariantsWithoutBlockingNormalVideo() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()

        // 1. Deep YouTube Shorts Litho container (12 levels deep)
        val deepRoot = AccessibilityNodeInfo.obtain().apply { packageName = "com.google.android.youtube" }
        var cur = deepRoot
        repeat(12) { idx ->
            val wrapper = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.google.android.youtube"
                className = "android.widget.FrameLayout"
                viewIdResourceName = "com.google.android.youtube:id/litho_container_$idx"
            }
            shadowOf(cur).addChild(wrapper)
            cur = wrapper
        }
        val shortsLeaf = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            viewIdResourceName = "com.google.android.youtube:id/reel_player_page_container"
        }
        shadowOf(cur).addChild(shortsLeaf)
        val ytDeepResult = ReelBlocker.detectShortVideoSurface(context, "com.google.android.youtube", "Main", deepRoot)
        assertTrue(ytDeepResult.detected)
        assertEquals("YouTube", ytDeepResult.platform)

        // 2. YouTube Shorts detected by selected Shorts bottom nav tab + ReVanced package
        val revancedRoot = AccessibilityNodeInfo.obtain().apply { packageName = "app.revanced.android.youtube" }
        val shortsTab = AccessibilityNodeInfo.obtain().apply {
            packageName = "app.revanced.android.youtube"
            contentDescription = "Shorts"
            isSelected = true
        }
        shadowOf(revancedRoot).addChild(shortsTab)
        assertTrue(ReelBlocker.detectShortVideoSurface(context, "app.revanced.android.youtube", "Main", revancedRoot).detected)

        // 3. YouTube Shorts player semantic cues ("Remix" + "Subscribe") without known viewId
        val semanticShorts = AccessibilityNodeInfo.obtain().apply { packageName = "com.google.android.youtube" }
        shadowOf(semanticShorts).addChild(AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            contentDescription = "Remix"
        })
        shadowOf(semanticShorts).addChild(AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            text = "Subscribe"
        })
        assertTrue(ReelBlocker.detectShortVideoSurface(context, "com.google.android.youtube", "Watch", semanticShorts).detected)

        // 4. Regular YouTube landscape/watch player must NOT be false-blocked even if Remix/Subscribe appear
        val regularVideo = AccessibilityNodeInfo.obtain().apply { packageName = "com.google.android.youtube" }
        shadowOf(regularVideo).addChild(AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            viewIdResourceName = "com.google.android.youtube:id/watch_player"
        })
        shadowOf(regularVideo).addChild(AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            contentDescription = "Remix"
        })
        shadowOf(regularVideo).addChild(AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            text = "Subscribe"
        })
        assertFalse(ReelBlocker.detectShortVideoSurface(context, "com.google.android.youtube", "Watch", regularVideo).detected)

        // 5. All TikTok packages (global, Asia/trill, aweme)
        listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.ss.android.ugc.aweme").forEach { pkg ->
            val ttRes = ReelBlocker.detectShortVideoSurface(context, pkg, "MainActivity", null)
            assertTrue("Expected TikTok detection for $pkg", ttRes.detected)
            assertEquals("TikTok", ttRes.platform)
        }
    }

    @Test
    fun websiteBlockerAndDnsCodecHandleSubdomainsAllowlistAndNxDomain() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()

        assertEquals("sub.example.com", WebsiteBlockerDetector.extractHost("https://www.sub.example.com:8443/feed?x=1"))

        repo.addWebsiteRule("gambling-test.org", category = "gambling", isAllowlist = false)
        assertTrue(WebsiteBlockerDetector.evaluateUrl(context, "https://m.gambling-test.org/play").blocked)

        // Explicit allowlist overrides blocked parent domain
        repo.addWebsiteRule("safe.gambling-test.org", category = "custom", isAllowlist = true)
        assertFalse(WebsiteBlockerDetector.evaluateUrl(context, "https://safe.gambling-test.org/info").blocked)

        // Build RFC-1035 DNS query for m.gambling-test.org
        val dnsQuery = buildDnsQueryBytes("m.gambling-test.org")
        val parsed = DnsPacketCodec.extractDnsQueryDomain(dnsQuery)
        assertNotNull(parsed)
        assertEquals("m.gambling-test.org", parsed!!.domain)
        assertTrue(
            DnsPacketCodec.isDomainBlocked(
                parsed.domain,
                repo.getCachedBlockedDomains(),
                repo.getCachedAllowlistedDomains()
            )
        )
        assertFalse(
            DnsPacketCodec.isDomainBlocked(
                "safe.gambling-test.org",
                repo.getCachedBlockedDomains(),
                repo.getCachedAllowlistedDomains()
            )
        )

        val nx = DnsPacketCodec.buildNxDomainResponse(dnsQuery)
        assertEquals(0x80, nx[2].toInt() and 0x80) // QR = 1 response
        assertEquals(3, nx[3].toInt() and 0x0F)    // RCODE = 3 NXDOMAIN
    }

    @Test
    fun keywordBlockerEnforcesWordBoundariesAndScansBrowserEditableNodes() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.addKeyword("casino")
        repo.addKeyword("betting site")

        val keywords = repo.getCachedBlockedKeywords()
        assertEquals("casino", KeywordBlocker.matchKeyword("best online casino bonus", keywords))
        assertEquals("betting site", KeywordBlocker.matchKeyword("open betting site now", keywords))
        // Should not false-match partial substring inside unrelated word
        assertNull(KeywordBlocker.matchKeyword("cassinoia", keywords))

        val chromeRoot = nodeWithChild("com.android.chrome", "com.android.chrome:id/url_bar", "casino free spins", editable = true)
        val match = KeywordBlocker.detectBlockedKeyword(context, "com.android.chrome", chromeRoot)
        assertTrue(match.matched)
        assertEquals("casino", match.keyword)

        val passwordRoot = nodeWithChild(
            pkg = "com.android.chrome",
            childId = "com.android.chrome:id/password_input",
            childText = "casino secret passphrase",
            editable = true,
            password = true
        )
        assertFalse(KeywordBlocker.detectBlockedKeyword(context, "com.android.chrome", passwordRoot).matched)
    }

    @Test
    fun reelsBlockerHonorsDailyLimitAllowanceAndCheatSchedule() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()
        val now = 1_760_000_000_000L

        repo.dataStore.update { it[GuardianKeys.REELS_DAILY_LIMIT] = 2 }
        repo.dataStore.incrementTodayCounter("reels_allowance_used", 1, now)

        val fbRoot = nodeWithChild("com.facebook.katana", "com.facebook.katana:id/fb_reels_viewer")
        // Used = 1 < limit = 2 -> consumes second allowance and permits view
        val first = ReelBlocker.detectShortVideoSurface(context, "com.facebook.katana", "Main", fbRoot, now)
        assertFalse(first.detected)
        assertEquals(2, repo.dataStore.getTodayCounter("reels_allowance_used", now))

        // Allowance exhausted (2 >= 2) -> intercepted
        val second = ReelBlocker.detectShortVideoSurface(context, "com.facebook.katana", "Main", fbRoot, now + 20_000L)
        assertTrue(second.detected)
        assertEquals("Facebook", second.platform)

        // Active REELS CHEAT schedule exempts short video even after limit exhausted
        repo.upsertScheduleRule(
            ScheduleRuleEntity(
                id = "reels-cheat-1",
                title = "Reels Break",
                domainType = "REELS",
                ruleType = ScheduleRuleType.CHEAT.name,
                recurrence = ScheduleRecurrence.ALWAYS.name,
                isEnabled = true
            )
        )
        assertFalse(ReelBlocker.detectShortVideoSurface(context, "com.facebook.katana", "Main", fbRoot, now + 25_000L).detected)
    }

    private fun buildDnsQueryBytes(domain: String): ByteArray {
        val out = ByteArrayOutputStream()
        // Header (12 bytes): ID=0x1234, RD=1 (0x0100), QDCOUNT=1
        out.write(byteArrayOf(0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        for (label in domain.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0) // root terminator
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01)) // QTYPE=A, QCLASS=IN
        return out.toByteArray()
    }
}
