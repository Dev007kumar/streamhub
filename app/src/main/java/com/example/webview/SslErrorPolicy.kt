package com.example.webview

import java.net.URI

/**
 * Pure policy helper that classifies SSL errors in WebView so third-party, ad/tracker,
 * and static subresource failures are cancelled silently without blanking the loaded page,
 * while genuine main-frame certificate errors surface a clear error screen with safe recovery.
 */
object SslErrorPolicy {

    enum class ErrorKind {
        EXPIRED,
        NOT_YET_VALID,
        ID_MISMATCH,
        UNTRUSTED,
        INVALID
    }

    data class Decision(
        val showErrorScreen: Boolean,
        val isUnexpectedRedirect: Boolean,
        val isRawIpHost: Boolean
    )

    private val STATIC_ASSET_EXTENSIONS = setOf(
        "js", "mjs", "css", "map", "json", "xml",
        "png", "jpg", "jpeg", "webp", "gif", "svg", "ico", "avif", "bmp",
        "woff", "woff2", "ttf", "otf", "eot",
        "mp4", "webm", "m3u8", "mpd", "ts", "m4s", "mp3", "m4a", "aac", "ogg", "opus", "wav", "vtt", "srt"
    )

    private val IPV4_REGEX = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")

    /**
     * Evaluates whether an SSL error for [failedUrl] should replace the page with the error screen.
     * Note: callers must ALWAYS call `handler.cancel()` regardless of the returned decision.
     */
    fun evaluate(
        failedUrl: String?,
        siteUrl: String,
        activeWebViewUrl: String?,
        pendingMainFrameUrl: String?,
        isBlockedAdOrTracker: Boolean = false
    ): Decision {
        val target = failedUrl?.trim().orEmpty()
        if (target.isEmpty() || isBlockedAdOrTracker) {
            return Decision(showErrorScreen = false, isUnexpectedRedirect = false, isRawIpHost = false)
        }

        val targetHost = extractHost(target)
        val siteHost = extractHost(siteUrl)
        val isRawIp = targetHost != null && isIpAddress(targetHost)
        val isSameSite = targetHost != null && siteHost != null &&
            DomainPolicy.isSameSiteOrSubdomain(siteHost, targetHost)
        val isUnexpectedRedirect = targetHost != null && siteHost != null &&
            !isSameSite && !DomainPolicy.isEmbeddedPlayerDomain(targetHost)

        // Never blank out the whole page for a broken static asset/image/script/media subresource
        // unless it is literally the pending top-level navigation target.
        val matchesPendingExact = pendingMainFrameUrl != null && isSamePageTarget(target, pendingMainFrameUrl)
        if (isLikelyStaticSubresource(target) && !matchesPendingExact) {
            return Decision(showErrorScreen = false, isUnexpectedRedirect = isUnexpectedRedirect, isRawIpHost = isRawIp)
        }

        if (matchesPendingExact) {
            return Decision(showErrorScreen = true, isUnexpectedRedirect = isUnexpectedRedirect, isRawIpHost = isRawIp)
        }

        val activeClean = activeWebViewUrl?.trim().orEmpty()
        val hasActivePage = activeClean.isNotEmpty() && !activeClean.equals("about:blank", ignoreCase = true)

        // During initial load before WebView commits a URL, treat errors for the saved site
        // (or a matching pending host) as main-frame errors; ignore unrelated third-party requests.
        if (!hasActivePage) {
            val matchesPendingHost = pendingMainFrameUrl != null && isSameHost(target, pendingMainFrameUrl)
            val show = isSameSite || matchesPendingHost
            return Decision(showErrorScreen = show, isUnexpectedRedirect = isUnexpectedRedirect, isRawIpHost = isRawIp)
        }

        // If a page is already loaded/loading, only show the error screen when the failing URL
        // matches the active main-frame page target (not an unrelated iframe/pixel/beacon).
        val matchesActiveTarget = isSamePageTarget(target, activeClean)
        val show = matchesActiveTarget && (isSameSite || !isLikelyAdSubframe(target, activeClean))
        return Decision(showErrorScreen = show, isUnexpectedRedirect = isUnexpectedRedirect, isRawIpHost = isRawIp)
    }

    /**
     * Maps Android SslError bitmask flags (`hasError`) to the most specific human-readable kind.
     */
    fun classifyErrorKind(
        hasUntrusted: Boolean,
        hasIdMismatch: Boolean,
        hasExpired: Boolean,
        hasNotYetValid: Boolean
    ): ErrorKind = when {
        hasIdMismatch -> ErrorKind.ID_MISMATCH
        hasExpired -> ErrorKind.EXPIRED
        hasNotYetValid -> ErrorKind.NOT_YET_VALID
        hasUntrusted -> ErrorKind.UNTRUSTED
        else -> ErrorKind.INVALID
    }

    fun isIpAddress(host: String): Boolean {
        val clean = host.trim().removeSurrounding("[", "]")
        return IPV4_REGEX.matches(clean) || clean.contains(':')
    }

    fun isLikelyStaticSubresource(url: String): Boolean {
        val path = runCatching { URI(url).rawPath }.getOrNull()
            ?: url.substringBefore('#').substringBefore('?')
        val lastSegment = path.substringAfterLast('/', "")
        val ext = lastSegment.substringAfterLast('.', "").lowercase()
        return ext.isNotEmpty() && ext in STATIC_ASSET_EXTENSIONS
    }

    fun isSameHost(urlA: String?, urlB: String?): Boolean {
        val hostA = extractHost(urlA) ?: return false
        val hostB = extractHost(urlB) ?: return false
        return hostA == hostB
    }

    fun isSamePageTarget(urlA: String?, urlB: String?): Boolean {
        val uriA = safeUri(urlA) ?: return false
        val uriB = safeUri(urlB) ?: return false
        val hostA = uriA.host?.lowercase()?.removePrefix("www.") ?: return false
        val hostB = uriB.host?.lowercase()?.removePrefix("www.") ?: return false
        if (hostA != hostB) return false
        val pathA = uriA.rawPath.orEmpty().trimEnd('/')
        val pathB = uriB.rawPath.orEmpty().trimEnd('/')
        return pathA == pathB
    }

    private fun isLikelyAdSubframe(failedUrl: String, activeUrl: String): Boolean {
        val host = extractHost(failedUrl) ?: return false
        val activeHost = extractHost(activeUrl) ?: return false
        return host != activeHost && isIpAddress(host)
    }

    private fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return safeUri(url)?.host?.lowercase()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }

    private fun safeUri(url: String?): URI? {
        if (url.isNullOrBlank()) return null
        return runCatching { URI(url.trim()) }.getOrElse {
            val trimmed = url.trim().substringBefore('#').substringBefore('?')
            runCatching { URI(trimmed) }.getOrNull()
        }
    }
}
