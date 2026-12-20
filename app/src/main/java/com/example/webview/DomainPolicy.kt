package com.example.webview

import java.net.URI

/**
 * Decides whether a navigation URL stays inside the site's WebView tab
 * or opens in the device's external browser.
 */
object DomainPolicy {

    enum class NavigationDecision {
        ALLOW_IN_WEBVIEW,
        OPEN_EXTERNAL_BROWSER,
        IGNORE_UNSUPPORTED
    }

    enum class ExternalNavigationAction {
        ALLOW_IN_WEBVIEW,
        OPEN_EXTERNAL_IMMEDIATELY,
        CONFIRM_EXTERNAL,
        BLOCK_SILENTLY
    }

    // Common embedded video, audio, CDN, and SSO/auth domains that streaming & media apps rely on
    private val EMBEDDED_PLAYER_DOMAINS = setOf(
        // Video players & embeds
        "youtube.com",
        "youtube-nocookie.com",
        "youtu.be",
        "vimeo.com",
        "dailymotion.com",
        "dai.ly",
        "jwplatform.com",
        "jwpcdn.com",
        "cloudflarestream.com",
        "videodelivery.net",
        "b-cdn.net",
        "bunnycdn.com",
        "streamtape.com",
        "streamtape.to",
        "dood.to",
        "dood.watch",
        "dood.la",
        "doodstream.com",
        "d000d.com",
        "ds2play.com",
        "filemoon.sx",
        "filemoon.in",
        "vidplay.site",
        "vidplay.online",
        "megacloud.tv",
        "rabbitstream.net",
        "vidcloud9.com",
        "vidsrc.to",
        "vidsrc.me",
        "vidsrc.xyz",
        "vidsrc.cc",
        "vidsrc.in",
        "vidsrc.pm",
        "vidsrc.pro",
        "vidsrc.dev",
        "vidsrc.net",
        "vidsrc.icu",
        "vidsrc.vip",
        "vidsrc.nl",
        "vidlink.pro",
        "vidfast.pro",
        "vidjoy.pro",
        "videasy.net",
        "vidbinge.com",
        "vidzee.wtf",
        "autoembed.co",
        "autoembed.cc",
        "2embed.cc",
        "2embed.skin",
        "multiembed.mov",
        "superembed.stream",
        "smashystream.com",
        "moviesapi.club",
        "rivestream.live",
        "111movies.com",
        "pstream.org",
        "xprime.tv",
        "vsembed.ru",
        "embed.su",
        "mixdrop.co",
        "mixdrop.to",
        "streamwish.to",
        "streamwish.com",
        "wishembed.pro",
        "voe.sx",
        "vidmoly.to",
        "vidmoly.me",
        "dropload.io",
        "supervideo.tv",
        "supervideo.cc",
        "hglink.to",
        "lulustream.com",
        "luluvdo.com",
        "pixeldrain.com",
        "mp4upload.com",
        "ok.ru",
        "vk.com",
        // Audio / music embeds
        "soundcloud.com",
        "spotify.com",
        "bandcamp.com",
        "audiomack.com",
        "deezer.com",
        // Player verification & sign-in flows
        "challenges.cloudflare.com",
        "recaptcha.net",
        "hcaptcha.com",
        "accounts.google.com",
        "gstatic.com",
        "googleapis.com",
        "googleusercontent.com"
    )

    // Multi-label public suffixes we encounter often so registrable-domain matching stays accurate
    private val MULTI_LABEL_TLDS = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "com.au", "net.au", "org.au",
        "co.jp", "co.kr", "co.in", "co.nz", "co.za",
        "com.br", "com.mx", "com.tr", "com.ar",
        "de5.net", "eu.org", "github.io", "pages.dev", "vercel.app", "netlify.app", "workers.dev"
    )

    fun decide(
        siteHomeUrl: String,
        targetUrl: String,
        isMainFrame: Boolean
    ): NavigationDecision {
        val trimmed = targetUrl.trim()
        if (trimmed.isEmpty()) return NavigationDecision.IGNORE_UNSUPPORTED

        val lower = trimmed.lowercase()
        if (lower == "about:blank" || lower.startsWith("data:") || lower.startsWith("blob:")) {
            return NavigationDecision.ALLOW_IN_WEBVIEW
        }

        val scheme = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*):""").find(trimmed)?.groupValues?.get(1)?.lowercase()
            ?: return NavigationDecision.IGNORE_UNSUPPORTED
        if (scheme != "http" && scheme != "https") {
            return when (scheme) {
                "mailto", "tel", "sms", "geo", "market" -> NavigationDecision.OPEN_EXTERNAL_BROWSER
                else -> NavigationDecision.IGNORE_UNSUPPORTED
            }
        }

        // Subframes (iframes for embedded players, captions, scripts) should always stay inside the WebView
        if (!isMainFrame) {
            return NavigationDecision.ALLOW_IN_WEBVIEW
        }

        val targetHost = extractHost(trimmed) ?: return NavigationDecision.IGNORE_UNSUPPORTED
        val homeHost = extractHost(siteHomeUrl) ?: return NavigationDecision.ALLOW_IN_WEBVIEW

        if (isSameSiteOrSubdomain(homeHost, targetHost)) {
            return NavigationDecision.ALLOW_IN_WEBVIEW
        }

        if (isEmbeddedPlayerDomain(targetHost)) {
            return NavigationDecision.ALLOW_IN_WEBVIEW
        }

        return NavigationDecision.OPEN_EXTERNAL_BROWSER
    }

    fun classifyExternalAction(
        siteHomeUrl: String,
        targetUrl: String,
        isMainFrame: Boolean,
        hasGesture: Boolean,
        isRedirect: Boolean,
        blockAds: Boolean,
        blockPopups: Boolean,
        isBlockedAdOrTracker: Boolean
    ): ExternalNavigationAction {
        return when (decide(siteHomeUrl, targetUrl, isMainFrame)) {
            NavigationDecision.ALLOW_IN_WEBVIEW -> ExternalNavigationAction.ALLOW_IN_WEBVIEW
            NavigationDecision.IGNORE_UNSUPPORTED -> ExternalNavigationAction.BLOCK_SILENTLY
            NavigationDecision.OPEN_EXTERNAL_BROWSER -> {
                val scheme = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*):""")
                    .find(targetUrl.trim())
                    ?.groupValues?.get(1)
                    ?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    return if (hasGesture) {
                        ExternalNavigationAction.OPEN_EXTERNAL_IMMEDIATELY
                    } else {
                        ExternalNavigationAction.BLOCK_SILENTLY
                    }
                }
                if (blockAds && isBlockedAdOrTracker) {
                    return ExternalNavigationAction.BLOCK_SILENTLY
                }
                val targetHost = extractHost(targetUrl)
                val isRawIp = targetHost != null && SslErrorPolicy.isIpAddress(targetHost)
                if (blockPopups && (isRawIp || !hasGesture || isRedirect)) {
                    return ExternalNavigationAction.BLOCK_SILENTLY
                }
                if (blockPopups) {
                    ExternalNavigationAction.CONFIRM_EXTERNAL
                } else {
                    ExternalNavigationAction.OPEN_EXTERNAL_IMMEDIATELY
                }
            }
        }
    }

    private fun extractHost(url: String): String? {
        return try {
            URI(url).host?.lowercase()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            // Fallback for URLs containing unescaped hash characters
            val beforeFragment = url.substringBefore('#').substringBefore('?')
            runCatching { URI(beforeFragment).host?.lowercase()?.removePrefix("www.") }.getOrNull()
        }
    }

    internal fun isSameSiteOrSubdomain(homeHost: String, targetHost: String): Boolean {
        if (homeHost == targetHost) return true
        val homeRoot = registrableDomain(homeHost)
        val targetRoot = registrableDomain(targetHost)
        return homeRoot == targetRoot
    }

    internal fun isEmbeddedPlayerDomain(host: String): Boolean {
        return EMBEDDED_PLAYER_DOMAINS.any { allowed ->
            host == allowed || host.endsWith(".$allowed")
        }
    }

    internal fun registrableDomain(host: String): String {
        val clean = host.lowercase().trimEnd('.')
        val bare = clean.removeSurrounding("[", "]")
        if (IPV4_REGEX.matches(bare) || bare.contains(':')) {
            return clean
        }
        val parts = clean.split('.')
        if (parts.size <= 2) return clean
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (MULTI_LABEL_TLDS.contains(lastTwo) && parts.size >= 3) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private val IPV4_REGEX = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")
}
