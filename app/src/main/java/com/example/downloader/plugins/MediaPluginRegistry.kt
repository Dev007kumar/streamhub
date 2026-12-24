package com.example.downloader.plugins

import com.example.downloader.model.ProxyConfig
import com.example.downloader.network.HttpDownloadEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Centralized JDownloader-style Plugin Registry & Fallback Orchestrator.
 * - Selects the highest-priority enabled plugin(s) matching URL, site, and resource type.
 * - Automatically falls back from website-specific crawlers → HLS/DASH parsers →
 *   Network/DOM detectors → Generic direct media detector.
 * - Tracks live per-plugin diagnostics (version, status, match/extract/error counts, last success).
 */
class MediaPluginRegistry(
    private val httpEngine: HttpDownloadEngine
) {
    private val plugins = CopyOnWriteArrayList<MediaPlugin>()
    private val disabledPluginIds = ConcurrentHashMap.newKeySet<String>()
    private val diagnosticsById = ConcurrentHashMap<String, PluginDiagnostics>()

    private val _diagnosticsFlow = MutableStateFlow<List<PluginDiagnostics>>(emptyList())
    val diagnosticsFlow: StateFlow<List<PluginDiagnostics>> = _diagnosticsFlow.asStateFlow()

    init {
        registerDefaultPlugins()
    }

    private fun registerDefaultPlugins() {
        register(ArchiveOrgCrawlerPlugin())
        register(WikimediaCommonsCrawlerPlugin())
        register(VimeoCrawlerPlugin())
        register(DailymotionCrawlerPlugin())
        register(OpenGraphVideoCrawlerPlugin())
        register(HlsPlugin())
        register(DashPlugin())
        register(NetworkMonitorPlugin())
        register(DomVideoDetectionPlugin())
        register(GenericMediaPlugin())
    }

    fun register(plugin: MediaPlugin) {
        plugins.removeAll { it.id == plugin.id }
        plugins.add(plugin)
        plugins.sortByDescending { it.priority }
        diagnosticsById.compute(plugin.id) { _, existing ->
            val enabled = plugin.id !in disabledPluginIds
            if (existing != null) {
                existing.copy(
                    name = plugin.name,
                    version = plugin.version,
                    category = plugin.category,
                    supportedWebsites = plugin.supportedWebsites,
                    enabled = enabled,
                    isRemoteRulePack = plugin.isRemoteRulePack,
                    status = if (enabled) existing.status else PluginHealthStatus.DISABLED
                )
            } else {
                PluginDiagnostics(
                    pluginId = plugin.id,
                    name = plugin.name,
                    version = plugin.version,
                    category = plugin.category,
                    supportedWebsites = plugin.supportedWebsites,
                    enabled = enabled,
                    isRemoteRulePack = plugin.isRemoteRulePack,
                    status = if (enabled) PluginHealthStatus.READY else PluginHealthStatus.DISABLED
                )
            }
        }
        publishDiagnostics()
    }

    fun replaceRemoteRulePlugins(remotePlugins: List<DeclarativeCrawlerPlugin>) {
        val staleIds = plugins.filter { it.isRemoteRulePack }.map { it.id }.toSet()
        plugins.removeAll { it.isRemoteRulePack }
        staleIds.forEach { id ->
            if (remotePlugins.none { it.id == id }) {
                diagnosticsById.remove(id)
            }
        }
        remotePlugins.forEach { register(it) }
        publishDiagnostics()
    }

    fun allPlugins(): List<MediaPlugin> = plugins.toList()

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        if (enabled) disabledPluginIds.remove(pluginId) else disabledPluginIds.add(pluginId)
        diagnosticsById.computeIfPresent(pluginId) { _, d ->
            d.copy(
                enabled = enabled,
                status = if (enabled) PluginHealthStatus.READY else PluginHealthStatus.DISABLED
            )
        }
        publishDiagnostics()
    }

    fun isPluginEnabled(pluginId: String): Boolean = pluginId !in disabledPluginIds

    fun selectPluginsFor(request: PluginExtractionRequest): List<MediaPlugin> =
        plugins.filter { it.id !in disabledPluginIds && runCatching { it.matches(request) }.getOrDefault(false) }

    /**
     * Resolves downloadable media using priority-ordered plugins with automatic fallback:
     * 1. Website-specific CRAWLER plugins matching the page/URL.
     * 2. Specialized manifest plugins (HLS_PARSER / DASH_PARSER) when no crawler yielded results.
     * 3. Browser observation plugins (NETWORK_MONITOR / DOM_DETECTOR).
     * 4. GENERIC_MEDIA direct file detector.
     */
    suspend fun extract(
        request: PluginExtractionRequest,
        proxyConfig: ProxyConfig = ProxyConfig(),
        runAllMatchingCrawlers: Boolean = false
    ): List<ExtractedMediaResource> {
        val matching = selectPluginsFor(request)
        if (matching.isEmpty()) return emptyList()

        val collected = mutableListOf<ExtractedMediaResource>()
        val crawlers = matching.filter { it.category == PluginCategory.CRAWLER }
        val parsers = matching.filter { it.category == PluginCategory.HLS_PARSER || it.category == PluginCategory.DASH_PARSER }
        val observers = matching.filter { it.category == PluginCategory.NETWORK_MONITOR || it.category == PluginCategory.DOM_DETECTOR }
        val generics = matching.filter { it.category == PluginCategory.GENERIC_MEDIA }

        // 1. Website crawlers (skip remote/HTML fetch when we're just classifying a raw direct/manifest URL unless requested)
        val shouldRunCrawlers = runAllMatchingCrawlers ||
            !request.htmlContent.isNullOrBlank() ||
            !request.manifestContent.isNullOrBlank()
        if (shouldRunCrawlers) {
            for (plugin in crawlers) {
                val res = invokePlugin(plugin, request, proxyConfig)
                if (res.resources.isNotEmpty()) {
                    collected.addAll(res.resources)
                    if (!runAllMatchingCrawlers) break
                }
            }
        }

        // 2. Specialized HLS/DASH manifest parsers
        if (collected.isEmpty()) {
            for (plugin in parsers) {
                val res = invokePlugin(plugin, request, proxyConfig)
                if (res.resources.isNotEmpty()) {
                    collected.addAll(res.resources)
                    break
                }
            }
        }

        // 3. Fallback: Network Monitor & DOM Detector plugins
        if (collected.isEmpty()) {
            for (plugin in observers) {
                val res = invokePlugin(plugin, request, proxyConfig)
                if (res.resources.isNotEmpty()) {
                    collected.addAll(res.resources)
                    break
                }
            }
        }

        // 4. Final fallback: Generic direct media detector
        if (collected.isEmpty()) {
            for (plugin in generics) {
                val res = invokePlugin(plugin, request, proxyConfig)
                if (res.resources.isNotEmpty()) {
                    collected.addAll(res.resources)
                    break
                }
            }
        }

        return collected
    }

    /**
     * Explicit page-crawl entry point (used when the user enters or refreshes a webpage URL
     * in a crawler-supported site or clicks "Scan Page").
     */
    suspend fun crawlPage(
        pageUrl: String,
        htmlContent: String? = null,
        cookies: String? = null,
        userAgent: String? = null,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): List<ExtractedMediaResource> {
        val req = PluginExtractionRequest(
            url = pageUrl,
            pageUrl = pageUrl,
            htmlContent = htmlContent,
            cookies = cookies,
            userAgent = userAgent,
            sourceKind = "CRAWLER"
        )
        return extract(req, proxyConfig = proxyConfig, runAllMatchingCrawlers = true)
    }

    /**
     * Runs a specific plugin directly (used by HLS/DASH deep inspection and unit tests)
     * while updating its diagnostics cleanly.
     */
    suspend fun invokePlugin(
        plugin: MediaPlugin,
        request: PluginExtractionRequest,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): PluginExtractionResult {
        if (plugin.id !in disabledPluginIds) {
            diagnosticsById.computeIfPresent(plugin.id) { _, d ->
                d.copy(status = PluginHealthStatus.EXTRACTING, matchCount = d.matchCount + 1)
            }
            publishDiagnostics()
        }

        val result = runCatching { plugin.extract(request, httpEngine, proxyConfig) }
            .getOrElse { err ->
                PluginExtractionResult(handled = false, errorMessage = err.message ?: "Plugin exception")
            }

        val now = System.currentTimeMillis()
        diagnosticsById.computeIfPresent(plugin.id) { _, d ->
            when {
                result.resources.isNotEmpty() && result.errorMessage == null -> d.copy(
                    status = PluginHealthStatus.MATCHED,
                    extractedCount = d.extractedCount + result.resources.size,
                    lastSuccessAtMs = now,
                    lastExtractedUrl = result.resources.first().url,
                    lastError = null
                )
                result.errorMessage != null -> d.copy(
                    status = PluginHealthStatus.ERROR,
                    errorCount = d.errorCount + 1,
                    lastError = result.errorMessage
                )
                else -> d.copy(
                    status = if (d.enabled) PluginHealthStatus.READY else PluginHealthStatus.DISABLED,
                    lastError = result.note
                )
            }
        }
        publishDiagnostics()
        return result
    }

    fun diagnosticsSnapshot(): List<PluginDiagnostics> = diagnosticsById.values
        .sortedWith(compareBy<PluginDiagnostics> { it.category.ordinal }.thenBy { it.name })

    private fun publishDiagnostics() {
        _diagnosticsFlow.value = diagnosticsSnapshot()
    }
}
