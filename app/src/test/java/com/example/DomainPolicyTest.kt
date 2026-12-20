package com.example

import com.example.webview.DomainPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class DomainPolicyTest {

    @Test
    fun `same domain and hash SPA routes stay in WebView`() {
        assertEquals(
            DomainPolicy.NavigationDecision.ALLOW_IN_WEBVIEW,
            DomainPolicy.decide("https://vumeto.live/", "https://vumeto.live/#/anime", true)
        )
        assertEquals(
            DomainPolicy.NavigationDecision.ALLOW_IN_WEBVIEW,
            DomainPolicy.decide("https://vumeto.live/", "https://cdn.vumeto.live/stream", true)
        )
    }

    @Test
    fun `multi label suffix matches only same site`() {
        assertEquals(
            DomainPolicy.NavigationDecision.ALLOW_IN_WEBVIEW,
            DomainPolicy.decide("https://music.ak1ra.de5.net/", "https://api.ak1ra.de5.net/v1", true)
        )
        assertEquals(
            DomainPolicy.NavigationDecision.OPEN_EXTERNAL_BROWSER,
            DomainPolicy.decide("https://music.ak1ra.de5.net/", "https://other.de5.net/", true)
        )
    }

    @Test
    fun `embedded players stay inside WebView`() {
        assertEquals(
            DomainPolicy.NavigationDecision.ALLOW_IN_WEBVIEW,
            DomainPolicy.decide("https://vumeto.live/", "https://www.youtube-nocookie.com/embed/abc", true)
        )
        assertEquals(
            DomainPolicy.NavigationDecision.ALLOW_IN_WEBVIEW,
            DomainPolicy.decide("https://vumeto.live/", "https://random-cdn.example/player", false)
        )
    }

    @Test
    fun `unrelated external links open in external browser`() {
        assertEquals(
            DomainPolicy.NavigationDecision.OPEN_EXTERNAL_BROWSER,
            DomainPolicy.decide("https://vumeto.live/", "https://twitter.com/someaccount", true)
        )
    }

    @Test
    fun `unrelated IPv4 addresses do not match by last two octets`() {
        assertEquals(
            DomainPolicy.NavigationDecision.OPEN_EXTERNAL_BROWSER,
            DomainPolicy.decide("https://10.0.214.4/", "https://162.252.214.4/p", true)
        )
    }

    @Test
    fun `modern embedded player domains stay inside WebView`() {
        assertEquals(
            DomainPolicy.ExternalNavigationAction.ALLOW_IN_WEBVIEW,
            DomainPolicy.classifyExternalAction(
                siteHomeUrl = "https://vumeto.live/",
                targetUrl = "https://player.videasy.net/tv/1396/1/1",
                isMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                blockAds = true,
                blockPopups = true,
                isBlockedAdOrTracker = false
            )
        )
    }

    @Test
    fun `ad, raw IP, and automatic cross-domain redirects are blocked silently`() {
        assertEquals(
            DomainPolicy.ExternalNavigationAction.BLOCK_SILENTLY,
            DomainPolicy.classifyExternalAction(
                siteHomeUrl = "https://vumeto.live/",
                targetUrl = "https://162.252.214.4/p",
                isMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                blockAds = true,
                blockPopups = true,
                isBlockedAdOrTracker = false
            )
        )
        assertEquals(
            DomainPolicy.ExternalNavigationAction.BLOCK_SILENTLY,
            DomainPolicy.classifyExternalAction(
                siteHomeUrl = "https://vumeto.live/",
                targetUrl = "https://popads.net/click",
                isMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                blockAds = true,
                blockPopups = true,
                isBlockedAdOrTracker = true
            )
        )
        assertEquals(
            DomainPolicy.ExternalNavigationAction.BLOCK_SILENTLY,
            DomainPolicy.classifyExternalAction(
                siteHomeUrl = "https://vumeto.live/",
                targetUrl = "https://random-redirect.example/offer",
                isMainFrame = true,
                hasGesture = false,
                isRedirect = true,
                blockAds = true,
                blockPopups = true,
                isBlockedAdOrTracker = false
            )
        )
    }

    @Test
    fun `user tapped unknown external link asks via confirmation when blockPopups enabled`() {
        assertEquals(
            DomainPolicy.ExternalNavigationAction.CONFIRM_EXTERNAL,
            DomainPolicy.classifyExternalAction(
                siteHomeUrl = "https://vumeto.live/",
                targetUrl = "https://unknown-mirror.example/page",
                isMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                blockAds = true,
                blockPopups = true,
                isBlockedAdOrTracker = false
            )
        )
        assertEquals(
            DomainPolicy.ExternalNavigationAction.OPEN_EXTERNAL_IMMEDIATELY,
            DomainPolicy.classifyExternalAction(
                siteHomeUrl = "https://vumeto.live/",
                targetUrl = "https://twitter.com/someaccount",
                isMainFrame = true,
                hasGesture = true,
                isRedirect = false,
                blockAds = false,
                blockPopups = false,
                isBlockedAdOrTracker = false
            )
        )
    }
}
