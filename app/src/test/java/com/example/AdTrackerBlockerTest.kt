package com.example

import com.example.webview.AdTrackerBlocker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdTrackerBlockerTest {

    @Test
    fun blocksKnownAdAndTrackerDomains() {
        assertTrue(AdTrackerBlocker.shouldBlock("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "https://vumeto.live/"))
        assertTrue(AdTrackerBlocker.shouldBlock("https://cdn.popads.net/pop.js", "https://vumeto.live/"))
        assertTrue(AdTrackerBlocker.shouldBlock("https://www.google-analytics.com/analytics.js", "https://example.org/"))
        assertTrue(AdTrackerBlocker.shouldBlock("https://static.doubleclick.net/instream/ad_status.js", "https://example.org/"))
        assertTrue(AdTrackerBlocker.shouldBlock("https://connect.facebook.net/en_US/fbevents.js", "https://example.org/"))
    }

    @Test
    fun allowsFirstPartyAndRegularContentDomains() {
        assertFalse(AdTrackerBlocker.shouldBlock("https://vumeto.live/assets/player.js", "https://vumeto.live/"))
        assertFalse(AdTrackerBlocker.shouldBlock("https://cdn.vumeto.live/stream/master.m3u8", "https://vumeto.live/"))
        assertFalse(AdTrackerBlocker.shouldBlock("https://music.ak1ra.de5.net/api/tracks", "https://music.ak1ra.de5.net/"))
        assertFalse(AdTrackerBlocker.shouldBlock("https://image.tmdb.org/t/p/w500/poster.jpg", "https://vumeto.live/"))
        assertFalse(AdTrackerBlocker.shouldBlock("https://example.com/gtag/js", "https://example.com/"))
    }
}
