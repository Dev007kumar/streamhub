package com.example.downloader.detector

import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.example.downloader.data.DetectedVideoEntity
import com.example.downloader.data.DownloadDao
import com.example.downloader.model.DetectedMedia
import com.example.downloader.model.MediaKind
import com.example.downloader.model.ProxyConfig
import com.example.downloader.model.SubtitleTrack
import com.example.downloader.network.DownloadEngineException
import com.example.downloader.network.HttpDownloadEngine
import com.example.downloader.plugins.ExtractedMediaResource
import com.example.downloader.plugins.MediaPluginRegistry
import com.example.downloader.plugins.PluginCategory
import com.example.downloader.plugins.PluginExtractionRequest
import com.example.downloader.streaming.DashParser
import com.example.downloader.streaming.HlsParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Advanced Multi-Video Detection & Collection Engine:
 * - Continuously discovers multiple independent video assets per webpage (1, 5, 10, 50+).
 * - Combines HTML5 DOM/MutationObserver, lazy-load attributes, JSON-LD/script hints,
 *   PerformanceObserver, passive fetch/XHR URL notices, and WebView WebResourceRequest hooks.
 * - Filters out individual HLS/DASH/fMP4 segments so segments never clutter the collection.
 * - Groups multiple resolutions & formats belonging to the same video using collision-safe keys.
 * - Marks DRM, auth requirements, streaming manifests, and download availability accurately.
 * - Persists collection metadata locally in Room when [attachDao] is configured.
 */
class VideoDetectionEngine(
    private val httpEngine: HttpDownloadEngine,
    private val minMediaSizeBytes: Long = DEFAULT_MIN_MEDIA_SIZE_BYTES,
    private val autoProbeSize: Boolean = true
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var dao: DownloadDao? = null
    private var pluginRegistry: MediaPluginRegistry? = null

    private val detectedByKey = ConcurrentHashMap<String, DetectedMedia>()
    private val groupsByKey = ConcurrentHashMap<String, VideoFormatGroup>()
    private val redirectMap = ConcurrentHashMap<String, String>()
    private val tabActiveUrls = ConcurrentHashMap<Long, String>()
    private val probedSizeUrls = ConcurrentHashMap.newKeySet<String>()

    private val _detectedFlow = MutableStateFlow<List<DetectedMedia>>(emptyList())
    val detectedFlow: StateFlow<List<DetectedMedia>> = _detectedFlow.asStateFlow()

    private val _collectionsFlow = MutableStateFlow<List<VideoFormatGroup>>(emptyList())
    val collectionsFlow: StateFlow<List<VideoFormatGroup>> = _collectionsFlow.asStateFlow()

    private val _detectionState = MutableStateFlow(DetectionState.ACTIVE)
    val detectionState: StateFlow<DetectionState> = _detectionState.asStateFlow()

    private val _activePageUrl = MutableStateFlow("")
    val activePageUrl: StateFlow<String> = _activePageUrl.asStateFlow()

    fun attachPluginRegistry(registry: MediaPluginRegistry) {
        pluginRegistry = registry
    }

    /**
     * Runs matching website crawler plugins (with OpenGraph/HTML fallback) for a webpage URL
     * and feeds every extracted authorized media resource into the unified LinkGrabber.
     */
    suspend fun crawlPageWithPlugins(
        pageUrl: String,
        htmlContent: String? = null,
        cookies: String? = null,
        userAgent: String? = null,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): Int = withContext(Dispatchers.IO) {
        if (!isMonitoringActive()) return@withContext 0
        val registry = pluginRegistry ?: return@withContext 0
        val resources = registry.crawlPage(pageUrl, htmlContent, cookies, userAgent, proxyConfig)
        resources.forEach { ingestExtractedResource(it) }
        resources.size
    }

    fun hasCrawlerForUrl(pageUrl: String): Boolean {
        val registry = pluginRegistry ?: return false
        val req = PluginExtractionRequest(url = pageUrl, pageUrl = pageUrl, sourceKind = "CRAWLER")
        return registry.selectPluginsFor(req).any { it.category == PluginCategory.CRAWLER }
    }

    /**
     * Ingests a structured [ExtractedMediaResource] emitted by any modular plugin into the
     * unified LinkGrabber with duplicate removal, variant grouping, and Room persistence.
     */
    fun ingestExtractedResource(resource: ExtractedMediaResource): DetectedMedia? {
        val registered = registerCandidate(
            url = resource.url,
            pageUrl = resource.pageUrl,
            title = resource.title,
            mimeType = resource.mimeType,
            thumbnailUrl = resource.thumbnailUrl,
            durationMs = resource.durationMs,
            width = resource.width,
            height = resource.height,
            cookies = resource.cookies,
            userAgent = resource.userAgent,
            subtitleTracks = resource.subtitleTracks,
            isDrmHint = resource.isDrmProtected,
            sourceKind = if (resource.pluginName.isNotBlank()) "${resource.sourceKind}:${resource.pluginName}" else resource.sourceKind,
            bypassPauseCheck = true,
            knownSizeBytes = resource.sizeBytes,
            knownBandwidthBps = resource.bandwidthBps,
            knownDrmReason = resource.drmReason
        )
        return registered
    }

    fun attachDao(downloadDao: DownloadDao) {
        dao = downloadDao
        scope.launch {
            runCatching {
                val saved = downloadDao.getAllDetectedVideos()
                saved.forEach { entity ->
                    if (!groupsByKey.containsKey(entity.groupKey)) {
                        val variants = decodeVariantsJson(entity.variantsJson)
                            .filterNot { isTooSmall(it.sizeBytes) }
                        if (variants.isNotEmpty()) {
                            groupsByKey[entity.groupKey] = VideoFormatGroup(
                                groupKey = entity.groupKey,
                                title = entity.title,
                                pageUrl = entity.pageUrl,
                                thumbnailUrl = entity.thumbnailUrl,
                                durationMs = entity.durationMs,
                                variants = variants,
                                availability = runCatching { VideoAvailability.valueOf(entity.availability) }
                                    .getOrDefault(VideoAvailability.DOWNLOADABLE),
                                drmReason = entity.drmReason,
                                detectedAtMs = entity.detectedAtMs,
                                sourceKind = entity.sourceKind
                            )
                        } else {
                            runCatching { downloadDao.deleteDetectedByGroupKey(entity.groupKey) }
                        }
                    }
                }
                publish()
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        _detectionState.value = if (enabled) DetectionState.ACTIVE else DetectionState.DISABLED
    }

    fun pauseMonitoring() {
        if (_detectionState.value != DetectionState.DISABLED) {
            _detectionState.value = DetectionState.PAUSED
        }
    }

    fun resumeMonitoring() {
        _detectionState.value = DetectionState.ACTIVE
    }

    fun isMonitoringActive(): Boolean = _detectionState.value == DetectionState.ACTIVE

    fun setActivePageUrl(tabId: Long, pageUrl: String) {
        val clean = pageUrl.substringBefore('#')
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
            tabActiveUrls[tabId] = clean
            _activePageUrl.value = clean
        }
    }

    fun onTabClosed(tabId: Long) {
        tabActiveUrls.remove(tabId)
    }

    fun onRedirectObserved(fromUrl: String, toUrl: String) {
        if (fromUrl.isNotBlank() && toUrl.isNotBlank() && fromUrl != toUrl) {
            redirectMap[MediaUrlClassifier.normalizeUrl(fromUrl)] = toUrl
        }
    }

    /**
     * Registers a candidate media resource from DOM/script/network observation.
     * Respects monitoring state, filters out individual streaming segments, deduplicates,
     * and groups multiple resolutions/formats belonging to the same logical video.
     */
    fun registerCandidate(
        url: String,
        pageUrl: String = "",
        title: String = "",
        mimeType: String? = null,
        thumbnailUrl: String? = null,
        durationMs: Long = -1L,
        width: Int = 0,
        height: Int = 0,
        cookies: String? = null,
        userAgent: String? = null,
        subtitleTracks: List<SubtitleTrack> = emptyList(),
        isDrmHint: Boolean = false,
        sourceKind: String = "DOM",
        bypassPauseCheck: Boolean = false,
        knownSizeBytes: Long = -1L,
        knownBandwidthBps: Long = 0L,
        knownDrmReason: String? = null
    ): DetectedMedia? {
        if (!bypassPauseCheck && !isMonitoringActive()) return null
        val rawUrl = url.trim()
        if (rawUrl.isEmpty()) return null

        val cleanUrl = redirectMap[MediaUrlClassifier.normalizeUrl(rawUrl)] ?: rawUrl
        val kind = MediaUrlClassifier.classify(cleanUrl, mimeType, isDrmHint) ?: return null
        val normalized = MediaUrlClassifier.normalizeUrl(cleanUrl)

        val effectivePageUrl = pageUrl.ifBlank { _activePageUrl.value }
        val inferredHeight = if (height > 0) height else MediaUrlClassifier.inferResolutionFromUrl(cleanUrl)
        val formatLabel = MediaUrlClassifier.formatLabel(cleanUrl, mimeType, kind)
        val drmReason = knownDrmReason ?: when {
            isDrmHint -> "Protected media stream (EME/DRM detected)"
            kind == MediaKind.UNSUPPORTED_OR_DRM -> MediaUrlClassifier.detectDrmReason(cleanUrl, mimeType)
            else -> null
        }

        val inferredFileName = HttpDownloadEngine.resolveFileName(cleanUrl, null, mimeType).let { raw ->
            if (title.isNotBlank() && raw.startsWith("download_")) {
                val ext = raw.substringAfterLast('.', "")
                val safeTitle = sanitizeTitle(title)
                if (ext.isNotEmpty() && ext.length <= 5) "$safeTitle.$ext" else safeTitle
            } else {
                raw
            }
        }

        // Update flat backward-compatible list
        val existingFlat = detectedByKey[normalized]
        val effectiveSize = if (knownSizeBytes > 0L) knownSizeBytes else (existingFlat?.sizeBytes ?: -1L)
        if (isTooSmall(knownSizeBytes) || (knownSizeBytes <= 0L && isTooSmall(existingFlat?.sizeBytes ?: -1L))) {
            return null
        }

        val mergedFlat = DetectedMedia(
            id = existingFlat?.id ?: java.util.UUID.randomUUID().toString(),
            url = cleanUrl,
            pageUrl = effectivePageUrl.ifBlank { existingFlat?.pageUrl.orEmpty() },
            title = title.ifBlank { existingFlat?.title.orEmpty() }.ifBlank { inferredFileName },
            fileName = existingFlat?.fileName?.takeIf { it.isNotBlank() } ?: inferredFileName,
            thumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() } ?: existingFlat?.thumbnailUrl,
            mimeType = mimeType?.takeIf { it.isNotBlank() } ?: existingFlat?.mimeType,
            kind = if (existingFlat?.kind == MediaKind.UNSUPPORTED_OR_DRM || kind == MediaKind.UNSUPPORTED_OR_DRM) {
                MediaKind.UNSUPPORTED_OR_DRM
            } else {
                kind
            },
            sizeBytes = effectiveSize,
            durationMs = if (durationMs > 0L) durationMs else existingFlat?.durationMs ?: -1L,
            width = if (width > 0) width else existingFlat?.width ?: 0,
            height = if (inferredHeight > 0) inferredHeight else existingFlat?.height ?: 0,
            cookies = cookies ?: existingFlat?.cookies,
            userAgent = userAgent ?: existingFlat?.userAgent,
            referer = effectivePageUrl.ifBlank { existingFlat?.referer },
            videoTracks = existingFlat?.videoTracks.orEmpty(),
            audioTracks = existingFlat?.audioTracks.orEmpty(),
            subtitleTracks = (existingFlat?.subtitleTracks.orEmpty() + subtitleTracks).distinctBy { it.url },
            drmReason = drmReason ?: existingFlat?.drmReason,
            detectedAtMs = existingFlat?.detectedAtMs ?: System.currentTimeMillis()
        )
        detectedByKey[normalized] = mergedFlat

        // Update smart grouped collection
        val groupKey = MediaUrlClassifier.computeGroupKey(
            url = cleanUrl,
            pageUrl = effectivePageUrl,
            title = title,
            durationMs = durationMs,
            kind = kind
        )
        val newVariant = VideoVariant(
            url = cleanUrl,
            normalizedUrl = normalized,
            formatLabel = formatLabel,
            mimeType = mimeType ?: existingFlat?.mimeType,
            kind = kind,
            width = width,
            height = inferredHeight,
            bandwidthBps = knownBandwidthBps,
            sizeBytes = effectiveSize,
            qualityLabel = if (inferredHeight > 0) "${inferredHeight}p" else formatLabel,
            referer = effectivePageUrl.ifBlank { null },
            cookies = cookies,
            userAgent = userAgent,
            isDrmProtected = kind == MediaKind.UNSUPPORTED_OR_DRM || isDrmHint
        )

        val existingGroup = groupsByKey[groupKey]
        val updatedGroup = if (existingGroup != null) {
            val updatedVariants = mergeVariants(existingGroup.variants, newVariant)
            val availability = resolveAvailability(updatedVariants, drmReason ?: existingGroup.drmReason)
            existingGroup.copy(
                title = pickBetterTitle(existingGroup.title, title.ifBlank { inferredFileName }),
                thumbnailUrl = existingGroup.thumbnailUrl?.takeIf { it.isNotBlank() } ?: thumbnailUrl?.takeIf { it.isNotBlank() },
                durationMs = if (durationMs > 0L) durationMs else existingGroup.durationMs,
                variants = updatedVariants,
                subtitleTracks = (existingGroup.subtitleTracks + subtitleTracks).distinctBy { it.url },
                availability = availability,
                drmReason = drmReason ?: existingGroup.drmReason
            )
        } else {
            val availability = resolveAvailability(listOf(newVariant), drmReason)
            VideoFormatGroup(
                groupKey = groupKey,
                title = title.ifBlank { inferredFileName },
                pageUrl = effectivePageUrl,
                thumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() },
                durationMs = durationMs,
                variants = listOf(newVariant),
                subtitleTracks = subtitleTracks.distinctBy { it.url },
                availability = availability,
                drmReason = drmReason,
                sourceKind = sourceKind
            )
        }
        groupsByKey[groupKey] = updatedGroup
        persistGroupAsync(updatedGroup)
        publish()

        // Silently probe unprobed direct video/audio files so tiny KB files are dropped automatically.
        if (autoProbeSize && effectiveSize <= 0L && (kind == MediaKind.DIRECT_VIDEO || kind == MediaKind.AUDIO_FILE) && !newVariant.isDrmProtected) {
            scheduleSizeProbe(groupKey, newVariant)
        }

        // Record non-plugin direct/DOM/network candidates into plugin diagnostics (skips re-entrancy for plugin-emitted items)
        if (!sourceKind.contains(":")) {
            val reg = pluginRegistry
            if (reg != null) {
                scope.launch {
                    val req = PluginExtractionRequest(
                        url = cleanUrl,
                        pageUrl = effectivePageUrl,
                        mimeType = mimeType,
                        title = title,
                        thumbnailUrl = thumbnailUrl,
                        durationMs = durationMs,
                        width = width,
                        height = inferredHeight,
                        cookies = cookies,
                        userAgent = userAgent,
                        isDrmHint = isDrmHint,
                        sourceKind = sourceKind
                    )
                    // Avoid redundant network fetches during passive browsing; only invoke matching non-crawler plugins on direct URLs
                    val candidatePlugins = reg.selectPluginsFor(req)
                        .filter { it.category == PluginCategory.NETWORK_MONITOR || it.category == PluginCategory.DOM_DETECTOR || it.category == PluginCategory.GENERIC_MEDIA }
                    candidatePlugins.firstOrNull()?.let { reg.invokePlugin(it, req) }
                }
            }
        }
        return mergedFlat
    }

    /**
     * Performs safe metadata validation for a grouped video (HEAD/Range probe for direct files,
     * manifest parse for HLS/DASH) to populate accurate MIME type, file size, qualities, audio,
     * subtitles, auth requirement, and DRM status.
     */
    suspend fun validateAndEnrichGroup(
        groupId: String,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): VideoFormatGroup? = withContext(Dispatchers.IO) {
        val group = groupsByKey.values.firstOrNull { it.id == groupId } ?: return@withContext null
        val primary = group.primaryVariant ?: return@withContext group
        if (primary.isDrmProtected) return@withContext group

        val headers = primary.referer?.takeIf { it.isNotBlank() }?.let { mapOf("Referer" to it) }.orEmpty()
        val updatedGroup = when (primary.kind) {
            MediaKind.HLS_STREAM -> {
                val resp = httpEngine.fetchText(primary.url, headers, primary.cookies, primary.userAgent, proxyConfig)
                resp.fold(
                    onSuccess = { text ->
                        runCatching { HlsParser.parse(text, primary.url) }.getOrNull()?.let { pl ->
                            if (pl.isEncryptedOrDrm) {
                                group.copy(
                                    availability = VideoAvailability.DRM_PROTECTED,
                                    drmReason = pl.drmReason ?: "Encrypted/DRM HLS stream"
                                )
                            } else {
                                val childVariants = pl.variants.map { t ->
                                    VideoVariant(
                                        url = t.url,
                                        normalizedUrl = MediaUrlClassifier.normalizeUrl(t.url),
                                        formatLabel = "HLS",
                                        mimeType = "application/x-mpegURL",
                                        kind = MediaKind.HLS_STREAM,
                                        width = t.width,
                                        height = t.height,
                                        bandwidthBps = t.bandwidthBps,
                                        qualityLabel = t.label,
                                        referer = primary.referer,
                                        cookies = primary.cookies,
                                        userAgent = primary.userAgent
                                    )
                                }
                                group.copy(
                                    durationMs = if (pl.totalDurationSec > 0.0) (pl.totalDurationSec * 1000.0).toLong() else group.durationMs,
                                    variants = if (childVariants.isNotEmpty()) childVariants else group.variants,
                                    audioTracks = pl.audioTracks,
                                    subtitleTracks = (group.subtitleTracks + pl.subtitleTracks).distinctBy { it.url },
                                    availability = VideoAvailability.STREAMING
                                )
                            }
                        } ?: group
                    },
                    onFailure = { err ->
                        val isAuth = err is DownloadEngineException &&
                            err.error is com.example.downloader.model.DownloadManagerError.HttpError &&
                            (err.error.code == 401 || err.error.code == 403)
                        group.copy(
                            availability = if (isAuth) VideoAvailability.NEEDS_AUTH else group.availability,
                            drmReason = if (isAuth) "Authentication required (HTTP 401/403)" else group.drmReason
                        )
                    }
                )
            }
            MediaKind.DASH_STREAM -> {
                val resp = httpEngine.fetchText(primary.url, headers, primary.cookies, primary.userAgent, proxyConfig)
                resp.fold(
                    onSuccess = { text ->
                        runCatching { DashParser.parse(text, primary.url) }.getOrNull()?.let { mpd ->
                            if (mpd.isDrmProtected) {
                                group.copy(
                                    availability = VideoAvailability.DRM_PROTECTED,
                                    drmReason = mpd.drmReason ?: "DRM-protected DASH manifest"
                                )
                            } else {
                                val dashVariants = mpd.videoRepresentations.map { rep ->
                                    VideoVariant(
                                        url = primary.url,
                                        normalizedUrl = "${primary.normalizedUrl}#${rep.track.id}",
                                        formatLabel = "DASH",
                                        mimeType = rep.track.mimeType,
                                        kind = MediaKind.DASH_STREAM,
                                        width = rep.track.width,
                                        height = rep.track.height,
                                        bandwidthBps = rep.track.bandwidthBps,
                                        qualityLabel = rep.track.label,
                                        referer = primary.referer,
                                        cookies = primary.cookies,
                                        userAgent = primary.userAgent
                                    )
                                }
                                group.copy(
                                    durationMs = if (mpd.durationSec > 0.0) (mpd.durationSec * 1000.0).toLong() else group.durationMs,
                                    variants = if (dashVariants.isNotEmpty()) dashVariants else group.variants,
                                    audioTracks = mpd.audioRepresentations.map { it.track },
                                    subtitleTracks = (group.subtitleTracks + mpd.subtitleTracks).distinctBy { it.url },
                                    availability = VideoAvailability.STREAMING
                                )
                            }
                        } ?: group
                    },
                    onFailure = { err ->
                        val isAuth = err is DownloadEngineException &&
                            err.error is com.example.downloader.model.DownloadManagerError.HttpError &&
                            (err.error.code == 401 || err.error.code == 403)
                        group.copy(
                            availability = if (isAuth) VideoAvailability.NEEDS_AUTH else group.availability,
                            drmReason = if (isAuth) "Authentication required (HTTP 401/403)" else group.drmReason
                        )
                    }
                )
            }
            MediaKind.DIRECT_VIDEO, MediaKind.AUDIO_FILE -> {
                val res = httpEngine.probe(primary.url, headers, primary.cookies, primary.userAgent, proxyConfig)
                res.fold(
                    onSuccess = { meta ->
                        val updatedVariants = group.variants.map { v ->
                            if (v.normalizedUrl == primary.normalizedUrl) {
                                v.copy(
                                    sizeBytes = meta.contentLength,
                                    mimeType = meta.contentType ?: v.mimeType,
                                    formatLabel = MediaUrlClassifier.formatLabel(meta.finalUrl, meta.contentType, v.kind)
                                )
                            } else v
                        }.filterNot { isTooSmall(it.sizeBytes) }
                        if (updatedVariants.isEmpty()) {
                            groupsByKey.remove(group.groupKey)
                            group.variants.forEach { detectedByKey.remove(it.normalizedUrl) }
                            scope.launch { runCatching { dao?.deleteDetectedByGroupKey(group.groupKey) } }
                            publish()
                            return@withContext null
                        }
                        if (isTooSmall(meta.contentLength)) {
                            detectedByKey.remove(primary.normalizedUrl)
                        } else if (meta.contentLength > 0L) {
                            detectedByKey[primary.normalizedUrl]?.let { existing ->
                                detectedByKey[primary.normalizedUrl] = existing.copy(
                                    sizeBytes = meta.contentLength,
                                    mimeType = meta.contentType ?: existing.mimeType
                                )
                            }
                        }
                        val avail = resolveAvailability(updatedVariants, group.drmReason)
                        group.copy(variants = updatedVariants, availability = avail)
                    },
                    onFailure = { err ->
                        val isAuth = err is DownloadEngineException &&
                            err.error is com.example.downloader.model.DownloadManagerError.HttpError &&
                            (err.error.code == 401 || err.error.code == 403)
                        group.copy(
                            availability = if (isAuth) VideoAvailability.NEEDS_AUTH else group.availability,
                            drmReason = if (isAuth) "Authentication required (HTTP 401/403)" else group.drmReason
                        )
                    }
                )
            }
            MediaKind.UNSUPPORTED_OR_DRM -> group
        }

        groupsByKey[group.groupKey] = updatedGroup
        persistGroupAsync(updatedGroup)
        publish()
        updatedGroup
    }

    suspend fun inspectDeep(
        media: DetectedMedia,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): DetectedMedia = withContext(Dispatchers.IO) {
        val groupKey = MediaUrlClassifier.computeGroupKey(
            media.url, media.pageUrl, media.title, media.durationMs, media.kind
        )
        val group = groupsByKey[groupKey]
        if (group != null) {
            val enriched = validateAndEnrichGroup(group.id, proxyConfig)
            if (enriched != null) {
                return@withContext media.copy(
                    kind = if (!enriched.canDownload) MediaKind.UNSUPPORTED_OR_DRM else media.kind,
                    drmReason = enriched.drmReason,
                    durationMs = enriched.durationMs,
                    sizeBytes = enriched.bestSizeBytes,
                    audioTracks = enriched.audioTracks,
                    subtitleTracks = enriched.subtitleTracks
                )
            }
        }
        media
    }

    fun toggleSelect(groupId: String) {
        val entry = groupsByKey.entries.firstOrNull { it.value.id == groupId } ?: return
        groupsByKey[entry.key] = entry.value.copy(isSelected = !entry.value.isSelected)
        publish()
    }

    fun toggleExpand(groupId: String) {
        val entry = groupsByKey.entries.firstOrNull { it.value.id == groupId } ?: return
        groupsByKey[entry.key] = entry.value.copy(isExpanded = !entry.value.isExpanded)
        publish()
    }

    fun selectAll(visibleGroupIds: Set<String>, selected: Boolean) {
        groupsByKey.forEach { (key, value) ->
            if (value.id in visibleGroupIds) {
                groupsByKey[key] = value.copy(isSelected = selected)
            }
        }
        publish()
    }

    fun removeGroup(groupId: String) {
        val entry = groupsByKey.entries.firstOrNull { it.value.id == groupId } ?: return
        val group = groupsByKey.remove(entry.key) ?: return
        group.variants.forEach { detectedByKey.remove(it.normalizedUrl) }
        scope.launch { runCatching { dao?.deleteDetectedByGroupKey(group.groupKey) } }
        publish()
    }

    fun removeSelected() {
        val toRemove = groupsByKey.values.filter { it.isSelected }
        toRemove.forEach { g ->
            groupsByKey.remove(g.groupKey)
            g.variants.forEach { detectedByKey.remove(it.normalizedUrl) }
            scope.launch { runCatching { dao?.deleteDetectedByGroupKey(g.groupKey) } }
        }
        publish()
    }

    fun clearForPage(pageUrl: String) {
        val clean = pageUrl.substringBefore('#')
        val removed = groupsByKey.values.filter { it.pageUrl.substringBefore('#') == clean }
        removed.forEach { g ->
            groupsByKey.remove(g.groupKey)
            g.variants.forEach { detectedByKey.remove(it.normalizedUrl) }
        }
        scope.launch { runCatching { dao?.deleteDetectedForPage(clean) } }
        publish()
    }

    fun clearAll() {
        detectedByKey.clear()
        groupsByKey.clear()
        redirectMap.clear()
        probedSizeUrls.clear()
        scope.launch { runCatching { dao?.clearAllDetectedVideos() } }
        publish()
    }

    fun removeById(id: String) {
        detectedByKey.entries.removeIf { it.value.id == id }
        groupsByKey.entries.removeIf { it.value.id == id }
        publish()
    }

    fun countForPage(pageUrl: String): Int {
        val clean = pageUrl.substringBefore('#')
        return if (clean.isBlank()) {
            groupsByKey.values.count { it.canDownload && !isTooSmall(it.bestSizeBytes) }
        } else {
            groupsByKey.values.count {
                it.pageUrl.substringBefore('#') == clean && it.canDownload && !isTooSmall(it.bestSizeBytes)
            }
        }
    }

    fun statsForGroups(
        groups: List<VideoFormatGroup>,
        activeDownloadUrls: Set<String>
    ): CollectionStats {
        val visible = groups.filterNot { isTooSmall(it.bestSizeBytes) }
        val downloading = visible.count { g -> g.variants.any { it.normalizedUrl in activeDownloadUrls } }
        return CollectionStats(
            totalDetected = visible.size,
            downloadableCount = visible.count { it.canDownload },
            downloadingCount = downloading,
            detectionState = _detectionState.value
        )
    }

    fun filterAndSort(
        groups: List<VideoFormatGroup>,
        pageUrlFilter: String?,
        searchQuery: String,
        formatFilter: FormatFilter,
        availabilityFilter: AvailabilityFilter,
        sort: CollectionSort
    ): List<VideoFormatGroup> {
        val cleanPage = pageUrlFilter?.substringBefore('#')
        val filtered = groups.mapNotNull { g ->
            val validVariants = if (g.variants.any { isTooSmall(it.sizeBytes) }) {
                g.variants.filterNot { isTooSmall(it.sizeBytes) }
            } else {
                g.variants
            }
            if (g.variants.isNotEmpty() && validVariants.isEmpty()) return@mapNotNull null
            if (isTooSmall(g.bestSizeBytes)) return@mapNotNull null
            val candidate = if (validVariants.size != g.variants.size) g.copy(variants = validVariants) else g

            val pageOk = cleanPage.isNullOrBlank() || candidate.pageUrl.substringBefore('#') == cleanPage
            val queryOk = searchQuery.isBlank() ||
                candidate.title.contains(searchQuery, ignoreCase = true) ||
                candidate.primaryUrl.contains(searchQuery, ignoreCase = true)
            val formatOk = when (formatFilter) {
                FormatFilter.ALL -> true
                FormatFilter.MP4 -> candidate.variants.any { it.formatLabel.equals("MP4", true) || it.formatLabel.equals("M4V", true) }
                FormatFilter.WEBM -> candidate.variants.any { it.formatLabel.equals("WEBM", true) }
                FormatFilter.HLS -> candidate.variants.any { it.kind == MediaKind.HLS_STREAM }
                FormatFilter.DASH -> candidate.variants.any { it.kind == MediaKind.DASH_STREAM }
                FormatFilter.AUDIO -> candidate.variants.any { it.kind == MediaKind.AUDIO_FILE }
            }
            val availOk = when (availabilityFilter) {
                AvailabilityFilter.ALL -> true
                AvailabilityFilter.DOWNLOADABLE -> candidate.canDownload
                AvailabilityFilter.RESTRICTED -> !candidate.canDownload
            }
            if (pageOk && queryOk && formatOk && availOk) candidate else null
        }

        return when (sort) {
            CollectionSort.SIZE_DESC -> filtered.sortedWith(
                compareByDescending<VideoFormatGroup> { if (it.bestSizeBytes > 0L) it.bestSizeBytes else -1L }
                    .thenByDescending { it.bestHeight }
                    .thenByDescending { it.detectedAtMs }
            )
            CollectionSort.NEWEST -> filtered.sortedByDescending { it.detectedAtMs }
            CollectionSort.RESOLUTION -> filtered.sortedWith(
                compareByDescending<VideoFormatGroup> { it.bestHeight }
                    .thenByDescending { it.detectedAtMs }
            )
            CollectionSort.DURATION -> filtered.sortedWith(
                compareByDescending<VideoFormatGroup> { it.durationMs }
                    .thenByDescending { it.detectedAtMs }
            )
        }
    }

    private fun mergeVariants(existing: List<VideoVariant>, incoming: VideoVariant): List<VideoVariant> {
        val map = linkedMapOf<String, VideoVariant>()
        existing.forEach { map[it.normalizedUrl] = it }
        val prev = map[incoming.normalizedUrl]
        map[incoming.normalizedUrl] = if (prev != null) {
            prev.copy(
                width = maxOf(prev.width, incoming.width),
                height = maxOf(prev.height, incoming.height),
                sizeBytes = maxOf(prev.sizeBytes, incoming.sizeBytes),
                bandwidthBps = maxOf(prev.bandwidthBps, incoming.bandwidthBps),
                mimeType = incoming.mimeType ?: prev.mimeType,
                cookies = incoming.cookies ?: prev.cookies,
                userAgent = incoming.userAgent ?: prev.userAgent,
                referer = incoming.referer ?: prev.referer,
                isDrmProtected = prev.isDrmProtected || incoming.isDrmProtected
            )
        } else {
            incoming
        }
        return map.values.sortedWith(
            compareByDescending<VideoVariant> { it.height }
                .thenByDescending { it.bandwidthBps }
                .thenByDescending { it.sizeBytes }
        )
    }

    private fun resolveAvailability(variants: List<VideoVariant>, drmReason: String?): VideoAvailability {
        val playable = variants.filter { !it.isDrmProtected }
        if (playable.isEmpty()) {
            return if (!drmReason.isNullOrBlank()) VideoAvailability.DRM_PROTECTED else VideoAvailability.UNSUPPORTED
        }
        val first = playable.first()
        return when {
            first.kind == MediaKind.HLS_STREAM || first.kind == MediaKind.DASH_STREAM -> VideoAvailability.STREAMING
            MediaUrlClassifier.requiresAuthHint(first.url, first.cookies) -> VideoAvailability.NEEDS_AUTH
            else -> VideoAvailability.DOWNLOADABLE
        }
    }

    private fun pickBetterTitle(existing: String, candidate: String): String {
        val c = candidate.trim()
        if (c.isEmpty()) return existing
        val existingGeneric = existing.startsWith("download_") || existing.contains("://") || existing.length < 3
        val candidateGeneric = c.startsWith("download_") || c.contains("://") || c.length < 3
        return if (existingGeneric && !candidateGeneric) c else existing
    }

    private fun persistGroupAsync(group: VideoFormatGroup) {
        val targetDao = dao ?: return
        scope.launch {
            runCatching {
                targetDao.upsertDetectedVideo(
                    DetectedVideoEntity(
                        groupKey = group.groupKey,
                        pageUrl = group.pageUrl,
                        title = group.title,
                        thumbnailUrl = group.thumbnailUrl,
                        durationMs = group.durationMs,
                        availability = group.availability.name,
                        drmReason = group.drmReason,
                        variantsJson = encodeVariantsJson(group.variants),
                        sourceKind = group.sourceKind,
                        detectedAtMs = group.detectedAtMs
                    )
                )
            }
        }
    }

    private fun encodeVariantsJson(variants: List<VideoVariant>): String {
        val arr = JSONArray()
        variants.forEach { v ->
            arr.put(
                JSONObject().apply {
                    put("url", v.url)
                    put("norm", v.normalizedUrl)
                    put("fmt", v.formatLabel)
                    put("mime", v.mimeType.orEmpty())
                    put("kind", v.kind.name)
                    put("w", v.width)
                    put("h", v.height)
                    put("bw", v.bandwidthBps)
                    put("sz", v.sizeBytes)
                    put("ql", v.qualityLabel)
                    put("ref", v.referer.orEmpty())
                    put("drm", v.isDrmProtected)
                }
            )
        }
        return arr.toString()
    }

    private fun decodeVariantsJson(json: String): List<VideoVariant> = runCatching {
        val arr = JSONArray(json)
        val out = mutableListOf<VideoVariant>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (url.isBlank()) continue
            out.add(
                VideoVariant(
                    url = url,
                    normalizedUrl = o.optString("norm").ifBlank { MediaUrlClassifier.normalizeUrl(url) },
                    formatLabel = o.optString("fmt").ifBlank { "MP4" },
                    mimeType = o.optString("mime").takeIf { it.isNotBlank() },
                    kind = runCatching { MediaKind.valueOf(o.optString("kind")) }.getOrDefault(MediaKind.DIRECT_VIDEO),
                    width = o.optInt("w", 0),
                    height = o.optInt("h", 0),
                    bandwidthBps = o.optLong("bw", 0L),
                    sizeBytes = o.optLong("sz", -1L),
                    qualityLabel = o.optString("ql"),
                    referer = o.optString("ref").takeIf { it.isNotBlank() },
                    isDrmProtected = o.optBoolean("drm", false)
                )
            )
        }
        out
    }.getOrDefault(emptyList())

    private fun isTooSmall(sizeBytes: Long): Boolean =
        sizeBytes in 1L until minMediaSizeBytes

    private fun scheduleSizeProbe(groupKey: String, variant: VideoVariant) {
        if (!probedSizeUrls.add(variant.normalizedUrl)) return
        scope.launch {
            val headers = variant.referer?.takeIf { it.isNotBlank() }?.let { mapOf("Referer" to it) }.orEmpty()
            val meta = httpEngine.probe(
                url = variant.url,
                headers = headers,
                cookies = variant.cookies,
                userAgent = variant.userAgent
            ).getOrNull() ?: return@launch
            val contentLength = meta.contentLength
            if (contentLength <= 0L) return@launch

            val currentGroup = groupsByKey[groupKey] ?: return@launch
            if (isTooSmall(contentLength)) {
                detectedByKey.remove(variant.normalizedUrl)
                val remaining = currentGroup.variants.filterNot {
                    it.normalizedUrl == variant.normalizedUrl || isTooSmall(it.sizeBytes)
                }
                if (remaining.isEmpty()) {
                    groupsByKey.remove(groupKey)
                    currentGroup.variants.forEach { detectedByKey.remove(it.normalizedUrl) }
                    runCatching { dao?.deleteDetectedByGroupKey(groupKey) }
                } else {
                    val updated = currentGroup.copy(
                        variants = remaining,
                        availability = resolveAvailability(remaining, currentGroup.drmReason)
                    )
                    groupsByKey[groupKey] = updated
                    persistGroupAsync(updated)
                }
                publish()
            } else {
                detectedByKey[variant.normalizedUrl]?.let { existing ->
                    detectedByKey[variant.normalizedUrl] = existing.copy(
                        sizeBytes = maxOf(existing.sizeBytes, contentLength),
                        mimeType = meta.contentType ?: existing.mimeType
                    )
                }
                val updatedVariants = currentGroup.variants.map { v ->
                    if (v.normalizedUrl == variant.normalizedUrl) {
                        v.copy(
                            sizeBytes = maxOf(v.sizeBytes, contentLength),
                            mimeType = meta.contentType ?: v.mimeType,
                            formatLabel = MediaUrlClassifier.formatLabel(meta.finalUrl, meta.contentType, v.kind)
                        )
                    } else v
                }
                val updated = currentGroup.copy(variants = updatedVariants)
                groupsByKey[groupKey] = updated
                persistGroupAsync(updated)
                publish()
            }
        }
    }

    private fun publish() {
        _detectedFlow.value = detectedByKey.values
            .filterNot { isTooSmall(it.sizeBytes) }
            .sortedByDescending { it.detectedAtMs }
            .take(150)
        _collectionsFlow.value = groupsByKey.values
            .filterNot { isTooSmall(it.bestSizeBytes) }
            .sortedByDescending { it.detectedAtMs }
            .take(150)
    }

    companion object {
        const val DEFAULT_MIN_MEDIA_SIZE_BYTES = 256L * 1024L

        fun classify(url: String, mimeType: String? = null, isDrmHint: Boolean = false): MediaKind? =
            MediaUrlClassifier.classify(url, mimeType, isDrmHint)

        private fun sanitizeTitle(raw: String): String =
            raw.replace(Regex("""[\\/:*?"<>|\r\n]+"""), "_").trim().take(90)
    }
}

/**
 * Advanced WebView JavaScript media detector using debounced incremental MutationObserver,
 * lazy-load attribute scanning, thumbnail-link inspection, JSON-LD & inline script scanning,
 * passive PerformanceObserver resource monitoring, fetch/XHR URL observation, and SPA hooks.
 */
class VideoDetectorBridge(
    private val onPageNavigated: (String) -> Unit = {},
    private val onMediaDetectedJson: (String) -> Unit
) {
    @JavascriptInterface
    fun onMediaDetected(payloadJson: String) {
        onMediaDetectedJson(payloadJson)
    }

    @JavascriptInterface
    fun onSpaNavigate(newUrl: String) {
        onPageNavigated(newUrl)
    }

    fun injectInto(webView: WebView, isPaused: Boolean = false) {
        webView.evaluateJavascript("window.__sitehubDetectorPaused = ${if (isPaused) "true" else "false"};", null)
        webView.evaluateJavascript(DETECTOR_SCRIPT, null)
    }

    fun setPausedInPage(webView: WebView, paused: Boolean) {
        webView.evaluateJavascript("window.__sitehubDetectorPaused = ${if (paused) "true" else "false"};", null)
    }

    companion object {
        const val JS_INTERFACE_NAME = "SiteHubVideoDetector"

        fun parsePayload(json: String): DetectedPayload? = runCatching {
            val obj = JSONObject(json)
            val url = obj.optString("url").trim()
            if (url.isEmpty()) return null
            val subs = mutableListOf<SubtitleTrack>()
            val arr = obj.optJSONArray("subtitles")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val subUrl = s.optString("url")
                    if (subUrl.isNotBlank()) {
                        subs.add(
                            SubtitleTrack(
                                label = s.optString("label").ifBlank { "Subtitle" },
                                language = s.optString("lang").takeIf { it.isNotBlank() },
                                url = subUrl
                            )
                        )
                    }
                }
            }
            DetectedPayload(
                url = url,
                pageUrl = obj.optString("pageUrl"),
                title = obj.optString("title"),
                thumbnailUrl = obj.optString("poster").takeIf { it.isNotBlank() },
                durationMs = (obj.optDouble("duration", -1.0) * 1000.0).toLong().takeIf { it > 0L } ?: -1L,
                width = obj.optInt("width", 0),
                height = obj.optInt("height", 0),
                mimeType = obj.optString("mime").takeIf { it.isNotBlank() },
                subtitles = subs,
                isDrmHint = obj.optBoolean("drm", false),
                sourceKind = obj.optString("sourceKind").ifBlank { "DOM" }
            )
        }.getOrNull()

        data class DetectedPayload(
            val url: String,
            val pageUrl: String,
            val title: String,
            val thumbnailUrl: String?,
            val durationMs: Long,
            val width: Int,
            val height: Int,
            val mimeType: String?,
            val subtitles: List<SubtitleTrack>,
            val isDrmHint: Boolean,
            val sourceKind: String = "DOM"
        )

        private val DETECTOR_SCRIPT = """
            (function() {
              if (window.__sitehubVideoDetectorV2) {
                if (window.__sitehubRescanMedia) window.__sitehubRescanMedia();
                return;
              }
              window.__sitehubVideoDetectorV2 = true;
              var seen = Object.create(null);
              var mediaRegex = /\.(mp4|webm|mkv|m4v|mov|m3u8|mpd|mp3|m4a|aac|flac|ogg|opus|wav)(\?|#|$)/i;
              var urlExtractRegex = /https?:\/\/[^\s"'<>\\]+?\.(?:mp4|webm|mkv|m4v|m3u8|mpd|mp3|m4a)(?:\?[^\s"'<>\\]*)?/gi;
              var debounceTimer = null;
              var pendingRoots = [];

              function abs(u) {
                try { return new URL(u, location.href).href; } catch (e) { return u; }
              }
              function getMeta(prop) {
                var el = document.querySelector('meta[property="' + prop + '"], meta[name="' + prop + '"]');
                return el ? (el.getAttribute('content') || '') : '';
              }
              function parseIsoDur(s) {
                if (!s || typeof s !== 'string') return -1;
                var m = s.match(/PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?/i);
                if (!m) return -1;
                return ((parseInt(m[1]||'0',10)*3600) + (parseInt(m[2]||'0',10)*60) + parseFloat(m[3]||'0'));
              }
              function titleForElement(el) {
                var card = el.closest && el.closest('article, [class*="video"], [class*="card"], figure, section');
                if (card) {
                  var h = card.querySelector('h1, h2, h3, h4, figcaption, [class*="title"]');
                  if (h && h.innerText && h.innerText.trim().length > 1) return h.innerText.trim().slice(0, 140);
                }
                return el.getAttribute('title') || el.getAttribute('aria-label') || getMeta('og:title') || document.title || '';
              }
              function report(rawUrl, extra) {
                if (window.__sitehubDetectorPaused || !rawUrl) return;
                var url = abs(rawUrl.trim());
                if (!url || seen[url]) return;
                seen[url] = true;
                try {
                  var payload = {
                    url: url,
                    pageUrl: location.href,
                    title: (extra && extra.title) || getMeta('og:title') || document.title || '',
                    poster: (extra && extra.poster) ? abs(extra.poster) : (getMeta('og:image') ? abs(getMeta('og:image')) : ''),
                    duration: (extra && extra.duration) || -1,
                    width: (extra && extra.width) || 0,
                    height: (extra && extra.height) || 0,
                    mime: (extra && extra.mime) || '',
                    drm: Boolean(extra && extra.drm),
                    sourceKind: (extra && extra.sourceKind) || 'DOM',
                    subtitles: (extra && extra.subtitles) || []
                  };
                  if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onMediaDetected) {
                    window.$JS_INTERFACE_NAME.onMediaDetected(JSON.stringify(payload));
                  }
                } catch (e) {}
              }
              function inspectMediaEl(el) {
                var subs = [];
                var tracks = el.querySelectorAll('track');
                for (var t = 0; t < tracks.length; t++) {
                  if (tracks[t].src) {
                    subs.push({
                      url: abs(tracks[t].src),
                      label: tracks[t].label || tracks[t].srclang || 'Subtitle',
                      lang: tracks[t].srclang || ''
                    });
                  }
                }
                var meta = {
                  title: titleForElement(el),
                  poster: el.poster || el.getAttribute('data-poster') || '',
                  duration: (el.duration && isFinite(el.duration)) ? el.duration : -1,
                  width: el.videoWidth || 0,
                  height: el.videoHeight || 0,
                  drm: Boolean(el.mediaKeys),
                  sourceKind: 'HTML5',
                  subtitles: subs
                };
                if (el.currentSrc) report(el.currentSrc, meta);
                if (el.src) report(el.src, meta);
                var lazyAttrs = ['data-src', 'data-video', 'data-video-url', 'data-mp4', 'data-hls', 'data-mpd'];
                for (var a = 0; a < lazyAttrs.length; a++) {
                  var lv = el.getAttribute(lazyAttrs[a]);
                  if (lv && mediaRegex.test(lv)) {
                    meta.sourceKind = 'LAZY';
                    report(lv, meta);
                  }
                }
                var dataSetup = el.getAttribute('data-setup');
                if (dataSetup && dataSetup.indexOf('sources') !== -1) {
                  try {
                    var parsed = JSON.parse(dataSetup);
                    if (Array.isArray(parsed.sources)) {
                      parsed.sources.forEach(function(srcObj) {
                        if (srcObj && srcObj.src) {
                          report(srcObj.src, { title: meta.title, poster: meta.poster, mime: srcObj.type || '', sourceKind: 'DATA-SETUP' });
                        }
                      });
                    }
                  } catch (e) {}
                }
                var sources = el.querySelectorAll('source');
                for (var s = 0; s < sources.length; s++) {
                  var sv = sources[s].src || sources[s].getAttribute('data-src');
                  if (sv) {
                    report(sv, {
                      title: meta.title, poster: meta.poster, duration: meta.duration,
                      width: meta.width, height: meta.height, mime: sources[s].type || '',
                      drm: meta.drm, subtitles: subs, sourceKind: 'SOURCE'
                    });
                  }
                }
              }
              function scanLinks(root) {
                var anchors = root.querySelectorAll ? root.querySelectorAll('a[href]') : [];
                for (var i = 0; i < anchors.length && i < 200; i++) {
                  var href = anchors[i].getAttribute('href') || '';
                  if (mediaRegex.test(href)) {
                    var img = anchors[i].querySelector('img');
                    report(href, {
                      title: (anchors[i].getAttribute('title') || (img && img.alt) || anchors[i].innerText || '').trim().slice(0, 140),
                      poster: (img && (img.currentSrc || img.src || img.getAttribute('data-src'))) || '',
                      sourceKind: 'LINK'
                    });
                  }
                }
              }
              function scanScripts() {
                var ld = document.querySelectorAll('script[type="application/ld+json"]');
                for (var i = 0; i < ld.length; i++) {
                  try {
                    var txt = ld[i].textContent || '';
                    if (txt.indexOf('contentUrl') === -1 && txt.indexOf('VideoObject') === -1) continue;
                    var data = JSON.parse(txt);
                    var items = Array.isArray(data) ? data : (data['@graph'] || [data]);
                    items.forEach(function(item) {
                      if (!item) return;
                      if (item.contentUrl) {
                        report(item.contentUrl, {
                          title: item.name || '',
                          poster: typeof item.thumbnailUrl === 'string' ? item.thumbnailUrl : (Array.isArray(item.thumbnailUrl) ? item.thumbnailUrl[0] : ''),
                          duration: parseIsoDur(item.duration),
                          sourceKind: 'JSON-LD'
                        });
                      }
                    });
                  } catch (e) {}
                }
                var scripts = document.querySelectorAll('script:not([src])');
                for (var k = 0; k < scripts.length && k < 25; k++) {
                  var body = scripts[k].textContent || '';
                  if (body.length > 200000 || !/\.(mp4|webm|m3u8|mpd)/i.test(body)) continue;
                  var matches = body.match(urlExtractRegex);
                  if (matches) {
                    for (var m = 0; m < matches.length && m < 20; m++) {
                      report(matches[m], { sourceKind: 'SCRIPT' });
                    }
                  }
                }
              }
              function scanRoot(root) {
                if (window.__sitehubDetectorPaused || !root) return;
                if (root.matches && root.matches('video, audio')) inspectMediaEl(root);
                if (root.querySelectorAll) {
                  var mediaEls = root.querySelectorAll('video, audio, [data-video], [data-video-url], [data-mp4], [data-hls], [data-mpd]');
                  for (var i = 0; i < mediaEls.length; i++) inspectMediaEl(mediaEls[i]);
                  scanLinks(root);
                }
              }
              function flushPending() {
                debounceTimer = null;
                if (window.__sitehubDetectorPaused) { pendingRoots = []; return; }
                var roots = pendingRoots;
                pendingRoots = [];
                for (var i = 0; i < roots.length && i < 30; i++) scanRoot(roots[i]);
              }
              function scheduleScan(node) {
                if (window.__sitehubDetectorPaused || !node || node.nodeType !== 1) return;
                pendingRoots.push(node);
                if (!debounceTimer) debounceTimer = setTimeout(flushPending, 400);
              }
              window.__sitehubRescanMedia = function() {
                scanRoot(document);
                scanScripts();
              };
              window.__sitehubRescanMedia();

              document.addEventListener('loadedmetadata', function(e) { if (e.target) inspectMediaEl(e.target); }, true);
              document.addEventListener('play', function(e) { if (e.target) inspectMediaEl(e.target); }, true);

              // Efficient incremental MutationObserver (handles infinite scrolling & lazy players)
              try {
                var observer = new MutationObserver(function(muts) {
                  if (window.__sitehubDetectorPaused) return;
                  for (var i = 0; i < muts.length; i++) {
                    var added = muts[i].addedNodes;
                    for (var j = 0; j < added.length; j++) scheduleScan(added[j]);
                  }
                });
                observer.observe(document.documentElement || document.body, { childList: true, subtree: true });
              } catch (e) {}

              // Passive PerformanceObserver for newly requested media & manifests
              try {
                if (window.PerformanceObserver) {
                  var po = new PerformanceObserver(function(list) {
                    if (window.__sitehubDetectorPaused) return;
                    var entries = list.getEntries();
                    for (var i = 0; i < entries.length; i++) {
                      var name = entries[i].name || '';
                      if (mediaRegex.test(name)) report(name, { sourceKind: 'PERF' });
                    }
                  });
                  po.observe({ type: 'resource', buffered: true });
                }
              } catch (e) {}

              // Passive read-only fetch & XHR URL hooks (never mutates requests or bypasses CORS/DRM)
              try {
                if (window.fetch && !window.fetch.__sitehubObserved) {
                  var origFetch = window.fetch;
                  window.fetch = function(input) {
                    try {
                      var u = typeof input === 'string' ? input : (input && input.url);
                      if (u && mediaRegex.test(u)) report(u, { sourceKind: 'FETCH' });
                    } catch (e) {}
                    return origFetch.apply(this, arguments);
                  };
                  window.fetch.__sitehubObserved = true;
                }
              } catch (e) {}
              try {
                if (window.XMLHttpRequest && !XMLHttpRequest.prototype.open.__sitehubObserved) {
                  var origOpen = XMLHttpRequest.prototype.open;
                  XMLHttpRequest.prototype.open = function(method, url) {
                    try {
                      if (typeof url === 'string' && mediaRegex.test(url)) report(url, { sourceKind: 'XHR' });
                    } catch (e) {}
                    return origOpen.apply(this, arguments);
                  };
                  XMLHttpRequest.prototype.open.__sitehubObserved = true;
                }
              } catch (e) {}

              // SPA navigation observer
              function notifyNav() {
                if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.onSpaNavigate) {
                  window.$JS_INTERFACE_NAME.onSpaNavigate(location.href);
                }
                setTimeout(window.__sitehubRescanMedia, 600);
              }
              try {
                var origPush = history.pushState;
                history.pushState = function() {
                  var r = origPush.apply(this, arguments);
                  notifyNav();
                  return r;
                };
                var origReplace = history.replaceState;
                history.replaceState = function() {
                  var r = origReplace.apply(this, arguments);
                  notifyNav();
                  return r;
                };
                window.addEventListener('popstate', notifyNav);
                window.addEventListener('hashchange', notifyNav);
              } catch (e) {}
            })();
        """.trimIndent()
    }
}
