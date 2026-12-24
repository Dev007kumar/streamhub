package com.example.adblock

/**
 * Filters third-party video advertising requests (VAST, VMAP, Google IMA, outstream ad players,
 * ad tracking beacons) while strictly preserving HLS (.m3u8), DASH (.mpd), progressive video
 * streams, captions, and legitimate player functionality. Never attempts to bypass DRM.
 */
class VideoAdFilter {

    private val videoAdDomains: Set<String> = setOf(
        "imasdk.googleapis.com",
        "pubads.g.doubleclick.net",
        "securepubads.g.doubleclick.net",
        "video-ad-stats.googlesyndication.com",
        "googleads.g.doubleclick.net",
        "spotxchange.com",
        "spotx.tv",
        "teads.tv",
        "a.teads.tv",
        "springserve.com",
        "vid.springserve.com",
        "aniview.com",
        "govid.aniview.com",
        "vidoomy.com",
        "brid.tv",
        "vidible.tv",
        "innovid.com",
        "fwmrm.net",
        "liverail.com",
        "tremorhub.com",
        "adap.tv",
        "stickyadstv.com",
        "lkqd.net",
        "jwpltx.com", // JW Player analytics ping
        "r.207.net",
        "s0.2mdn.net",
        "static.2mdn.net",
        "cedexis.com",
        "moatads.com"
    )

    private val videoAdPathHints: List<String> = listOf(
        "/gampad/ads",
        "/pagead/adview",
        "/pagead/interaction",
        "/vast.xml",
        "/vast?",
        "/vmap.xml",
        "/vmap?",
        "/ima3.js",
        "/ima3_dai.js",
        "/preroll/",
        "/midroll/",
        "/postroll/",
        "/video-ads/",
        "/videoad/",
        "/ad_break",
        "/adbreak/"
    )

    // Never block actual streaming manifests, media chunks, subtitles, or DRM license endpoints
    private val protectedStreamExtensions = listOf(
        ".m3u8", ".mpd", ".mp4", ".webm", ".m4v", ".mkv", ".ts", ".m4s", ".aac", ".mp3", ".vtt", ".srt"
    )

    fun evaluate(
        requestUrl: String,
        requestHost: String,
        isThirdParty: Boolean,
        enabled: Boolean
    ): FilterDecision {
        if (!enabled) return FilterDecision.ALLOW

        val lowerUrl = requestUrl.lowercase()
        val pathOnly = lowerUrl.substringBefore('?').substringBefore('#')

        // Strictly preserve legitimate streaming manifests & direct media segments unless served by an explicit ad domain
        val isKnownVideoAdDomain = isThirdParty && AdBlockHostUtils.matchesDomainSet(requestHost, videoAdDomains)
        if (!isKnownVideoAdDomain && protectedStreamExtensions.any { pathOnly.endsWith(it) }) {
            return FilterDecision.ALLOW
        }

        // Never interfere with Widevine/FairPlay/PlayReady license URLs (respect DRM)
        if (lowerUrl.contains("widevine") || lowerUrl.contains("playready") ||
            lowerUrl.contains("fairplay") || lowerUrl.contains("drm")
        ) {
            return FilterDecision.ALLOW
        }

        if (isKnownVideoAdDomain) {
            return FilterDecision(
                blocked = true,
                category = BlockCategory.VIDEO_ADS,
                ruleSource = "video_ad_filter",
                matchedRule = requestHost,
                estimatedBytesSaved = ResourceKind.MEDIA.estimatedBytes,
                reason = "Third-party video ad network request"
            )
        }

        if (isThirdParty) {
            val matchedHint = videoAdPathHints.firstOrNull { lowerUrl.contains(it) }
            if (matchedHint != null) {
                return FilterDecision(
                    blocked = true,
                    category = BlockCategory.VIDEO_ADS,
                    ruleSource = "video_ad_filter_path",
                    matchedRule = matchedHint,
                    estimatedBytesSaved = ResourceKind.XHR_FETCH.estimatedBytes,
                    reason = "Video ad tag / beacon request"
                )
            }
        }

        return FilterDecision.ALLOW
    }

    fun ruleCount(): Int = videoAdDomains.size + videoAdPathHints.size
}
