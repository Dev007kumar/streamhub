package com.example.adblock

import java.util.concurrent.ConcurrentHashMap

/**
 * Detects and stops known advertising redirect domains, malicious redirectors, rapid automatic
 * redirect chains, and repetitive redirect loops while preserving legitimate navigation, OAuth,
 * and payment redirects.
 */
class RedirectProtection {

    private data class RedirectHop(val host: String, val timestampMs: Long)

    private val chains = ConcurrentHashMap<Long, ArrayDeque<RedirectHop>>()

    private val adRedirectDomains: Set<String> = setOf(
        "doubleclick.net",
        "googleadservices.com",
        "adservice.google.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "propu.sh",
        "exoclick.com",
        "clickadu.com",
        "adsterra.com",
        "hilltopads.net",
        "onclkds.com",
        "onclickalgo.com",
        "onclickmax.com",
        "onclickperformance.com",
        "go2cloud.org",
        "track.adtrue.com",
        "clksite.com",
        "tsyndicate.com",
        "alwingulla.com",
        "dolohen.com",
        "effectivegatecpm.com",
        "rtmark.net",
        "profitableratecpm.com",
        "highperformanceformat.com",
        "shorte.st",
        "adf.ly",
        "ouo.io",
        "bc.vc",
        "clk.sh"
    )

    private val safeRedirectDomains: Set<String> = setOf(
        "accounts.google.com",
        "oauth2.googleapis.com",
        "appleid.apple.com",
        "login.microsoftonline.com",
        "login.live.com",
        "github.com",
        "auth0.com",
        "okta.com",
        "stripe.com",
        "checkout.stripe.com",
        "paypal.com",
        "checkout.razorpay.com",
        "adyen.com",
        "challenges.cloudflare.com"
    )

    private val redirectParamHints = listOf(
        "clickid=", "adclick=", "popunder=", "zoneid=", "redirect_ad=", "subid=", "aff_id="
    )

    fun evaluate(
        tabId: Long,
        siteHomeUrl: String?,
        targetUrl: String,
        isRedirect: Boolean,
        hasUserGesture: Boolean,
        blockRedirectsEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): RedirectDecision {
        if (!blockRedirectsEnabled) return RedirectDecision(block = false)

        val targetHost = AdBlockHostUtils.extractHost(targetUrl) ?: return RedirectDecision(block = false)
        val homeHost = AdBlockHostUtils.extractHost(siteHomeUrl)

        // Never break legitimate same-site or trusted auth/payment redirects
        if (AdBlockHostUtils.matchesDomainSet(targetHost, safeRedirectDomains)) {
            resetChain(tabId)
            return RedirectDecision(block = false)
        }

        // Known advertising/malicious redirector domain (always blocked when off-site)
        if (!AdBlockHostUtils.isSameSite(homeHost, targetHost) &&
            AdBlockHostUtils.matchesDomainSet(targetHost, adRedirectDomains)
        ) {
            return RedirectDecision(
                block = true,
                reason = "Blocked advertising redirect domain ($targetHost)",
                category = BlockCategory.REDIRECTS,
                hopCount = 1
            )
        }

        // Suspicious ad tracking redirect query parameters without user gesture
        val lowerUrl = targetUrl.lowercase()
        if (!hasUserGesture && !AdBlockHostUtils.isSameSite(homeHost, targetHost) &&
            redirectParamHints.any { lowerUrl.contains(it) }
        ) {
            return RedirectDecision(
                block = true,
                reason = "Blocked ad-tracking redirect parameters",
                category = BlockCategory.REDIRECTS,
                hopCount = 1
            )
        }

        // Track rapid automatic redirect chains
        if (isRedirect || !hasUserGesture) {
            val hopCount = recordHop(tabId, targetHost, nowMs)
            if (hopCount >= MAX_RAPID_CROSS_SITE_HOPS && !AdBlockHostUtils.isSameSite(homeHost, targetHost)) {
                return RedirectDecision(
                    block = true,
                    reason = "Blocked rapid redirect chain ($hopCount hops)",
                    category = BlockCategory.REDIRECTS,
                    hopCount = hopCount
                )
            }
        } else {
            // Fresh user-initiated navigation resets chain
            resetChain(tabId)
        }

        return RedirectDecision(block = false)
    }

    fun isKnownRedirector(host: String?): Boolean {
        val norm = AdBlockHostUtils.normalizeHost(host) ?: return false
        return AdBlockHostUtils.matchesDomainSet(norm, adRedirectDomains)
    }

    fun resetChain(tabId: Long) {
        chains.remove(tabId)
    }

    private fun recordHop(tabId: Long, host: String, nowMs: Long): Int {
        val q = chains.getOrPut(tabId) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && nowMs - q.first().timestampMs > CHAIN_WINDOW_MS) {
                q.removeFirst()
            }
            q.addLast(RedirectHop(host, nowMs))
            return q.map { it.host }.distinct().size
        }
    }

    companion object {
        private const val CHAIN_WINDOW_MS = 2_800L
        private const val MAX_RAPID_CROSS_SITE_HOPS = 3
    }
}
