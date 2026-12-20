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
}
