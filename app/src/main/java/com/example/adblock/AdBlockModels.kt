package com.example.adblock

/**
 * Shared types for StreamHub's modular Ad Blocker & Privacy Engine.
 */
enum class BlockCategory(val label: String) {
    ADS("Ads"),
    TRACKERS("Trackers"),
    POPUPS("Pop-ups"),
    REDIRECTS("Redirects"),
    VIDEO_ADS("Video Ads"),
    MALWARE("Malware"),
    FINGERPRINT("Fingerprinting"),
    COSMETIC("Cosmetic")
}

enum class PrivacyLevel(val id: String, val label: String) {
    STANDARD("standard", "Standard"),
    STRICT("strict", "Strict"),
    CUSTOM("custom", "Custom");

    companion object {
        fun fromId(id: String?): PrivacyLevel = entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

enum class ResourceKind(val estimatedBytes: Long) {
    SCRIPT(46_080L),
    IMAGE(87_040L),
    STYLESHEET(24_576L),
    XHR_FETCH(4_096L),
    SUBDOCUMENT(36_864L),
    MEDIA(524_288L),
    PING_BEACON(1_024L),
    DOCUMENT(20_480L),
    OTHER(18_432L)
}

data class FilterDecision(
    val blocked: Boolean,
    val category: BlockCategory? = null,
    val ruleSource: String? = null,
    val matchedRule: String? = null,
    val estimatedBytesSaved: Long = 0L,
    val reason: String? = null
) {
    companion object {
        val ALLOW = FilterDecision(blocked = false)
    }
}

data class PopupDecision(
    val allow: Boolean,
    val promptUser: Boolean = false,
    val reason: String,
    val category: BlockCategory = BlockCategory.POPUPS
)

data class RedirectDecision(
    val block: Boolean,
    val reason: String? = null,
    val category: BlockCategory = BlockCategory.REDIRECTS,
    val hopCount: Int = 0
)

data class AdBlockSiteConfig(
    val host: String,
    val enabled: Boolean = true,
    val blockAds: Boolean = true,
    val blockPopups: Boolean = true,
    val blockTrackers: Boolean = true,
    val blockCosmetic: Boolean = true,
    val blockRedirects: Boolean = true,
    val blockVideoAds: Boolean = true,
    val allowlisted: Boolean = false,
    val temporaryDisableUntilMs: Long = 0L
) {
    fun isTemporarilyDisabled(nowMs: Long = System.currentTimeMillis()): Boolean {
        return temporaryDisableUntilMs > nowMs
    }

    fun isProtectionActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        return enabled && !allowlisted && !isTemporarilyDisabled(nowMs)
    }
}

data class FilterListDescriptor(
    val id: String,
    val name: String,
    val url: String,
    val defaultCategory: BlockCategory,
    val licenseNote: String
)

data class FilterListStatus(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean,
    val ruleCount: Int,
    val lastUpdatedMs: Long,
    val sha256: String,
    val lastError: String? = null
)

data class FilterListUpdateState(
    val isUpdating: Boolean = false,
    val lastRefreshMs: Long = 0L,
    val totalRuleCount: Int = 0,
    val lastError: String? = null,
    val statuses: List<FilterListStatus> = emptyList()
)

data class AdBlockSiteStats(
    val adsBlocked: Long = 0L,
    val trackersBlocked: Long = 0L,
    val popupsBlocked: Long = 0L,
    val redirectsBlocked: Long = 0L,
    val videoAdsBlocked: Long = 0L,
    val malwareBlocked: Long = 0L,
    val estimatedBytesSaved: Long = 0L
) {
    val totalBlocked: Long
        get() = adsBlocked + trackersBlocked + popupsBlocked + redirectsBlocked + videoAdsBlocked + malwareBlocked
}

data class AdBlockStatsSnapshot(
    val totalBlocked: Long = 0L,
    val adsBlocked: Long = 0L,
    val trackersBlocked: Long = 0L,
    val popupsBlocked: Long = 0L,
    val redirectsBlocked: Long = 0L,
    val videoAdsBlocked: Long = 0L,
    val malwareBlocked: Long = 0L,
    val fingerprintBlocked: Long = 0L,
    val estimatedBytesSaved: Long = 0L,
    val todayKey: String = "",
    val todayBlocked: Long = 0L,
    val perSite: Map<String, AdBlockSiteStats> = emptyMap(),
    val topBlockedDomains: List<Pair<String, Long>> = emptyList()
)

data class AdBlockDiagnostics(
    val engineEnabled: Boolean,
    val privacyLevel: PrivacyLevel,
    val totalNetworkRules: Int,
    val totalExceptionRules: Int,
    val totalPathRules: Int,
    val totalCosmeticSelectors: Int,
    val customRuleCount: Int,
    val allowlistedDomainCount: Int,
    val lastListRefreshMs: Long,
    val activeLists: Int,
    val lastError: String?
)

internal object AdBlockHostUtils {
    private val IPV4_REGEX = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")
    private val MULTI_LABEL_TLDS = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "com.au", "net.au", "org.au",
        "co.jp", "co.kr", "co.in", "co.nz", "co.za",
        "com.br", "com.mx", "com.tr", "com.ar",
        "de5.net", "eu.org", "github.io", "pages.dev", "vercel.app", "netlify.app", "workers.dev"
    )

    fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        val parsed = runCatching { java.net.URI(trimmed).host }.getOrNull()
            ?: runCatching {
                java.net.URI(trimmed.substringBefore('#').substringBefore('?')).host
            }.getOrNull()
        return normalizeHost(parsed)
    }

    fun normalizeHost(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim().lowercase().trimEnd('.').removePrefix("www.")
        if (clean.isEmpty() || clean.length > 253) return null
        return clean
    }

    fun registrableDomain(host: String): String {
        val clean = host.lowercase().trimEnd('.').removePrefix("www.")
        val bare = clean.removeSurrounding("[", "]")
        if (IPV4_REGEX.matches(bare) || bare.contains(':')) return clean
        val parts = clean.split('.')
        if (parts.size <= 2) return clean
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (MULTI_LABEL_TLDS.contains(lastTwo) && parts.size >= 3) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    fun isSameSite(hostA: String?, hostB: String?): Boolean {
        val a = normalizeHost(hostA) ?: return false
        val b = normalizeHost(hostB) ?: return false
        if (a == b) return true
        return registrableDomain(a) == registrableDomain(b)
    }

    fun matchesDomainSet(host: String, domainSet: Set<String>): Boolean {
        if (domainSet.isEmpty()) return false
        var candidate = host.lowercase().trimEnd('.').removePrefix("www.")
        while (candidate.contains('.')) {
            if (domainSet.contains(candidate)) return true
            candidate = candidate.substringAfter('.')
        }
        return false
    }

    fun isIpAddress(host: String): Boolean {
        val bare = host.removeSurrounding("[", "]")
        return IPV4_REGEX.matches(bare) || bare.contains(':')
    }

    fun inferResourceKind(url: String, acceptHeader: String? = null, destHeader: String? = null): ResourceKind {
        val dest = destHeader?.lowercase().orEmpty()
        when (dest) {
            "script" -> return ResourceKind.SCRIPT
            "image" -> return ResourceKind.IMAGE
            "style" -> return ResourceKind.STYLESHEET
            "video", "audio" -> return ResourceKind.MEDIA
            "iframe", "frame" -> return ResourceKind.SUBDOCUMENT
            "document" -> return ResourceKind.DOCUMENT
            "beacon" -> return ResourceKind.PING_BEACON
        }
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".js") || path.endsWith(".mjs") -> ResourceKind.SCRIPT
            path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".svg") ||
                path.endsWith(".ico") -> ResourceKind.IMAGE
            path.endsWith(".css") -> ResourceKind.STYLESHEET
            path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".m3u8") ||
                path.endsWith(".mpd") || path.endsWith(".ts") || path.endsWith(".m4s") -> ResourceKind.MEDIA
            path.endsWith(".html") || path.endsWith(".htm") -> ResourceKind.SUBDOCUMENT
            acceptHeader?.contains("image/", ignoreCase = true) == true -> ResourceKind.IMAGE
            acceptHeader?.contains("javascript", ignoreCase = true) == true -> ResourceKind.SCRIPT
            acceptHeader?.contains("text/css", ignoreCase = true) == true -> ResourceKind.STYLESHEET
            acceptHeader?.contains("video/", ignoreCase = true) == true ||
                acceptHeader?.contains("audio/", ignoreCase = true) == true -> ResourceKind.MEDIA
            acceptHeader?.contains("json", ignoreCase = true) == true -> ResourceKind.XHR_FETCH
            else -> ResourceKind.OTHER
        }
    }
}
