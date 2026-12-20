package com.example

import com.example.util.UrlUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlUtilsTest {

    @Test
    fun `normalize adds https and trims spaces`() {
        val result = UrlUtils.normalize("   vumeto.live   ")
        assertTrue(result is UrlUtils.NormalizationResult.Success)
        assertEquals("https://vumeto.live/", (result as UrlUtils.NormalizationResult.Success).url)
    }

    @Test
    fun `normalize keeps http scheme and path`() {
        val result = UrlUtils.normalize("http://example.com/music?tab=top")
        assertTrue(result is UrlUtils.NormalizationResult.Success)
        assertEquals(
            "http://example.com/music?tab=top",
            (result as UrlUtils.NormalizationResult.Success).url
        )
    }

    @Test
    fun `normalize rejects unsupported scheme`() {
        val result = UrlUtils.normalize("javascript:alert(1)")
        assertTrue(result is UrlUtils.NormalizationResult.Error)
    }

    @Test
    fun `normalize rejects blank input`() {
        val result = UrlUtils.normalize("   ")
        assertTrue(result is UrlUtils.NormalizationResult.Error)
    }

    @Test
    fun `extractFirstUrl pulls link from shared text`() {
        val shared = "Listen to this track: https://music.ak1ra.de5.net/album/1!"
        assertEquals("https://music.ak1ra.de5.net/album/1", UrlUtils.extractFirstUrl(shared))
    }

    @Test
    fun `extractFirstUrl returns null for plain text`() {
        assertNull(UrlUtils.extractFirstUrl("just some random message without a url"))
    }

    @Test
    fun `resolveUrl handles protocol-relative paths, HTML entities, and spaces`() {
        assertEquals(
            "https://cdn.example.com/icon.png?a=1&b=2",
            UrlUtils.resolveUrl("https://example.com/app/", "//cdn.example.com/icon.png?a=1&amp;b=2")
        )
        assertEquals(
            "https://example.com/assets/my%20icon.png",
            UrlUtils.resolveUrl("https://example.com/app/index.html", "/assets/my icon.png#frag")
        )
        assertNull(UrlUtils.resolveUrl("https://example.com/", "javascript:void(0)"))
    }

    @Test
    fun `resolveIconUrl preserves raster data URIs and rejects svg data URIs`() {
        val pngDataUri = "data:image/png;base64,iVBORw0KGgo="
        assertEquals(pngDataUri, UrlUtils.resolveIconUrl("https://example.com/", pngDataUri))
        assertNull(UrlUtils.resolveIconUrl("https://example.com/", "data:image/svg+xml;base64,PHN2Zz4="))
    }

    @Test
    fun `faviconFallbackUrls upgrades http primary and includes standard fallbacks`() {
        val urls = UrlUtils.faviconFallbackUrls(
            siteUrl = "https://demo.example.com/home",
            faviconUrl = "http://cdn.example.com/logo.png?x=1&amp;y=2"
        )
        assertEquals("https://cdn.example.com/logo.png?x=1&y=2", urls[0])
        assertEquals("http://cdn.example.com/logo.png?x=1&y=2", urls[1])
        assertTrue(urls.contains("https://demo.example.com/apple-touch-icon.png"))
        assertTrue(urls.contains("https://demo.example.com/favicon.ico"))
        assertTrue(urls.any { it.contains("google.com/s2/favicons?domain=demo.example.com") })
        assertTrue(urls.any { it.contains("icons.duckduckgo.com/ip3/demo.example.com.ico") })
    }
}
