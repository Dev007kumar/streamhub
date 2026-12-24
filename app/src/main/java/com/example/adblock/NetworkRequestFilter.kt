package com.example.adblock

/**
 * High-performance indexed network request filter.
 * Evaluates domain-suffix rules in O(domain labels), exception (`@@||`) rules with precedence,
 * custom user blocklist rules, and compiled path hints.
 */
class NetworkRequestFilter(
    private val trackingProtection: TrackingProtection = TrackingProtection(),
    private val videoAdFilter: VideoAdFilter = VideoAdFilter()
) {

    @Volatile
    private var compiledDomainRules: Map<String, FilterRuleParser.DomainRule> = BUILT_IN_DOMAIN_RULES

    @Volatile
    private var compiledAllowedDomains: Set<String> = emptySet()

    @Volatile
    private var compiledPathRules: List<FilterRuleParser.PathRule> = BUILT_IN_PATH_RULES

    @Volatile
    private var customDomainRules: Map<String, FilterRuleParser.DomainRule> = emptyMap()

    @Volatile
    private var customAllowedDomains: Set<String> = emptySet()

    @Volatile
    private var customPathRules: List<FilterRuleParser.PathRule> = emptyList()

    fun updateFilterListBundle(bundle: FilterRuleParser.ParsedFilterSet) {
        val merged = LinkedHashMap<String, FilterRuleParser.DomainRule>(
            BUILT_IN_DOMAIN_RULES.size + bundle.blockedDomains.size
        )
        merged.putAll(BUILT_IN_DOMAIN_RULES)
        merged.putAll(bundle.blockedDomains)
        compiledDomainRules = merged
        compiledAllowedDomains = bundle.allowedDomains
        compiledPathRules = BUILT_IN_PATH_RULES + bundle.pathRules
    }

    fun updateCustomRules(rawRules: Set<String>) {
        if (rawRules.isEmpty()) {
            customDomainRules = emptyMap()
            customAllowedDomains = emptySet()
            customPathRules = emptyList()
            return
        }
        val parsed = FilterRuleParser.parse(
            rawText = rawRules.joinToString("\n"),
            sourceName = "custom_user",
            defaultCategory = BlockCategory.ADS
        )
        customDomainRules = parsed.blockedDomains
        customAllowedDomains = parsed.allowedDomains
        customPathRules = parsed.pathRules
    }

    fun updateLegacyDynamicRules(blocked: Set<String>, allowed: Set<String>) {
        val merged = LinkedHashMap<String, FilterRuleParser.DomainRule>(
            compiledDomainRules.size + blocked.size
        )
        merged.putAll(compiledDomainRules)
        blocked.forEach { d ->
            if (!merged.containsKey(d)) {
                merged[d] = FilterRuleParser.DomainRule(domain = d, source = "legacy_list")
            }
        }
        compiledDomainRules = merged
        if (allowed.isNotEmpty()) {
            compiledAllowedDomains = compiledAllowedDomains + allowed
        }
    }

    fun evaluate(
        requestUrl: String,
        pageUrl: String?,
        resourceKind: ResourceKind,
        siteConfig: AdBlockSiteConfig,
        privacyLevel: PrivacyLevel,
        isCriticalSafeHost: Boolean
    ): FilterDecision {
        val reqHost = AdBlockHostUtils.extractHost(requestUrl) ?: return FilterDecision.ALLOW
        val pageHost = AdBlockHostUtils.extractHost(pageUrl)

        // Never block critical auth/SSO/payment/captcha infrastructure unless user explicitly added a custom rule
        val customAllow = AdBlockHostUtils.matchesDomainSet(reqHost, customAllowedDomains)
        if (customAllow) return FilterDecision.ALLOW

        val isThirdParty = pageHost == null || !AdBlockHostUtils.isSameSite(pageHost, reqHost)
        val lowerUrl = requestUrl.lowercase()
        val pathPart = lowerUrl.substringAfter(reqHost, missingDelimiterValue = lowerUrl)

        // 1. Check custom user block rules first (explicit user intent wins)
        lookupDomainRule(reqHost, customDomainRules)?.let { rule ->
            if ((!rule.thirdPartyOnly || isThirdParty) &&
                (rule.resourceTypes.isEmpty() || resourceKind in rule.resourceTypes)
            ) {
                return FilterDecision(
                    blocked = true,
                    category = rule.category,
                    ruleSource = rule.source,
                    matchedRule = rule.domain,
                    estimatedBytesSaved = resourceKind.estimatedBytes,
                    reason = "Custom blocklist rule"
                )
            }
        }
        customPathRules.firstOrNull { rule ->
            (!rule.thirdPartyOnly || isThirdParty) &&
                (rule.resourceTypes.isEmpty() || resourceKind in rule.resourceTypes) &&
                lowerUrl.contains(rule.pattern)
        }?.let { rule ->
            return FilterDecision(
                blocked = true,
                category = rule.category,
                ruleSource = rule.source,
                matchedRule = rule.rawRule,
                estimatedBytesSaved = resourceKind.estimatedBytes,
                reason = "Custom path rule"
            )
        }

        // 2. Protect critical auth/payment/banking endpoints and same-site content
        if (isCriticalSafeHost) return FilterDecision.ALLOW
        if (pageHost != null && !isThirdParty) return FilterDecision.ALLOW

        // 3. Filter-list exception rules (`@@||domain^`)
        if (AdBlockHostUtils.matchesDomainSet(reqHost, compiledAllowedDomains)) {
            return FilterDecision.ALLOW
        }

        // 4. Video ad protection (runs before generic ad rules so video ads get categorized accurately)
        val videoDecision = videoAdFilter.evaluate(
            requestUrl = requestUrl,
            requestHost = reqHost,
            isThirdParty = isThirdParty,
            enabled = siteConfig.blockVideoAds && siteConfig.blockAds
        )
        if (videoDecision.blocked) return videoDecision

        // 5. Tracking & fingerprinting protection
        val trackingDecision = trackingProtection.evaluate(
            requestUrl = requestUrl,
            requestHost = reqHost,
            pageHost = pageHost,
            isThirdParty = isThirdParty,
            resourceKind = resourceKind,
            privacyLevel = privacyLevel,
            blockTrackersEnabled = siteConfig.blockTrackers
        )
        if (trackingDecision.blocked) return trackingDecision

        // 6. Indexed domain rules from built-in + EasyList/EasyPrivacy/Peter Lowe/AdGuard/Badware
        if (siteConfig.blockAds) {
            lookupDomainRule(reqHost, compiledDomainRules)?.let { rule ->
                val matchesCategory = when (rule.category) {
                    BlockCategory.TRACKERS, BlockCategory.FINGERPRINT -> siteConfig.blockTrackers
                    BlockCategory.VIDEO_ADS -> siteConfig.blockVideoAds
                    BlockCategory.POPUPS -> siteConfig.blockPopups
                    BlockCategory.REDIRECTS -> siteConfig.blockRedirects
                    else -> siteConfig.blockAds
                }
                if (matchesCategory &&
                    (!rule.thirdPartyOnly || isThirdParty) &&
                    (rule.resourceTypes.isEmpty() || resourceKind in rule.resourceTypes)
                ) {
                    return FilterDecision(
                        blocked = true,
                        category = rule.category,
                        ruleSource = rule.source,
                        matchedRule = rule.domain,
                        estimatedBytesSaved = resourceKind.estimatedBytes,
                        reason = "Matched ${rule.source} domain rule"
                    )
                }
            }

            // 7. Compiled path pattern rules
            val matchedPath = compiledPathRules.firstOrNull { rule ->
                (!rule.thirdPartyOnly || isThirdParty) &&
                    (rule.resourceTypes.isEmpty() || resourceKind in rule.resourceTypes) &&
                    pathPart.contains(rule.pattern)
            }
            if (matchedPath != null) {
                return FilterDecision(
                    blocked = true,
                    category = matchedPath.category,
                    ruleSource = matchedPath.source,
                    matchedRule = matchedPath.rawRule,
                    estimatedBytesSaved = resourceKind.estimatedBytes,
                    reason = "Matched path pattern"
                )
            }
        }

        return FilterDecision.ALLOW
    }

    fun isKnownBlockedHost(rawHost: String): Boolean {
        val host = AdBlockHostUtils.normalizeHost(rawHost) ?: return false
        if (AdBlockHostUtils.matchesDomainSet(host, customAllowedDomains)) return false
        if (lookupDomainRule(host, customDomainRules) != null) return true
        if (AdBlockHostUtils.matchesDomainSet(host, compiledAllowedDomains)) return false
        return lookupDomainRule(host, compiledDomainRules) != null
    }

    fun totalDomainRuleCount(): Int = compiledDomainRules.size + customDomainRules.size
    fun totalExceptionRuleCount(): Int = compiledAllowedDomains.size + customAllowedDomains.size
    fun totalPathRuleCount(): Int = compiledPathRules.size + customPathRules.size
    fun builtInRuleCount(): Int = BUILT_IN_DOMAIN_RULES.size

    private fun lookupDomainRule(
        host: String,
        table: Map<String, FilterRuleParser.DomainRule>
    ): FilterRuleParser.DomainRule? {
        if (table.isEmpty()) return null
        var candidate = host.lowercase().trimEnd('.').removePrefix("www.")
        while (candidate.contains('.')) {
            val match = table[candidate]
            if (match != null) return match
            candidate = candidate.substringAfter('.')
        }
        return null
    }

    companion object {
        private val BUILT_IN_DOMAIN_RULES: Map<String, FilterRuleParser.DomainRule> = buildMap {
            fun addAll(category: BlockCategory, vararg domains: String) {
                domains.forEach { d ->
                    put(d, FilterRuleParser.DomainRule(domain = d, category = category, source = "builtin"))
                }
            }
            addAll(
                BlockCategory.ADS,
                "doubleclick.net", "googlesyndication.com", "googleadservices.com",
                "googletagservices.com", "adservice.google.com", "pagead2.googlesyndication.com",
                "adnxs.com", "adsrvr.org", "advertising.com", "adsystem.com", "adform.net",
                "adroll.com", "adsafeprotected.com", "criteo.com", "criteo.net", "taboola.com",
                "outbrain.com", "pubmatic.com", "rubiconproject.com", "openx.net",
                "casalemedia.com", "media.net", "moatads.com", "amazon-adsystem.com",
                "unityads.unity3d.com", "vungle.com", "applovin.com", "a-ads.com",
                "bidvertiser.com", "mgid.com", "revcontent.com", "zergnet.com",
                "acscdn.com", "realsrv.com", "magsrv.com", "go2cloud.org"
            )
            addAll(
                BlockCategory.POPUPS,
                "popads.net", "popcash.net", "propellerads.com", "propu.sh",
                "exoclick.com", "exosrv.com", "juicyads.com", "trafficjunky.net",
                "trafficstars.com", "clickadu.com", "hilltopads.net", "adsterra.com",
                "highperformanceformat.com", "profitableratecpm.com", "onclkds.com",
                "onclickalgo.com", "onclickmax.com", "onclickperformance.com",
                "tsyndicate.com", "adspyglass.com", "clksite.com", "alwingulla.com",
                "dolohen.com", "effectivegatecpm.com", "rtmark.net"
            )
            addAll(
                BlockCategory.TRACKERS,
                "googletagmanager.com", "google-analytics.com", "histats.com",
                "scorecardresearch.com", "quantserve.com", "hotjar.com", "mixpanel.com",
                "segment.io", "segment.com", "amplitude.com", "branch.io", "appsflyer.com",
                "adjust.com", "connect.facebook.net", "pixel.advertising.com",
                "analytics.tiktok.com", "bat.bing.com", "mc.yandex.ru"
            )
        }

        private val BUILT_IN_PATH_RULES: List<FilterRuleParser.PathRule> = listOf(
            FilterRuleParser.PathRule("/pagead/", true, emptySet(), BlockCategory.ADS, "builtin", "/pagead/"),
            FilterRuleParser.PathRule("/ads/ga-audiences", true, emptySet(), BlockCategory.TRACKERS, "builtin", "/ads/ga-audiences"),
            FilterRuleParser.PathRule("/popunder", true, emptySet(), BlockCategory.POPUPS, "builtin", "/popunder"),
            FilterRuleParser.PathRule("/pop-under", true, emptySet(), BlockCategory.POPUPS, "builtin", "/pop-under"),
            FilterRuleParser.PathRule("/clickadu", true, emptySet(), BlockCategory.POPUPS, "builtin", "/clickadu"),
            FilterRuleParser.PathRule("/exoclick", true, emptySet(), BlockCategory.POPUPS, "builtin", "/exoclick")
        )
    }
}
