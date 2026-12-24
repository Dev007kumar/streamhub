package com.example

import com.example.adblock.AdBlockEngine
import com.example.adblock.AdBlockStatistics
import com.example.adblock.BlockCategory
import com.example.adblock.CosmeticFilter
import com.example.adblock.DomainAllowlistManager
import com.example.adblock.FilterListDescriptor
import com.example.adblock.FilterListManager
import com.example.adblock.FilterRuleParser
import com.example.adblock.PopupBlocker
import com.example.adblock.PrivacyLevel
import com.example.adblock.RedirectProtection
import com.example.adblock.ResourceKind
import com.example.adblock.TrackingProtection
import com.example.adblock.VideoAdFilter
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdBlockEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun filterRuleParserHandlesEasyListHostsExceptionsAndSafeCosmetics() {
        val sample = """
            ! EasyList sample comment
            [Adblock Plus 2.0]
            ||doubleclick.net^
            ||tracker.example.net^${'$'}third-party,script
            @@||safe.doubleclick.net^
            0.0.0.0 banner.badads.org
            ##.adsbygoogle
            example.com##.site-promo-box
            example.com#@#.site-promo-box
            ##.ad
            ##[class*="ad"]
            ##div
        """.trimIndent()

        val parsed = FilterRuleParser.parse(sample, sourceName = "test", defaultCategory = BlockCategory.ADS)

        assertTrue(parsed.blockedDomains.containsKey("doubleclick.net"))
        assertTrue(parsed.blockedDomains.containsKey("banner.badads.org"))
        val trackerRule = parsed.blockedDomains["tracker.example.net"]
        assertTrue(trackerRule != null && trackerRule.thirdPartyOnly)
        assertTrue(trackerRule!!.resourceTypes.contains(ResourceKind.SCRIPT))
        assertTrue(parsed.allowedDomains.contains("safe.doubleclick.net"))
        assertTrue(parsed.globalCosmeticSelectors.contains(".adsbygoogle"))
        // Generic unsafe selectors must be rejected to avoid false positives
        assertFalse(parsed.globalCosmeticSelectors.contains(".ad"))
        assertFalse(parsed.globalCosmeticSelectors.contains("[class*=\"ad\"]"))
        assertFalse(parsed.globalCosmeticSelectors.contains("div"))
        assertTrue(parsed.domainCosmeticSelectors["example.com"]?.contains(".site-promo-box") == true)
        assertTrue(parsed.cosmeticExceptions["example.com"]?.contains(".site-promo-box") == true)
    }

    @Test
    fun networkBlockingRespectsAllowlistCustomRulesAndCriticalAuthPaymentHosts() = runTest {
        val dir = tempFolder.newFolder("adblock_net")
        val engine = AdBlockEngine(dir, OkHttpClient())
        engine.loadCachedState()

        // Ad-heavy third-party requests are blocked
        val adDecision = engine.evaluateSubResource(
            requestUrl = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            pageUrl = "https://news-example.org/article/1"
        )
        assertTrue(adDecision.blocked)
        assertEquals(BlockCategory.ADS, adDecision.category)

        // First-party assets are preserved
        val firstParty = engine.evaluateSubResource(
            requestUrl = "https://news-example.org/assets/main.js",
            pageUrl = "https://news-example.org/article/1"
        )
        assertFalse(firstParty.blocked)

        // Login, banking & payment gateways are protected
        assertFalse(
            engine.evaluateSubResource(
                requestUrl = "https://accounts.google.com/gsi/client",
                pageUrl = "https://shop-example.org/login"
            ).blocked
        )
        assertFalse(
            engine.evaluateSubResource(
                requestUrl = "https://js.stripe.com/v3/",
                pageUrl = "https://shop-example.org/checkout"
            ).blocked
        )

        // Custom user blocklist works immediately
        assertTrue(engine.addCustomRule("||custom-ads.example.org^"))
        assertTrue(
            engine.evaluateSubResource(
                requestUrl = "https://custom-ads.example.org/banner.js",
                pageUrl = "https://news-example.org/"
            ).blocked
        )

        // Site allowlist disables blocking for that domain
        engine.toggleSiteAllowlist("https://news-example.org/", true)
        assertFalse(
            engine.evaluateSubResource(
                requestUrl = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                pageUrl = "https://news-example.org/article/2"
            ).blocked
        )

        // Restoring protection re-enables blocking
        engine.restoreSiteProtection("https://news-example.org/")
        assertTrue(
            engine.evaluateSubResource(
                requestUrl = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                pageUrl = "https://news-example.org/article/3"
            ).blocked
        )
    }

    @Test
    fun temporaryDisableExpiresAndPersistsConfig() {
        val dir = tempFolder.newFolder("adblock_cfg")
        val manager = DomainAllowlistManager(dir)
        manager.temporarilyDisableSite("https://example.org", durationMs = 5_000L, nowMs = 1_000L)
        assertFalse(manager.isProtectionActiveForSite("https://example.org", nowMs = 2_000L))
        assertTrue(manager.isProtectionActiveForSite("https://example.org", nowMs = 7_000L))

        manager.setPrivacyLevel(PrivacyLevel.STRICT)
        manager.addCustomRule("badtracker.example.com")

        val reloaded = DomainAllowlistManager(dir)
        reloaded.load()
        assertEquals(PrivacyLevel.STRICT, reloaded.privacyLevel)
        assertTrue(reloaded.getCustomRules().contains("badtracker.example.com"))
    }

    @Test
    fun popupBlockerStopsAdsAndRepeatsButAllowsAuthPaymentAndSameSite() {
        val blocker = PopupBlocker()

        // Unsolicited automatic pop-up blocked
        assertFalse(
            blocker.evaluateWindowCreation(
                tabId = 1L,
                pageUrl = "https://stream.example.org/watch",
                targetUrl = "https://promo.other-site.org",
                isUserGesture = false,
                isDialog = false,
                blockPopupsEnabled = true,
                nowMs = 10_000L
            ).allow
        )

        // Known pop-under ad blocked even with click gesture
        assertFalse(
            blocker.evaluateWindowCreation(
                tabId = 1L,
                pageUrl = "https://stream.example.org/watch",
                targetUrl = "https://popads.net/click",
                isUserGesture = true,
                isDialog = false,
                blockPopupsEnabled = true,
                nowMs = 10_500L
            ).allow
        )

        // Legitimate OAuth & payment windows allowed with user gesture
        assertTrue(
            blocker.evaluateWindowCreation(
                tabId = 2L,
                pageUrl = "https://app.example.org/login",
                targetUrl = "https://accounts.google.com/o/oauth2/v2/auth",
                isUserGesture = true,
                isDialog = true,
                blockPopupsEnabled = true,
                nowMs = 11_000L
            ).allow
        )
        assertTrue(
            blocker.evaluateWindowCreation(
                tabId = 2L,
                pageUrl = "https://shop.example.org/pay",
                targetUrl = "https://checkout.stripe.com/c/pay/cs_test",
                isUserGesture = true,
                isDialog = false,
                blockPopupsEnabled = true,
                nowMs = 12_000L
            ).allow
        )

        // Same-site user-initiated window allowed
        assertTrue(
            blocker.evaluateWindowCreation(
                tabId = 2L,
                pageUrl = "https://bank.example.org/dashboard",
                targetUrl = "https://bank.example.org/statement",
                isUserGesture = true,
                isDialog = false,
                blockPopupsEnabled = true,
                nowMs = 13_000L
            ).allow
        )

        // Unsolicited APK download blocked
        assertFalse(
            blocker.evaluateAutoDownload(
                tabId = 3L,
                downloadUrl = "https://untrusted.example.net/update.apk",
                pageUrl = "https://stream.example.org",
                hasUserGesture = false,
                blockPopupsEnabled = true,
                nowMs = 15_000L
            ).allow
        )
    }

    @Test
    fun redirectProtectionBlocksAdDomainsAndRapidChainsPreservingAuth() {
        val rp = RedirectProtection()

        // Known ad redirector blocked
        assertTrue(
            rp.evaluate(
                tabId = 10L,
                siteHomeUrl = "https://stream.example.org/",
                targetUrl = "https://clickadu.com/r?id=123",
                isRedirect = true,
                hasUserGesture = false,
                blockRedirectsEnabled = true,
                nowMs = 1_000L
            ).block
        )

        // Rapid cross-site chain of 3 hops inside window blocked
        assertFalse(
            rp.evaluate(
                tabId = 11L,
                siteHomeUrl = "https://site.example.org/",
                targetUrl = "https://hop1.example.net/",
                isRedirect = true,
                hasUserGesture = false,
                blockRedirectsEnabled = true,
                nowMs = 2_000L
            ).block
        )
        assertFalse(
            rp.evaluate(
                tabId = 11L,
                siteHomeUrl = "https://site.example.org/",
                targetUrl = "https://hop2.example.net/",
                isRedirect = true,
                hasUserGesture = false,
                blockRedirectsEnabled = true,
                nowMs = 2_500L
            ).block
        )
        assertTrue(
            rp.evaluate(
                tabId = 11L,
                siteHomeUrl = "https://site.example.org/",
                targetUrl = "https://hop3.example.net/",
                isRedirect = true,
                hasUserGesture = false,
                blockRedirectsEnabled = true,
                nowMs = 2_900L
            ).block
        )

        // OAuth / PayPal redirect always preserved
        assertFalse(
            rp.evaluate(
                tabId = 11L,
                siteHomeUrl = "https://site.example.org/",
                targetUrl = "https://paypal.com/checkoutnow",
                isRedirect = true,
                hasUserGesture = false,
                blockRedirectsEnabled = true,
                nowMs = 3_000L
            ).block
        )
    }

    @Test
    fun videoAdFilterBlocksVastAndImaButPreservesHlsDashMp4AndDrm() {
        val vaf = VideoAdFilter()

        assertTrue(
            vaf.evaluate(
                requestUrl = "https://imasdk.googleapis.com/js/sdkloader/ima3.js",
                requestHost = "imasdk.googleapis.com",
                isThirdParty = true,
                enabled = true
            ).blocked
        )
        assertTrue(
            vaf.evaluate(
                requestUrl = "https://pubads.g.doubleclick.net/gampad/ads?sz=640x480",
                requestHost = "pubads.g.doubleclick.net",
                isThirdParty = true,
                enabled = true
            ).blocked
        )
        assertFalse(
            vaf.evaluate(
                requestUrl = "https://cdn.videohost.org/master.m3u8",
                requestHost = "cdn.videohost.org",
                isThirdParty = true,
                enabled = true
            ).blocked
        )
        assertFalse(
            vaf.evaluate(
                requestUrl = "https://cdn.videohost.org/manifest.mpd",
                requestHost = "cdn.videohost.org",
                isThirdParty = true,
                enabled = true
            ).blocked
        )
        assertFalse(
            vaf.evaluate(
                requestUrl = "https://cdn.videohost.org/movie_1080p.mp4",
                requestHost = "cdn.videohost.org",
                isThirdParty = true,
                enabled = true
            ).blocked
        )
        assertFalse(
            vaf.evaluate(
                requestUrl = "https://license.videohost.org/widevine/acquire",
                requestHost = "license.videohost.org",
                isThirdParty = true,
                enabled = true
            ).blocked
        )
    }

    @Test
    fun trackingProtectionDifferentiatesStandardAndStrictModes() {
        val tp = TrackingProtection()

        // Standard blocks known analytics & fingerprinting
        assertTrue(
            tp.evaluate(
                requestUrl = "https://www.google-analytics.com/analytics.js",
                requestHost = "google-analytics.com",
                pageHost = "blog.example.org",
                isThirdParty = true,
                resourceKind = ResourceKind.SCRIPT,
                privacyLevel = PrivacyLevel.STANDARD,
                blockTrackersEnabled = true
            ).blocked
        )
        assertEquals(
            BlockCategory.FINGERPRINT,
            tp.evaluate(
                requestUrl = "https://api.fpjs.io/v3/identify",
                requestHost = "api.fpjs.io",
                pageHost = "blog.example.org",
                isThirdParty = true,
                resourceKind = ResourceKind.XHR_FETCH,
                privacyLevel = PrivacyLevel.STANDARD,
                blockTrackersEnabled = true
            ).category
        )

        // Sentry allowed in STANDARD, blocked in STRICT
        assertFalse(
            tp.evaluate(
                requestUrl = "https://sentry.io/api/1/store/",
                requestHost = "sentry.io",
                pageHost = "blog.example.org",
                isThirdParty = true,
                resourceKind = ResourceKind.XHR_FETCH,
                privacyLevel = PrivacyLevel.STANDARD,
                blockTrackersEnabled = true
            ).blocked
        )
        assertTrue(
            tp.evaluate(
                requestUrl = "https://sentry.io/api/1/store/",
                requestHost = "sentry.io",
                pageHost = "blog.example.org",
                isThirdParty = true,
                resourceKind = ResourceKind.XHR_FETCH,
                privacyLevel = PrivacyLevel.STRICT,
                blockTrackersEnabled = true
            ).blocked
        )
    }

    @Test
    fun cosmeticFilterGeneratesScopedScriptWithoutGenericAdSelectorsOrJsBridge() {
        val cf = CosmeticFilter()
        val parsed = FilterRuleParser.parse(
            """
                example.org##.sponsored-sidebar-box
                example.org##.keep-me
                example.org#@#.keep-me
            """.trimIndent()
        )
        cf.updateFromBundle(parsed)

        val selectors = cf.resolveSelectorsForHost("https://example.org/watch")
        assertTrue(selectors.contains(".sponsored-sidebar-box"))
        assertFalse(selectors.contains(".keep-me"))
        assertFalse(selectors.contains(".ad"))

        val script = cf.buildScript("https://example.org/watch", blockCosmetic = true, blockPopups = true)
        assertTrue(script.contains("__streamhub_cosmetic_css"))
        assertTrue(script.contains("MutationObserver"))
        assertTrue(script.contains("__streamhubPopupGuard"))
        assertTrue(script.contains("__shLastCrossOpenTs"))
        assertTrue(script.contains("proto !== 'http:' && proto !== 'https:'"))
        assertTrue(script.contains("__shRawIpRe"))
        assertTrue(script.contains("adsterra"))
        assertTrue(script.contains("popads"))
        assertFalse(script.contains("addJavascriptInterface"))
    }

    @Test
    fun statisticsAndFilterListIntegrityChecksWorkAccurately() {
        val dir = tempFolder.newFolder("adblock_stats")
        val stats = AdBlockStatistics(dir)
        stats.record(BlockCategory.ADS, "news.example.org", "doubleclick.net", 46_080L)
        stats.record(BlockCategory.TRACKERS, "news.example.org", "google-analytics.com", 4_096L)
        stats.record(BlockCategory.POPUPS, "stream.example.org", "popads.net", 36_864L)
        stats.persist()

        val reloaded = AdBlockStatistics(dir)
        reloaded.load()
        val snap = reloaded.snapshotFlow.value
        assertEquals(3L, snap.totalBlocked)
        assertEquals(1L, snap.adsBlocked)
        assertEquals(1L, snap.trackersBlocked)
        assertEquals(1L, snap.popupsBlocked)
        assertEquals(87_040L, snap.estimatedBytesSaved)
        assertEquals(2L, reloaded.forSite("https://news.example.org").totalBlocked)

        val manager = FilterListManager(File(dir, "lists"), OkHttpClient())
        val httpDescriptor = FilterListDescriptor("bad", "Bad", "http://insecure.example.com/list.txt", BlockCategory.ADS, "")
        assertTrue(manager.validateDownloadedContent("||a.com^\n", httpDescriptor).isFailure)

        val httpsDescriptor = FilterListDescriptor("ok", "OK", "https://secure.example.com/list.txt", BlockCategory.ADS, "")
        assertTrue(manager.validateDownloadedContent("<!DOCTYPE html><html>error</html>", httpsDescriptor).isFailure)

        val validBody = (1..20).joinToString("\n") { "||adserver$it.example.org^" } + "\n! padding comment for realistic list size verification 0123456789"
        val validResult = manager.validateDownloadedContent(validBody, httpsDescriptor, minRules = 10)
        assertTrue(validResult.isSuccess)
        assertEquals(20, validResult.getOrThrow().third)
    }
}
