package com.example.adblock

import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import java.io.File

/**
 * Central, thread-safe coordinator for StreamHub's modular Ad Blocker & Privacy Engine.
 * Independent of Android UI classes so every component can be unit-tested cleanly on the JVM.
 */
class AdBlockEngine(
    storageDir: File,
    okHttpClient: OkHttpClient
) {

    val allowlistManager = DomainAllowlistManager(storageDir)
    val statistics = AdBlockStatistics(storageDir)
    val filterListManager = FilterListManager(File(storageDir, "lists"), okHttpClient)
    val trackingProtection = TrackingProtection()
    val videoAdFilter = VideoAdFilter()
    val networkRequestFilter = NetworkRequestFilter(trackingProtection, videoAdFilter)
    val popupBlocker = PopupBlocker()
    val redirectProtection = RedirectProtection()
    val cosmeticFilter = CosmeticFilter()

    val statsFlow: StateFlow<AdBlockStatsSnapshot> = statistics.snapshotFlow
    val listUpdateStateFlow: StateFlow<FilterListUpdateState> = filterListManager.updateState
    val configRevisionFlow: StateFlow<Long> = allowlistManager.revisionFlow

    suspend fun loadCachedState() {
        allowlistManager.load()
        statistics.load()
        networkRequestFilter.updateCustomRules(allowlistManager.getCustomRules())
        val bundle = filterListManager.loadCachedLists()
        networkRequestFilter.updateFilterListBundle(bundle)
        cosmeticFilter.updateFromBundle(bundle)
    }

    suspend fun updateFilterLists(force: Boolean = false): FilterListUpdateState {
        val state = if (force) {
            filterListManager.refreshAll()
        } else {
            filterListManager.refreshIfStale()
            filterListManager.updateState.value
        }
        val bundle = filterListManager.getCurrentBundle()
        networkRequestFilter.updateFilterListBundle(bundle)
        cosmeticFilter.updateFromBundle(bundle)
        return state
    }

    fun evaluateSubResource(
        requestUrl: String,
        pageUrl: String?,
        acceptHeader: String? = null,
        destHeader: String? = null,
        siteBlockAdsOverride: Boolean? = null,
        siteBlockTrackersOverride: Boolean? = null,
        recordStats: Boolean = true
    ): FilterDecision {
        if (!allowlistManager.globalEnabled) return FilterDecision.ALLOW
        val siteHost = AdBlockHostUtils.extractHost(pageUrl)
        val siteConfig = effectiveSiteConfig(
            pageUrl = pageUrl,
            blockAdsOverride = siteBlockAdsOverride,
            blockTrackersOverride = siteBlockTrackersOverride
        )
        if (!siteConfig.isProtectionActive()) return FilterDecision.ALLOW

        val resourceKind = AdBlockHostUtils.inferResourceKind(requestUrl, acceptHeader, destHeader)
        val reqHost = AdBlockHostUtils.extractHost(requestUrl)
        val isCriticalSafe = allowlistManager.isCriticalSafeHost(reqHost)

        val decision = networkRequestFilter.evaluate(
            requestUrl = requestUrl,
            pageUrl = pageUrl,
            resourceKind = resourceKind,
            siteConfig = siteConfig,
            privacyLevel = allowlistManager.privacyLevel,
            isCriticalSafeHost = isCriticalSafe
        )
        if (decision.blocked && recordStats) {
            statistics.record(
                category = decision.category ?: BlockCategory.ADS,
                siteHost = siteHost,
                blockedDomain = reqHost,
                bytesSaved = decision.estimatedBytesSaved
            )
        }
        return decision
    }

    fun evaluateNavigation(
        tabId: Long,
        targetUrl: String,
        siteHomeUrl: String?,
        hasUserGesture: Boolean,
        isRedirect: Boolean,
        siteBlockAdsOverride: Boolean? = null,
        siteBlockPopupsOverride: Boolean? = null
    ): RedirectDecision {
        if (!allowlistManager.globalEnabled) return RedirectDecision(block = false)
        val siteConfig = effectiveSiteConfig(
            pageUrl = siteHomeUrl,
            blockAdsOverride = siteBlockAdsOverride,
            blockPopupsOverride = siteBlockPopupsOverride
        )
        if (!siteConfig.isProtectionActive()) return RedirectDecision(block = false)

        val decision = redirectProtection.evaluate(
            tabId = tabId,
            siteHomeUrl = siteHomeUrl,
            targetUrl = targetUrl,
            isRedirect = isRedirect,
            hasUserGesture = hasUserGesture,
            blockRedirectsEnabled = siteConfig.blockRedirects
        )
        if (decision.block) {
            statistics.record(
                category = decision.category,
                siteHost = AdBlockHostUtils.extractHost(siteHomeUrl),
                blockedDomain = AdBlockHostUtils.extractHost(targetUrl),
                bytesSaved = ResourceKind.DOCUMENT.estimatedBytes
            )
        }
        return decision
    }

    fun evaluatePopup(
        tabId: Long,
        pageUrl: String?,
        targetUrl: String?,
        isUserGesture: Boolean,
        isDialog: Boolean,
        siteBlockPopupsOverride: Boolean? = null
    ): PopupDecision {
        if (!allowlistManager.globalEnabled) {
            return PopupDecision(allow = true, reason = "Global shield disabled")
        }
        val siteConfig = effectiveSiteConfig(
            pageUrl = pageUrl,
            blockPopupsOverride = siteBlockPopupsOverride
        )
        if (!siteConfig.isProtectionActive()) {
            return PopupDecision(allow = true, reason = "Protection disabled for this site")
        }
        val targetHost = AdBlockHostUtils.extractHost(targetUrl)
        val isKnownAd = targetHost != null && networkRequestFilter.isKnownBlockedHost(targetHost)
        val decision = popupBlocker.evaluateWindowCreation(
            tabId = tabId,
            pageUrl = pageUrl,
            targetUrl = targetUrl,
            isUserGesture = isUserGesture,
            isDialog = isDialog,
            blockPopupsEnabled = siteConfig.blockPopups,
            isKnownBlockedAd = isKnownAd
        )
        if (!decision.allow && !decision.promptUser) {
            statistics.record(
                category = BlockCategory.POPUPS,
                siteHost = AdBlockHostUtils.extractHost(pageUrl),
                blockedDomain = targetHost,
                bytesSaved = ResourceKind.SUBDOCUMENT.estimatedBytes
            )
        }
        return decision
    }

    fun evaluateAutoDownload(
        tabId: Long,
        downloadUrl: String,
        pageUrl: String?,
        hasUserGesture: Boolean
    ): PopupDecision {
        if (!allowlistManager.globalEnabled) return PopupDecision(allow = true, reason = "Shield disabled")
        val siteConfig = allowlistManager.getSiteConfig(pageUrl)
        if (!siteConfig.isProtectionActive()) return PopupDecision(allow = true, reason = "Site allowlisted")
        val host = AdBlockHostUtils.extractHost(downloadUrl)
        val isKnownAd = host != null && networkRequestFilter.isKnownBlockedHost(host)
        val decision = popupBlocker.evaluateAutoDownload(
            tabId = tabId,
            downloadUrl = downloadUrl,
            pageUrl = pageUrl,
            hasUserGesture = hasUserGesture,
            blockPopupsEnabled = siteConfig.blockPopups,
            isKnownBlockedAd = isKnownAd
        )
        if (!decision.allow) {
            statistics.record(
                category = BlockCategory.POPUPS,
                siteHost = AdBlockHostUtils.extractHost(pageUrl),
                blockedDomain = host,
                bytesSaved = 0L
            )
        }
        return decision
    }

    fun buildCosmeticScript(
        pageUrl: String?,
        siteBlockAdsOverride: Boolean? = null,
        siteBlockPopupsOverride: Boolean? = null
    ): String {
        if (!allowlistManager.globalEnabled) return ""
        val siteConfig = effectiveSiteConfig(
            pageUrl = pageUrl,
            blockAdsOverride = siteBlockAdsOverride,
            blockPopupsOverride = siteBlockPopupsOverride
        )
        if (!siteConfig.isProtectionActive()) return ""
        return cosmeticFilter.buildScript(
            pageUrl = pageUrl,
            blockCosmetic = siteConfig.blockCosmetic && siteConfig.blockAds,
            blockPopups = siteConfig.blockPopups
        )
    }

    fun isKnownBlockedHost(rawHost: String): Boolean {
        if (!allowlistManager.globalEnabled) return false
        return networkRequestFilter.isKnownBlockedHost(rawHost)
    }

    fun addCustomRule(rawRule: String): Boolean {
        val added = allowlistManager.addCustomRule(rawRule)
        if (added) {
            networkRequestFilter.updateCustomRules(allowlistManager.getCustomRules())
        }
        return added
    }

    fun removeCustomRule(rawRule: String): Boolean {
        val removed = allowlistManager.removeCustomRule(rawRule)
        if (removed) {
            networkRequestFilter.updateCustomRules(allowlistManager.getCustomRules())
        }
        return removed
    }

    fun setGlobalEnabled(enabled: Boolean) {
        allowlistManager.setGlobalEnabled(enabled)
    }

    fun setPrivacyLevel(level: PrivacyLevel) {
        allowlistManager.setPrivacyLevel(level)
    }

    fun getSiteConfig(pageUrlOrHost: String?): AdBlockSiteConfig {
        return allowlistManager.getSiteConfig(pageUrlOrHost)
    }

    fun updateSiteConfig(config: AdBlockSiteConfig) {
        allowlistManager.updateSiteConfig(config)
    }

    fun toggleSiteAllowlist(pageUrlOrHost: String, allowlisted: Boolean) {
        allowlistManager.setDomainAllowlisted(pageUrlOrHost, allowlisted)
    }

    fun temporarilyDisableSite(pageUrlOrHost: String, durationMs: Long = DomainAllowlistManager.TEN_MINUTES_MS) {
        allowlistManager.temporarilyDisableSite(pageUrlOrHost, durationMs)
    }

    fun restoreSiteProtection(pageUrlOrHost: String) {
        allowlistManager.restoreSiteProtection(pageUrlOrHost)
    }

    fun onTabClosed(tabId: Long) {
        popupBlocker.clearTab(tabId)
        redirectProtection.resetChain(tabId)
    }

    fun diagnostics(): AdBlockDiagnostics {
        val listState = filterListManager.updateState.value
        return AdBlockDiagnostics(
            engineEnabled = allowlistManager.globalEnabled,
            privacyLevel = allowlistManager.privacyLevel,
            totalNetworkRules = networkRequestFilter.totalDomainRuleCount(),
            totalExceptionRules = networkRequestFilter.totalExceptionRuleCount(),
            totalPathRules = networkRequestFilter.totalPathRuleCount(),
            totalCosmeticSelectors = cosmeticFilter.selectorCount(),
            customRuleCount = allowlistManager.getCustomRules().size,
            allowlistedDomainCount = allowlistManager.getAllowlistedDomains().size,
            lastListRefreshMs = listState.lastRefreshMs,
            activeLists = listState.statuses.count { it.ruleCount > 0 },
            lastError = listState.lastError
        )
    }

    fun syncLegacyDynamicRules(blocked: Set<String>, allowed: Set<String>) {
        networkRequestFilter.updateLegacyDynamicRules(blocked, allowed)
    }

    private fun effectiveSiteConfig(
        pageUrl: String?,
        blockAdsOverride: Boolean? = null,
        blockPopupsOverride: Boolean? = null,
        blockTrackersOverride: Boolean? = null
    ): AdBlockSiteConfig {
        val stored = allowlistManager.getSiteConfig(pageUrl)
        // If user configured site-level allowlist/temp-disable in Shield UI, respect it first.
        if (stored.allowlisted || stored.isTemporarilyDisabled() || !stored.enabled) {
            return stored
        }
        return stored.copy(
            blockAds = blockAdsOverride ?: stored.blockAds,
            blockPopups = blockPopupsOverride ?: stored.blockPopups,
            blockTrackers = blockTrackersOverride ?: stored.blockTrackers
        )
    }
}
