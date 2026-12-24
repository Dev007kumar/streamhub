package com.example.downloader.plugins

import com.example.downloader.model.MediaKind
import com.example.downloader.model.MediaTrack
import com.example.downloader.model.ProxyConfig
import com.example.downloader.model.SubtitleTrack
import com.example.downloader.network.HttpDownloadEngine

enum class PluginCategory(val label: String) {
    CRAWLER("Crawler"),
    HLS_PARSER("HLS"),
    DASH_PARSER("DASH"),
    NETWORK_MONITOR("Network"),
    DOM_DETECTOR("DOM"),
    GENERIC_MEDIA("Generic")
}

enum class PluginHealthStatus(val label: String) {
    READY("Ready"),
    EXTRACTING("Running"),
    MATCHED("Active"),
    ERROR("Error"),
    DISABLED("Disabled")
}

data class PluginExtractionRequest(
    val url: String,
    val pageUrl: String = "",
    val htmlContent: String? = null,
    val manifestContent: String? = null,
    val mimeType: String? = null,
    val title: String = "",
    val thumbnailUrl: String? = null,
    val durationMs: Long = -1L,
    val width: Int = 0,
    val height: Int = 0,
    val cookies: String? = null,
    val userAgent: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val isDrmHint: Boolean = false,
    val sourceKind: String = "DIRECT"
)

data class ExtractedMediaResource(
    val url: String,
    val pageUrl: String = "",
    val title: String = "",
    val mimeType: String? = null,
    val kind: MediaKind = MediaKind.DIRECT_VIDEO,
    val formatLabel: String = "MP4",
    val thumbnailUrl: String? = null,
    val durationMs: Long = -1L,
    val width: Int = 0,
    val height: Int = 0,
    val sizeBytes: Long = -1L,
    val bandwidthBps: Long = 0L,
    val qualityLabel: String = "",
    val audioTracks: List<MediaTrack> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val cookies: String? = null,
    val userAgent: String? = null,
    val isDrmProtected: Boolean = false,
    val drmReason: String? = null,
    val pluginId: String = "",
    val pluginName: String = "",
    val sourceKind: String = "DOM"
)

data class PluginExtractionResult(
    val resources: List<ExtractedMediaResource> = emptyList(),
    val handled: Boolean = false,
    val errorMessage: String? = null,
    val note: String? = null
)

data class PluginDiagnostics(
    val pluginId: String,
    val name: String,
    val version: String,
    val category: PluginCategory,
    val supportedWebsites: String,
    val enabled: Boolean = true,
    val isRemoteRulePack: Boolean = false,
    val status: PluginHealthStatus = PluginHealthStatus.READY,
    val matchCount: Int = 0,
    val extractedCount: Int = 0,
    val errorCount: Int = 0,
    val lastError: String? = null,
    val lastSuccessAtMs: Long = 0L,
    val lastExtractedUrl: String? = null
)

/**
 * Safe, non-executable declarative extraction rule pack entry.
 * Updates independently from the APK via validated JSON — never loads executable code.
 */
data class DeclarativeCrawlerRule(
    val id: String,
    val name: String,
    val version: String,
    val supportedWebsites: String,
    val hostPatterns: List<String>,
    val pathPatterns: List<String> = emptyList(),
    val mediaUrlRegexes: List<String> = emptyList(),
    val titleMetaKeys: List<String> = listOf("og:title", "twitter:title"),
    val thumbnailMetaKeys: List<String> = listOf("og:image", "twitter:image"),
    val drmKeywords: List<String> = listOf("widevine", "playready", "fairplay", "drm"),
    val accessNote: String? = null,
    val enabled: Boolean = true
)

data class PluginRulePack(
    val schemaVersion: Int = 1,
    val packVersion: String = "1.0.0",
    val updatedAtMs: Long = System.currentTimeMillis(),
    val rules: List<DeclarativeCrawlerRule> = emptyList()
)

data class PluginUpdateStatus(
    val packVersion: String = "bundled-1.0.0",
    val loadedRuleCount: Int = 0,
    val lastUpdatedAtMs: Long = 0L,
    val lastError: String? = null,
    val isUpdating: Boolean = false,
    val updateFeedUrl: String = ""
)

/**
 * JDownloader-inspired modular media plugin contract.
 * Plugins must ONLY extract authorized resources using real platform APIs and MUST NEVER
 * fabricate URLs or bypass DRM, paywalls, or authentication.
 */
interface MediaPlugin {
    val id: String
    val name: String
    val version: String
    val category: PluginCategory
    val priority: Int
    val supportedWebsites: String
    val isRemoteRulePack: Boolean get() = false

    fun matches(request: PluginExtractionRequest): Boolean

    suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): PluginExtractionResult
}
