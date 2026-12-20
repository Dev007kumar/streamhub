package com.example

import com.example.webview.SslErrorPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SslErrorPolicyTest {

    @Test
    fun `third-party raw IP subresource SSL error does not blank active page`() {
        val decision = SslErrorPolicy.evaluate(
            failedUrl = "https://162.252.214.4/p",
            siteUrl = "https://vumeto.live/",
            activeWebViewUrl = "https://vumeto.live/#/anime",
            pendingMainFrameUrl = null
        )
        assertFalse(decision.showErrorScreen)
        assertTrue(decision.isUnexpectedRedirect)
        assertTrue(decision.isRawIpHost)
    }

    @Test
    fun `main-frame redirect to unverified raw IP shows redirect error screen`() {
        val decision = SslErrorPolicy.evaluate(
            failedUrl = "https://162.252.214.4/p",
            siteUrl = "https://vumeto.live/",
            activeWebViewUrl = "https://162.252.214.4/p",
            pendingMainFrameUrl = "https://162.252.214.4/p"
        )
        assertTrue(decision.showErrorScreen)
        assertTrue(decision.isUnexpectedRedirect)
        assertTrue(decision.isRawIpHost)
    }

    @Test
    fun `same-host static asset SSL error does not blank page`() {
        val decision = SslErrorPolicy.evaluate(
            failedUrl = "https://vumeto.live/assets/poster.webp",
            siteUrl = "https://vumeto.live/",
            activeWebViewUrl = "https://vumeto.live/",
            pendingMainFrameUrl = null
        )
        assertFalse(decision.showErrorScreen)
    }

    @Test
    fun `blocked ad or tracker SSL error is silenced`() {
        val decision = SslErrorPolicy.evaluate(
            failedUrl = "https://popads.net/script",
            siteUrl = "https://vumeto.live/",
            activeWebViewUrl = "https://popads.net/script",
            pendingMainFrameUrl = "https://popads.net/script",
            isBlockedAdOrTracker = true
        )
        assertFalse(decision.showErrorScreen)
    }

    @Test
    fun `initial load SSL error on saved site shows normal SSL error screen`() {
        val decision = SslErrorPolicy.evaluate(
            failedUrl = "https://vumeto.live/",
            siteUrl = "https://vumeto.live/",
            activeWebViewUrl = null,
            pendingMainFrameUrl = "https://vumeto.live/"
        )
        assertTrue(decision.showErrorScreen)
        assertFalse(decision.isUnexpectedRedirect)
        assertFalse(decision.isRawIpHost)
    }

    @Test
    fun `initial load SSL error on unrelated third-party host is ignored`() {
        val decision = SslErrorPolicy.evaluate(
            failedUrl = "https://162.252.214.4/p",
            siteUrl = "https://vumeto.live/",
            activeWebViewUrl = null,
            pendingMainFrameUrl = "https://vumeto.live/"
        )
        assertFalse(decision.showErrorScreen)
    }

    @Test
    fun `classifyErrorKind prioritizes specific certificate flags`() {
        assertEquals(
            SslErrorPolicy.ErrorKind.ID_MISMATCH,
            SslErrorPolicy.classifyErrorKind(
                hasUntrusted = true,
                hasIdMismatch = true,
                hasExpired = false,
                hasNotYetValid = false
            )
        )
        assertEquals(
            SslErrorPolicy.ErrorKind.EXPIRED,
            SslErrorPolicy.classifyErrorKind(
                hasUntrusted = true,
                hasIdMismatch = false,
                hasExpired = true,
                hasNotYetValid = false
            )
        )
        assertEquals(
            SslErrorPolicy.ErrorKind.UNTRUSTED,
            SslErrorPolicy.classifyErrorKind(
                hasUntrusted = true,
                hasIdMismatch = false,
                hasExpired = false,
                hasNotYetValid = false
            )
        )
        assertEquals(
            SslErrorPolicy.ErrorKind.INVALID,
            SslErrorPolicy.classifyErrorKind(
                hasUntrusted = false,
                hasIdMismatch = false,
                hasExpired = false,
                hasNotYetValid = false
            )
        )
    }
}
