package com.example.adblock

/**
 * Classifies third-party analytics, tracking pixels, cross-site trackers, session replay SDKs,
 * and browser fingerprinting scripts/endpoints according to the active [PrivacyLevel].
 */
class TrackingProtection {

    private val trackerDomains: Set<String> = setOf(
        "google-analytics.com",
        "googletagmanager.com",
        "scorecardresearch.com",
        "quantserve.com",
        "hotjar.com",
        "mixpanel.com",
        "segment.io",
        "segment.com",
        "amplitude.com",
        "branch.io",
        "appsflyer.com",
        "adjust.com",
        "connect.facebook.net",
        "analytics.tiktok.com",
        "bat.bing.com",
        "mc.yandex.ru",
        "pixel.advertising.com",
        "pixel.quantserve.com",
        "stats.wp.com",
        "chartbeat.com",
        "chartbeat.net",
        "newrelic.com",
        "nr-data.net",
        "clarity.ms",
        "fullstory.com",
        "mouseflow.com",
        "crazyegg.com",
        "heapanalytics.com",
        "kissmetrics.com",
        "omtrdc.net",
        "demdex.net",
        "krxd.net",
        "bluekai.com",
        "exelator.com",
        "tapad.com",
        "rlcdn.com",
        "liadm.com",
        "crwdcntrl.net",
        "mathtag.com",
        "adobedtm.com",
        "ensighten.com",
        "tiqcdn.com",
        "doubleverify.com",
        "moatpixel.com"
    )

    private val strictExtraTrackerDomains: Set<String> = setOf(
        "sentry.io",
        "bugsnag.com",
        "logrocket.com",
        "lr-ingest.io",
        "smartlook.com",
        "inspectlet.com",
        "luckyorange.com",
        "intercom.io",
        "histats.com",
        "statcounter.com",
        "s7.addthis.com",
        "addthis.com",
        "sharethis.com",
        "platform.twitter.com",
        "static.ads-twitter.com"
    )

    private val fingerprintingDomains: Set<String> = setOf(
        "fpjs.io",
        "api.fpjs.io",
        "fingerprintjs.com",
        "cdn.jsdelivr.net", // handled strictly by path check below
        "openfpcdn.io",
        "iovation.com",
        "mpsnare.iesnare.com",
        "online-metrix.net",
        "threatmetrix.com",
        "device-api.urbanairship.com"
    )

    private val fingerprintingExactDomains: Set<String> = setOf(
        "fpjs.io",
        "api.fpjs.io",
        "fingerprintjs.com",
        "openfpcdn.io",
        "mpsnare.iesnare.com"
    )

    private val trackingPathHints: List<String> = listOf(
        "/gtag/js",
        "/gtm.js",
        "/fbevents.js",
        "/analytics.js",
        "/ga-audiences",
        "/collect?",
        "/pixel.gif",
        "/tr?",
        "/track.gif",
        "/telemetry/",
        "/beacon/"
    )

    private val fingerprintingPathHints: List<String> = listOf(
        "/fingerprint",
        "/fp.min.js",
        "/fpjs",
        "/botd",
        "/device-fingerprint",
        "/canvas-fp"
    )

    fun evaluate(
        requestUrl: String,
        requestHost: String,
        pageHost: String?,
        isThirdParty: Boolean,
        resourceKind: ResourceKind,
        privacyLevel: PrivacyLevel,
        blockTrackersEnabled: Boolean
    ): FilterDecision {
        if (!blockTrackersEnabled) return FilterDecision.ALLOW
        if (!isThirdParty) return FilterDecision.ALLOW

        val lowerUrl = requestUrl.lowercase()
        val pathAndQuery = lowerUrl.substringAfter(requestHost, missingDelimiterValue = lowerUrl)

        // Fingerprinting check (always in STRICT, explicit known scripts in STANDARD/CUSTOM)
        if (AdBlockHostUtils.matchesDomainSet(requestHost, fingerprintingExactDomains) ||
            (privacyLevel == PrivacyLevel.STRICT &&
                AdBlockHostUtils.matchesDomainSet(requestHost, fingerprintingDomains) &&
                fingerprintingPathHints.any { pathAndQuery.contains(it) }) ||
            fingerprintingPathHints.any { pathAndQuery.contains(it) }
        ) {
            return FilterDecision(
                blocked = true,
                category = BlockCategory.FINGERPRINT,
                ruleSource = "tracking_protection",
                matchedRule = requestHost,
                estimatedBytesSaved = resourceKind.estimatedBytes,
                reason = "Fingerprinting script blocked"
            )
        }

        // Standard known tracker domains
        if (AdBlockHostUtils.matchesDomainSet(requestHost, trackerDomains)) {
            return FilterDecision(
                blocked = true,
                category = BlockCategory.TRACKERS,
                ruleSource = "tracking_protection",
                matchedRule = requestHost,
                estimatedBytesSaved = resourceKind.estimatedBytes,
                reason = "Known tracker domain"
            )
        }

        // Extra tracker/telemetry blocking in STRICT mode
        if (privacyLevel == PrivacyLevel.STRICT &&
            AdBlockHostUtils.matchesDomainSet(requestHost, strictExtraTrackerDomains)
        ) {
            return FilterDecision(
                blocked = true,
                category = BlockCategory.TRACKERS,
                ruleSource = "tracking_protection_strict",
                matchedRule = requestHost,
                estimatedBytesSaved = resourceKind.estimatedBytes,
                reason = "Strict tracker protection"
            )
        }

        // Tracking pixels & analytics script paths
        val matchedPath = trackingPathHints.firstOrNull { pathAndQuery.contains(it) }
        if (matchedPath != null) {
            return FilterDecision(
                blocked = true,
                category = BlockCategory.TRACKERS,
                ruleSource = "tracking_protection_path",
                matchedRule = matchedPath,
                estimatedBytesSaved = resourceKind.estimatedBytes,
                reason = "Tracking pixel or analytics endpoint"
            )
        }

        // Strict mode: block obvious 1x1 tracking beacon pings on third-party hosts
        if (privacyLevel == PrivacyLevel.STRICT && resourceKind == ResourceKind.PING_BEACON) {
            return FilterDecision(
                blocked = true,
                category = BlockCategory.TRACKERS,
                ruleSource = "tracking_protection_strict",
                matchedRule = "ping_beacon",
                estimatedBytesSaved = ResourceKind.PING_BEACON.estimatedBytes,
                reason = "Cross-site tracking beacon"
            )
        }

        return FilterDecision.ALLOW
    }

    fun knownRuleCount(): Int = trackerDomains.size + strictExtraTrackerDomains.size + fingerprintingExactDomains.size
}
