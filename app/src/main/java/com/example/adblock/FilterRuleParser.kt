package com.example.adblock

/**
 * Pure Kotlin parser supporting EasyList, EasyPrivacy, Peter Lowe's hosts format,
 * AdGuard-compatible network modifiers, exception rules (`@@||`), path patterns,
 * and safe cosmetic selectors (`##` / `#@#`).
 */
object FilterRuleParser {

    data class PathRule(
        val pattern: String,
        val thirdPartyOnly: Boolean,
        val resourceTypes: Set<ResourceKind>,
        val category: BlockCategory,
        val source: String,
        val rawRule: String
    )

    data class DomainRule(
        val domain: String,
        val thirdPartyOnly: Boolean = false,
        val resourceTypes: Set<ResourceKind> = emptySet(),
        val category: BlockCategory = BlockCategory.ADS,
        val source: String = "builtin"
    )

    data class ParsedFilterSet(
        val blockedDomains: Map<String, DomainRule> = emptyMap(),
        val allowedDomains: Set<String> = emptySet(),
        val pathRules: List<PathRule> = emptyList(),
        val globalCosmeticSelectors: Set<String> = emptySet(),
        val domainCosmeticSelectors: Map<String, Set<String>> = emptyMap(),
        val cosmeticExceptions: Map<String, Set<String>> = emptyMap(),
        val ruleCount: Int = 0
    )

    private val DOMAIN_REGEX = Regex(
        """^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}$"""
    )
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val IGNORED_HOSTS = setOf(
        "localhost", "localhost.localdomain", "local", "broadcasthost", "ip6-localhost", "ip6-loopback"
    )

    // Never emit overly generic cosmetic selectors that would hide legitimate UI.
    private val UNSAFE_GENERIC_SELECTORS = setOf(
        ".ad", "#ad", ".ads", "#ads", ".banner", "#banner", ".promo", ".sponsor", ".overlay",
        "div", "span", "a", "iframe", "img", "section", "article", "header", "footer", "nav", "main"
    )

    fun parse(
        rawText: String,
        sourceName: String = "list",
        defaultCategory: BlockCategory = BlockCategory.ADS,
        maxCosmeticSelectors: Int = 400
    ): ParsedFilterSet {
        val blocked = LinkedHashMap<String, DomainRule>()
        val allowed = LinkedHashSet<String>()
        val pathRules = ArrayList<PathRule>()
        val globalCosmetic = LinkedHashSet<String>()
        val domainCosmetic = LinkedHashMap<String, MutableSet<String>>()
        val cosmeticExceptions = LinkedHashMap<String, MutableSet<String>>()
        var count = 0

        rawText.lineSequence().forEach { original ->
            val line = original.trim()
            if (line.isEmpty() || line.startsWith('!') || line.startsWith('[')) {
                return@forEach
            }
            // Skip pure comment lines unless it's an ABP cosmetic rule starting with ##
            if (line.startsWith('#') && !line.startsWith("##") && !line.startsWith("#@#")) {
                return@forEach
            }
            // Skip unsupported scriptlet/extended CSS rules safely
            if (line.contains("#%#") || line.contains("#?#") || line.contains("#$#") || line.contains("#@$#")) {
                return@forEach
            }

            // Cosmetic exception rule: domain#@#selector
            if (line.contains("#@#")) {
                val parts = line.split("#@#", limit = 2)
                if (parts.size == 2 && isSafeCosmeticSelector(parts[1])) {
                    val domains = parts[0].split(',').mapNotNull { normalizeDomain(it) }
                    val selector = parts[1].trim()
                    if (domains.isNotEmpty()) {
                        domains.forEach { d ->
                            cosmeticExceptions.getOrPut(d) { LinkedHashSet() }.add(selector)
                        }
                        count++
                    }
                }
                return@forEach
            }

            // Cosmetic hide rule: ##selector or domain1,domain2##selector
            if (line.contains("##")) {
                val parts = line.split("##", limit = 2)
                if (parts.size == 2 && isSafeCosmeticSelector(parts[1])) {
                    val selector = parts[1].trim()
                    val domainsPart = parts[0].trim()
                    if (domainsPart.isEmpty()) {
                        if (globalCosmetic.size < maxCosmeticSelectors) {
                            globalCosmetic.add(selector)
                            count++
                        }
                    } else {
                        val domains = domainsPart.split(',')
                            .filter { !it.startsWith("~") }
                            .mapNotNull { normalizeDomain(it) }
                        if (domains.isNotEmpty()) {
                            domains.forEach { d ->
                                val bucket = domainCosmetic.getOrPut(d) { LinkedHashSet() }
                                if (bucket.size < 64) {
                                    bucket.add(selector)
                                }
                            }
                            count++
                        }
                    }
                }
                return@forEach
            }

            // Exception rule: @@||domain^ or @@||domain/path$options
            if (line.startsWith("@@||")) {
                val body = line.removePrefix("@@||")
                val host = extractHostRule(body)
                if (host != null) {
                    allowed.add(host)
                    count++
                }
                return@forEach
            }

            // Network rule: ||domain^$options or ||domain/path$options
            if (line.startsWith("||")) {
                val body = line.removePrefix("||")
                val beforeOptions = body.substringBefore('$')
                val optionsRaw = if (body.contains('$')) body.substringAfter('$') else ""
                val options = parseModifiers(optionsRaw)
                val slashIdx = beforeOptions.indexOf('/')
                if (slashIdx > 0) {
                    // Path-scoped rule (keep only literal/wildcard-free or simple prefix patterns for speed)
                    val cleanPattern = beforeOptions.substringBefore('^').trim().lowercase()
                    if (cleanPattern.length >= 8 && !cleanPattern.contains('*') && pathRules.size < 1500) {
                        pathRules.add(
                            PathRule(
                                pattern = cleanPattern,
                                thirdPartyOnly = options.thirdPartyOnly,
                                resourceTypes = options.resourceTypes,
                                category = inferCategory(defaultCategory, cleanPattern, options),
                                source = sourceName,
                                rawRule = line
                            )
                        )
                        count++
                    }
                } else {
                    val host = extractHostRule(body)
                    if (host != null) {
                        val existing = blocked[host]
                        if (existing == null || existing.thirdPartyOnly && !options.thirdPartyOnly) {
                            blocked[host] = DomainRule(
                                domain = host,
                                thirdPartyOnly = options.thirdPartyOnly,
                                resourceTypes = options.resourceTypes,
                                category = inferCategory(defaultCategory, host, options),
                                source = sourceName
                            )
                            count++
                        }
                    }
                }
                return@forEach
            }

            // Path rule: /ads/banner.js$third-party (bounded for memory & speed)
            if (line.startsWith("/") && line.length >= 7 && !line.endsWith("/")) {
                val beforeOptions = line.substringBefore('$').substringBefore('^').lowercase()
                val options = parseModifiers(if (line.contains('$')) line.substringAfter('$') else "")
                if (beforeOptions.length >= 7 && !beforeOptions.contains('*') && pathRules.size < 1500) {
                    pathRules.add(
                        PathRule(
                            pattern = beforeOptions,
                            thirdPartyOnly = options.thirdPartyOnly,
                            resourceTypes = options.resourceTypes,
                            category = inferCategory(defaultCategory, beforeOptions, options),
                            source = sourceName,
                            rawRule = line
                        )
                    )
                    count++
                }
                return@forEach
            }

            // Hosts-file rule: 0.0.0.0 bad.com or 127.0.0.1 bad.com
            val withoutComment = line.substringBefore('#').trim()
            if (withoutComment.isEmpty()) return@forEach
            val tokens = withoutComment.split(WHITESPACE_REGEX)
            if (tokens.size >= 2 && (tokens[0] == "0.0.0.0" || tokens[0] == "127.0.0.1" || tokens[0] == "::1")) {
                normalizeDomain(tokens[1])?.let { host ->
                    blocked[host] = DomainRule(
                        domain = host,
                        thirdPartyOnly = false,
                        category = defaultCategory,
                        source = sourceName
                    )
                    count++
                }
                return@forEach
            }

            // Plain single-domain line
            if (tokens.size == 1 && !tokens[0].contains('/') && !tokens[0].contains('*') && !tokens[0].contains('$')) {
                normalizeDomain(tokens[0])?.let { host ->
                    blocked[host] = DomainRule(
                        domain = host,
                        thirdPartyOnly = false,
                        category = defaultCategory,
                        source = sourceName
                    )
                    count++
                }
            }
        }

        return ParsedFilterSet(
            blockedDomains = blocked,
            allowedDomains = allowed,
            pathRules = pathRules,
            globalCosmeticSelectors = globalCosmetic,
            domainCosmeticSelectors = domainCosmetic,
            cosmeticExceptions = cosmeticExceptions,
            ruleCount = count
        )
    }

    internal data class ParsedModifiers(
        val thirdPartyOnly: Boolean = false,
        val resourceTypes: Set<ResourceKind> = emptySet(),
        val isPopup: Boolean = false
    )

    private fun parseModifiers(optionsRaw: String): ParsedModifiers {
        if (optionsRaw.isBlank()) return ParsedModifiers()
        var thirdParty = false
        var isPopup = false
        val types = LinkedHashSet<ResourceKind>()
        optionsRaw.lowercase().split(',').forEach { token ->
            when (token.trim()) {
                "third-party", "3p" -> thirdParty = true
                "script" -> types.add(ResourceKind.SCRIPT)
                "image" -> types.add(ResourceKind.IMAGE)
                "stylesheet", "css" -> types.add(ResourceKind.STYLESHEET)
                "xmlhttprequest", "xhr", "fetch" -> types.add(ResourceKind.XHR_FETCH)
                "subdocument", "frame" -> types.add(ResourceKind.SUBDOCUMENT)
                "media" -> types.add(ResourceKind.MEDIA)
                "ping", "beacon" -> types.add(ResourceKind.PING_BEACON)
                "document" -> types.add(ResourceKind.DOCUMENT)
                "popup" -> isPopup = true
            }
        }
        return ParsedModifiers(
            thirdPartyOnly = thirdParty,
            resourceTypes = types,
            isPopup = isPopup
        )
    }

    private fun inferCategory(
        defaultCategory: BlockCategory,
        target: String,
        modifiers: ParsedModifiers
    ): BlockCategory {
        if (modifiers.isPopup) return BlockCategory.POPUPS
        if (defaultCategory == BlockCategory.MALWARE || defaultCategory == BlockCategory.TRACKERS) {
            return defaultCategory
        }
        val lower = target.lowercase()
        return when {
            lower.contains("popunder") || lower.contains("pop-under") || lower.contains("popads") ||
                lower.contains("popcash") -> BlockCategory.POPUPS
            lower.contains("vast") || lower.contains("vmap") || lower.contains("ima") -> BlockCategory.VIDEO_ADS
            lower.contains("fingerprint") || lower.contains("fpjs") -> BlockCategory.FINGERPRINT
            lower.contains("analytics") || lower.contains("pixel") || lower.contains("telemetry") -> BlockCategory.TRACKERS
            else -> defaultCategory
        }
    }

    internal fun isSafeCosmeticSelector(rawSelector: String): Boolean {
        val sel = rawSelector.trim()
        if (sel.isEmpty() || sel.length > 180) return false
        val lower = sel.lowercase()
        if (lower in UNSAFE_GENERIC_SELECTORS) return false
        // Reject CSS injection / script-bearing strings or overly broad wildcard selectors
        if (lower.contains('{') || lower.contains('}') || lower.contains('<') || lower.contains('>') && sel.trim() == "*") {
            return false
        }
        if (lower == "*" || lower == "body" || lower == "html") return false
        if (lower.contains("javascript:") || lower.contains("expression(") || lower.contains("url(")) return false
        // Avoid generic substring attribute selectors matching solely "ad"
        if (lower == "[class*=\"ad\"]" || lower == "[id*=\"ad\"]" ||
            lower == "[class*='ad']" || lower == "[id*='ad']"
        ) {
            return false
        }
        // Reject selectors with :has() or complex procedural pseudo-classes unsupported on older WebViews
        if (lower.contains(":has-text") || lower.contains(":xpath") || lower.contains(":-abp-")) {
            return false
        }
        return true
    }

    private fun extractHostRule(afterDoublePipe: String): String? {
        val beforeModifiers = afterDoublePipe.substringBefore('$')
        val endIdx = beforeModifiers.indexOfAny(charArrayOf('^', '/'))
        val hostPart = if (endIdx >= 0) {
            if (beforeModifiers[endIdx] == '/') return null
            beforeModifiers.substring(0, endIdx)
        } else {
            beforeModifiers
        }
        return normalizeDomain(hostPart)
    }

    internal fun normalizeDomain(raw: String): String? {
        val clean = raw.trim().lowercase().removePrefix("www.").trimEnd('.')
        if (clean.isEmpty() || clean in IGNORED_HOSTS || clean.length > 253) return null
        if (!DOMAIN_REGEX.matches(clean)) return null
        return clean
    }
}
