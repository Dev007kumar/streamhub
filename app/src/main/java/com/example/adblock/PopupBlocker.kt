package com.example.adblock

import java.util.concurrent.ConcurrentHashMap

/**
 * Advanced pop-up & pop-under blocker validating `WebChromeClient.onCreateWindow()`,
 * `window.open()` intents, cross-site tab launches, and automatic download prompts.
 * Preserves legitimate links, OAuth/SSO sign-in windows, payment gateways, and user-initiated downloads.
 */
class PopupBlocker {

    private data class TabPopupHistory(
        val timestamps: ArrayDeque<Long> = ArrayDeque(),
        var lastAutoDownloadMs: Long = 0L
    )

    private val tabHistory = ConcurrentHashMap<Long, TabPopupHistory>()

    private val popupAdDomains: Set<String> = setOf(
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "propu.sh",
        "popunder.net",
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
        "onclkds.com",
        "onclickalgo.com",
        "onclickmax.com",
        "onclickperformance.com",
        "tsyndicate.com",
        "adspyglass.com",
        "clksite.com",
        "alwingulla.com",
        "dolohen.com",
        "effectivegatecpm.com",
        "rtmark.net",
        "shorte.st",
        "adf.ly",
        "ouo.io",
        "bc.vc",
        "linkvertise.com"
    )

    // Legitimate auth, SSO, and payment hosts that may legitimately open windows/popups
    private val trustedWindowDomains: Set<String> = setOf(
        "accounts.google.com",
        "oauth2.googleapis.com",
        "appleid.apple.com",
        "login.microsoftonline.com",
        "login.live.com",
        "github.com",
        "gitlab.com",
        "auth0.com",
        "okta.com",
        "www.facebook.com",
        "facebook.com",
        "discord.com",
        "paypal.com",
        "checkout.stripe.com",
        "js.stripe.com",
        "stripe.com",
        "checkout.razorpay.com",
        "api.razorpay.com",
        "adyen.com",
        "braintreegateway.com",
        "squareup.com",
        "challenges.cloudflare.com"
    )

    private val suspiciousSchemes = setOf("intent", "market", "javascript", "vbscript")

    fun evaluateWindowCreation(
        tabId: Long,
        pageUrl: String?,
        targetUrl: String?,
        isUserGesture: Boolean,
        isDialog: Boolean,
        blockPopupsEnabled: Boolean,
        isKnownBlockedAd: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): PopupDecision {
        if (!blockPopupsEnabled) {
            return PopupDecision(allow = true, reason = "Pop-up blocker disabled")
        }

        val targetHost = AdBlockHostUtils.extractHost(targetUrl)
        val pageHost = AdBlockHostUtils.extractHost(pageUrl)

        // Block known ad/popunder domains even on click (deceptive click-triggered pop-ups)
        if (isKnownBlockedAd || (targetHost != null && AdBlockHostUtils.matchesDomainSet(targetHost, popupAdDomains))) {
            recordPopupAttempt(tabId, nowMs)
            return PopupDecision(
                allow = false,
                promptUser = false,
                reason = "Blocked advertising pop-up domain"
            )
        }

        // Always allow explicit user-initiated auth/payment windows
        if (isUserGesture && targetHost != null && AdBlockHostUtils.matchesDomainSet(targetHost, trustedWindowDomains)) {
            return PopupDecision(allow = true, reason = "Allowed trusted auth/payment window")
        }

        // Allow explicit user-initiated same-site windows (e.g. printable receipt, viewer)
        if (isUserGesture && targetHost != null && pageHost != null && AdBlockHostUtils.isSameSite(pageHost, targetHost)) {
            return PopupDecision(allow = true, reason = "Allowed user-initiated same-site window")
        }

        // Block non-gesture pop-ups (automatic pop-ups, pop-unders, onload window.open)
        if (!isUserGesture) {
            recordPopupAttempt(tabId, nowMs)
            return PopupDecision(
                allow = false,
                promptUser = false,
                reason = if (isDialog) "Blocked unsolicited dialog pop-up" else "Blocked automatic pop-up window"
            )
        }

        // Block raw IP pop-ups or suspicious URL schemes
        val scheme = targetUrl?.substringBefore(':')?.lowercase().orEmpty()
        if (scheme in suspiciousSchemes || (targetHost != null && AdBlockHostUtils.isIpAddress(targetHost))) {
            recordPopupAttempt(tabId, nowMs)
            return PopupDecision(
                allow = false,
                promptUser = false,
                reason = "Blocked suspicious pop-up target"
            )
        }

        // Rate-limit repeated promotional pop-ups even if user clicks repeatedly
        val recentAttempts = recordPopupAttempt(tabId, nowMs)
        if (recentAttempts >= MAX_POPUPS_PER_WINDOW) {
            return PopupDecision(
                allow = false,
                promptUser = false,
                reason = "Blocked repeated promotional pop-ups ($recentAttempts in 15s)"
            )
        }

        // Unknown target URL on gesture (e.g., blank window.open() injected by ad scripts)
        if (targetUrl.isNullOrBlank() || targetUrl.equals("about:blank", ignoreCase = true)) {
            return PopupDecision(
                allow = false,
                promptUser = false,
                reason = "Blocked blank pop-under window"
            )
        }

        // Cross-site user-initiated window: ask user politely via Snackbar/confirmation rather than silently launching
        return PopupDecision(
            allow = false,
            promptUser = true,
            reason = "Cross-site window requires confirmation"
        )
    }

    fun evaluateAutoDownload(
        tabId: Long,
        downloadUrl: String,
        pageUrl: String?,
        hasUserGesture: Boolean,
        blockPopupsEnabled: Boolean,
        isKnownBlockedAd: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): PopupDecision {
        if (!blockPopupsEnabled) return PopupDecision(allow = true, reason = "Pop-up blocker disabled")

        val host = AdBlockHostUtils.extractHost(downloadUrl)
        if (isKnownBlockedAd || (host != null && AdBlockHostUtils.matchesDomainSet(host, popupAdDomains))) {
            return PopupDecision(allow = false, reason = "Blocked download from ad network")
        }

        val history = tabHistory.getOrPut(tabId) { TabPopupHistory() }
        val delta = nowMs - history.lastAutoDownloadMs
        if (!hasUserGesture && delta < AUTO_DOWNLOAD_COOLDOWN_MS) {
            return PopupDecision(allow = false, reason = "Blocked repeated automatic download prompt")
        }

        val lower = downloadUrl.lowercase()
        val isApkOrExecutable = lower.endsWith(".apk") || lower.endsWith(".exe") || lower.endsWith(".msi") ||
            lower.endsWith(".bat") || lower.endsWith(".scr")
        val sameSite = AdBlockHostUtils.isSameSite(AdBlockHostUtils.extractHost(pageUrl), host)
        if (!hasUserGesture && isApkOrExecutable && !sameSite) {
            return PopupDecision(allow = false, reason = "Blocked unsolicited executable download")
        }

        history.lastAutoDownloadMs = nowMs
        return PopupDecision(allow = true, reason = "Allowed legitimate download")
    }

    fun clearTab(tabId: Long) {
        tabHistory.remove(tabId)
    }

    fun isTrustedAuthOrPaymentHost(host: String?): Boolean {
        val norm = AdBlockHostUtils.normalizeHost(host) ?: return false
        return AdBlockHostUtils.matchesDomainSet(norm, trustedWindowDomains)
    }

    fun isPopupAdHost(host: String?): Boolean {
        val norm = AdBlockHostUtils.normalizeHost(host) ?: return false
        return AdBlockHostUtils.matchesDomainSet(norm, popupAdDomains)
    }

    private fun recordPopupAttempt(tabId: Long, nowMs: Long): Int {
        val history = tabHistory.getOrPut(tabId) { TabPopupHistory() }
        synchronized(history) {
            while (history.timestamps.isNotEmpty() && nowMs - history.timestamps.first() > POPUP_BURST_WINDOW_MS) {
                history.timestamps.removeFirst()
            }
            history.timestamps.addLast(nowMs)
            return history.timestamps.size
        }
    }

    companion object {
        private const val POPUP_BURST_WINDOW_MS = 15_000L
        private const val MAX_POPUPS_PER_WINDOW = 3
        private const val AUTO_DOWNLOAD_COOLDOWN_MS = 4_000L
    }
}
