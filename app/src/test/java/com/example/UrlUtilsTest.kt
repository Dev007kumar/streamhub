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
}
