package com.example

import com.example.webview.AdTrackerBlocker
import com.example.webview.FilterListParser
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterListParserTest {

    @Test
    fun `parses hosts, plain domains, and uBlock rules cleanly`() {
        val sample = """
            ! Comment line
            [Adblock Plus 2.0]
            # Hosts comment
            0.0.0.0 ads.example.com
            127.0.0.1 tracker.example.net # inline comment
            0.0.0.0 localhost
            ||malicious-pop.org^
            ||sub-ad.network.io^${'$'}third-party
            @@||safe.malicious-pop.org^
            ||example.com/only-this-path/
            example.com##.banner
            plain-tracker.biz
        """.trimIndent()

        val parsed = FilterListParser.parse(listOf(sample))
        assertTrue(parsed.blockedDomains.contains("ads.example.com"))
        assertTrue(parsed.blockedDomains.contains("tracker.example.net"))
        assertTrue(parsed.blockedDomains.contains("malicious-pop.org"))
        assertTrue(parsed.blockedDomains.contains("sub-ad.network.io"))
        assertTrue(parsed.blockedDomains.contains("plain-tracker.biz"))
        assertTrue(parsed.allowedDomains.contains("safe.malicious-pop.org"))

        // Skipped entries
        assertFalse(parsed.blockedDomains.contains("localhost"))
        assertFalse(parsed.blockedDomains.contains("example.com"))
    }

    @Test
    fun `allowlist overrides dynamic block rules in AdTrackerBlocker`() {
        AdTrackerBlocker.updateDynamicRules(
            blocked = setOf("bad-example.test"),
            allowed = setOf("ok.bad-example.test")
        )
        try {
            assertTrue(AdTrackerBlocker.shouldBlock("https://bad-example.test/ad.js", "https://vumeto.live/"))
            assertFalse(AdTrackerBlocker.shouldBlock("https://ok.bad-example.test/app.js", "https://vumeto.live/"))
        } finally {
            AdTrackerBlocker.updateDynamicRules(emptySet(), emptySet())
        }
    }
}
