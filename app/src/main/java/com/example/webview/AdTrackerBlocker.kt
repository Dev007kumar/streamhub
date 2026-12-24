package com.example.webview

import java.net.URI

/**
 * Lightweight, zero-dependency host blocker for common ad networks, popunders, and analytics
 * trackers. Matches exact domains and subdomains while never interfering with first-party site
 * content or video streaming CDNs.
 */
object AdTrackerBlocker {

    private val BLOCKED_SUFFIXES: Set<String> = setOf(
        // Major ad networks
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "googletagmanager.com",
        "google-analytics.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "adnxs.com",
        "adsrvr.org",
        "advertising.com",
        "adsystem.com",
        "adform.net",
        "adroll.com",
        "adsafeprotected.com",
        "criteo.com",
        "criteo.net",
        "taboola.com",
        "outbrain.com",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "casalemedia.com",
        "media.net",
        "moatads.com",
        "amazon-adsystem.com",
        "unityads.unity3d.com",
        "vungle.com",
        "applovin.com",
        // Popunder / redirect / streaming-site ad networks
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "propu.sh",
        "exoclick.com",
        "exosrv.com",
        "juicyads.com",
        "trafficjunky.net",
        "trafficstars.com",
        "clickadu.com",
        "hilltopads.net",
        "adsterra.com",
        "highperformanceformat.com",
        "profitableratecpm.com",
        "a-ads.com",
        "bidvertiser.com",
        "mgid.com",
        "revcontent.com",
        "zergnet.com",
        "histats.com",
        "acscdn.com",
        "onclkds.com",
        "onclickalgo.com",
        "onclickmax.com",
        "onclickperformance.com",
        "tsyndicate.com",
        "realsrv.com",
        "magsrv.com",
        "adspyglass.com",
        "clksite.com",
        "go2cloud.org",
        "alwingulla.com",
        "dolohen.com",
        "effectivegatecpm.com",
        "rtmark.net",
        // Analytics & tracking pixels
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
        "pixel.advertising.com",
        "analytics.tiktok.com",
        "bat.bing.com",
        "mc.yandex.ru"
    )

    private val BLOCKED_PATH_HINTS: List<String> = listOf(
        "/pagead/",
        "/ads/ga-audiences",
        "/gtag/js",
        "/fbevents.js",
        "/popunder",
        "/pop-under",
        "/clickadu",
        "/exoclick"
    )

    @Volatile
    private var dynamicBlockedDomains: Set<String> = emptySet()

    @Volatile
    private var dynamicAllowedDomains: Set<String> = emptySet()

    private val blockedCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val _blockedCountFlow = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val blockedCountFlow: kotlinx.coroutines.flow.StateFlow<Long> = _blockedCountFlow

    @Volatile
    private var attachedEngine: com.example.adblock.AdBlockEngine? = null

    fun attachEngine(engine: com.example.adblock.AdBlockEngine?) {
        attachedEngine = engine
    }

    fun builtInRuleCount(): Int = attachedEngine?.networkRequestFilter?.builtInRuleCount() ?: BLOCKED_SUFFIXES.size

    fun totalRuleCount(): Int {
        val engineCount = attachedEngine?.networkRequestFilter?.totalDomainRuleCount() ?: 0
        return maxOf(BLOCKED_SUFFIXES.size + dynamicBlockedDomains.size, engineCount)
    }

    fun blockedCount(): Long {
        val engineTotal = attachedEngine?.statsFlow?.value?.totalBlocked ?: 0L
        return maxOf(blockedCounter.get(), engineTotal)
    }

    fun resetBlockedCount() {
        blockedCounter.set(0L)
        _blockedCountFlow.value = 0L
        attachedEngine?.statistics?.reset()
    }

    fun recordBlocked() {
        _blockedCountFlow.value = blockedCounter.incrementAndGet()
    }

    fun syncCountFromEngine() {
        val engineTotal = attachedEngine?.statsFlow?.value?.totalBlocked ?: return
        if (engineTotal > blockedCounter.get()) {
            blockedCounter.set(engineTotal)
            _blockedCountFlow.value = engineTotal
        }
    }

    fun updateDynamicRules(blocked: Set<String>, allowed: Set<String>) {
        dynamicBlockedDomains = blocked
        dynamicAllowedDomains = allowed
        attachedEngine?.syncLegacyDynamicRules(blocked, allowed)
    }

    /**
     * Returns true if [requestUrl] matches a known third-party ad, tracker, or badware rule
     * (either built-in or from synced uBlock-style filter lists). First-party requests sharing
     * the same host as [pageUrl] and allowlisted domains (`@@||...`) are never blocked.
     */
    fun shouldBlock(requestUrl: String, pageUrl: String? = null): Boolean {
        attachedEngine?.let { engine ->
            val decision = engine.evaluateSubResource(
                requestUrl = requestUrl,
                pageUrl = pageUrl,
                recordStats = false
            )
            if (decision.blocked) return true
        }

        val reqUri = runCatching { URI(requestUrl) }.getOrNull() ?: return false
        val host = reqUri.host?.lowercase()?.removePrefix("www.") ?: return false
        if (host.isBlank()) return false

        // Never block first-party requests from the active site itself
        if (!pageUrl.isNullOrBlank()) {
            val pageHost = runCatching { URI(pageUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull()
            if (!pageHost.isNullOrBlank() && (host == pageHost || host.endsWith(".$pageHost"))) {
                return false
            }
        }

        if (isBlockedHost(host)) return true

        val path = reqUri.rawPath?.lowercase().orEmpty()
        return BLOCKED_PATH_HINTS.any { hint -> path.contains(hint) }
    }

    internal fun isBlockedHost(rawHost: String): Boolean {
        val host = rawHost.lowercase().trimEnd('.').removePrefix("www.")
        if (matchesDomainSet(host, dynamicAllowedDomains)) return false
        attachedEngine?.let { engine ->
            if (engine.isKnownBlockedHost(host)) return true
        }
        return matchesDomainSet(host, BLOCKED_SUFFIXES) ||
            matchesDomainSet(host, dynamicBlockedDomains)
    }

    private fun matchesDomainSet(host: String, domainSet: Set<String>): Boolean {
        if (domainSet.isEmpty()) return false
        var candidate = host
        while (candidate.contains('.')) {
            if (domainSet.contains(candidate)) return true
            candidate = candidate.substringAfter('.')
        }
        return false
    }
}
