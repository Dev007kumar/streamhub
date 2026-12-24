package com.example.downloader.plugins

import com.example.downloader.detector.MediaUrlClassifier
import com.example.downloader.model.MediaKind
import com.example.downloader.model.ProxyConfig
import com.example.downloader.network.HttpDownloadEngine
import com.example.downloader.streaming.DashParser
import com.example.downloader.streaming.HlsParser
import java.util.Locale

/**
 * Detects direct MP4, WebM, MKV, M4V, MOV, MP3, M4A, AAC, FLAC, OGG, OPUS, WAV media files
 * without requiring any website-specific crawler plugin.
 */
class GenericMediaPlugin : MediaPlugin {
    override val id = "core.generic_media"
    override val name = "Generic Media Detector"
    override val version = "1.0.0"
    override val category = PluginCategory.GENERIC_MEDIA
    override val priority = 10
    override val supportedWebsites = "Direct MP4, WebM, MKV, M4V, MP3, M4A, FLAC, OGG, WAV"

    override fun matches(request: PluginExtractionRequest): Boolean {
        val kind = MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint)
        return kind == MediaKind.DIRECT_VIDEO ||
            kind == MediaKind.AUDIO_FILE ||
            kind == MediaKind.UNSUPPORTED_OR_DRM
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val kind = MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint)
            ?: return PluginExtractionResult(handled = false)
        val drm = kind == MediaKind.UNSUPPORTED_OR_DRM || request.isDrmHint
        val format = MediaUrlClassifier.formatLabel(request.url, request.mimeType, kind)
        val height = if (request.height > 0) request.height else MediaUrlClassifier.inferResolutionFromUrl(request.url)
        val reason = if (drm) {
            if (request.isDrmHint) "Protected media stream (EME/DRM detected)"
            else MediaUrlClassifier.detectDrmReason(request.url, request.mimeType)
        } else null

        val res = ExtractedMediaResource(
            url = request.url,
            pageUrl = request.pageUrl,
            title = request.title,
            mimeType = request.mimeType,
            kind = kind,
            formatLabel = format,
            thumbnailUrl = request.thumbnailUrl,
            durationMs = request.durationMs,
            width = request.width,
            height = height,
            qualityLabel = if (height > 0) "${height}p" else format,
            subtitleTracks = emptyList(),
            headers = request.headers,
            cookies = request.cookies,
            userAgent = request.userAgent,
            isDrmProtected = drm,
            drmReason = reason,
            pluginId = id,
            pluginName = name,
            sourceKind = request.sourceKind
        )
        return PluginExtractionResult(resources = listOf(res), handled = true)
    }
}

/**
 * Classifies media requests observed via WebView WebResourceRequest, fetch/XHR hooks,
 * and PerformanceObserver while filtering out raw HLS/DASH/fMP4 segments.
 */
class NetworkMonitorPlugin : MediaPlugin {
    override val id = "core.network_monitor"
    override val name = "Network Monitor Plugin"
    override val version = "1.0.0"
    override val category = PluginCategory.NETWORK_MONITOR
    override val priority = 30
    override val supportedWebsites = "Browser WebResourceRequest, fetch, XHR & Resource Timing"

    private val networkSources = setOf("NET", "FETCH", "XHR", "PERF", "REDIRECT")

    override fun matches(request: PluginExtractionRequest): Boolean {
        if (request.sourceKind.uppercase(Locale.US) !in networkSources) return false
        return MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint) != null
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val kind = MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint)
            ?: return PluginExtractionResult(handled = false)
        val drm = kind == MediaKind.UNSUPPORTED_OR_DRM || request.isDrmHint
        val format = MediaUrlClassifier.formatLabel(request.url, request.mimeType, kind)
        val height = if (request.height > 0) request.height else MediaUrlClassifier.inferResolutionFromUrl(request.url)

        val res = ExtractedMediaResource(
            url = request.url,
            pageUrl = request.pageUrl,
            title = request.title,
            mimeType = request.mimeType,
            kind = kind,
            formatLabel = format,
            thumbnailUrl = request.thumbnailUrl,
            durationMs = request.durationMs,
            width = request.width,
            height = height,
            qualityLabel = if (height > 0) "${height}p" else format,
            headers = request.headers,
            cookies = request.cookies,
            userAgent = request.userAgent,
            isDrmProtected = drm,
            drmReason = if (drm) MediaUrlClassifier.detectDrmReason(request.url, request.mimeType) else null,
            pluginId = id,
            pluginName = name,
            sourceKind = request.sourceKind
        )
        return PluginExtractionResult(
            resources = listOf(res),
            handled = true,
            note = "Observed via WebView ${request.sourceKind}"
        )
    }
}

/**
 * Inspects HTML5 video/audio elements, <source> tags, data-src/data-setup players,
 * and embedded JSON-LD/script media URLs from DOM snapshots or raw HTML.
 */
class DomVideoDetectionPlugin : MediaPlugin {
    override val id = "core.dom_detector"
    override val name = "DOM Video Detector"
    override val version = "1.0.0"
    override val category = PluginCategory.DOM_DETECTOR
    override val priority = 25
    override val supportedWebsites = "HTML5 <video>/<audio>/<source>, embedded players & JSON-LD"

    private val domSources = setOf("DOM", "HTML5", "SOURCE", "LAZY", "DATA-SETUP", "LINK", "JSON-LD", "SCRIPT")
    private val srcAttrRegex = Regex("""(?is)<(?:video|audio|source)[^>]*?\b(?:src|data-src|data-video-url|data-mp4|data-hls|data-mpd)\s*=\s*["']([^"']+)["']""")
    private val jsonContentUrlRegex = Regex("""(?is)"contentUrl"\s*:\s*"(https?:\\?/\\?/[^"]+)"""")

    override fun matches(request: PluginExtractionRequest): Boolean {
        if (!request.htmlContent.isNullOrBlank()) return true
        if (request.sourceKind.uppercase(Locale.US) !in domSources) return false
        return MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint) != null
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val out = mutableListOf<ExtractedMediaResource>()

        // 1. Parse raw HTML if provided (supports standalone crawling & unit tests)
        val html = request.htmlContent
        if (!html.isNullOrBlank()) {
            val base = request.pageUrl.ifBlank { request.url }
            val candidates = linkedSetOf<String>()
            srcAttrRegex.findAll(html).forEach { m ->
                val raw = m.groupValues[1].trim()
                resolveRelativeUrl(base, raw)?.let { candidates.add(it) }
            }
            jsonContentUrlRegex.findAll(html).forEach { m ->
                val unescaped = m.groupValues[1].replace("\\/", "/")
                candidates.add(unescaped)
            }
            candidates.forEach { candidateUrl ->
                val kind = MediaUrlClassifier.classify(candidateUrl, null, false) ?: return@forEach
                val drm = kind == MediaKind.UNSUPPORTED_OR_DRM
                val h = MediaUrlClassifier.inferResolutionFromUrl(candidateUrl)
                out.add(
                    ExtractedMediaResource(
                        url = candidateUrl,
                        pageUrl = base,
                        title = request.title,
                        kind = kind,
                        formatLabel = MediaUrlClassifier.formatLabel(candidateUrl, null, kind),
                        thumbnailUrl = request.thumbnailUrl,
                        height = h,
                        qualityLabel = if (h > 0) "${h}p" else MediaUrlClassifier.formatLabel(candidateUrl, null, kind),
                        headers = request.headers,
                        cookies = request.cookies,
                        userAgent = request.userAgent,
                        isDrmProtected = drm,
                        drmReason = if (drm) MediaUrlClassifier.detectDrmReason(candidateUrl, null) else null,
                        pluginId = id,
                        pluginName = name,
                        sourceKind = "HTML"
                    )
                )
            }
        }

        // 2. Also handle single DOM element payload from WebView MutationObserver bridge
        if (out.isEmpty()) {
            val kind = MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint)
            if (kind != null) {
                val drm = kind == MediaKind.UNSUPPORTED_OR_DRM || request.isDrmHint
                val h = if (request.height > 0) request.height else MediaUrlClassifier.inferResolutionFromUrl(request.url)
                out.add(
                    ExtractedMediaResource(
                        url = request.url,
                        pageUrl = request.pageUrl,
                        title = request.title,
                        mimeType = request.mimeType,
                        kind = kind,
                        formatLabel = MediaUrlClassifier.formatLabel(request.url, request.mimeType, kind),
                        thumbnailUrl = request.thumbnailUrl,
                        durationMs = request.durationMs,
                        width = request.width,
                        height = h,
                        qualityLabel = if (h > 0) "${h}p" else MediaUrlClassifier.formatLabel(request.url, request.mimeType, kind),
                        headers = request.headers,
                        cookies = request.cookies,
                        userAgent = request.userAgent,
                        isDrmProtected = drm,
                        drmReason = if (drm) {
                            if (request.isDrmHint) "Protected media stream (EME/DRM detected)"
                            else MediaUrlClassifier.detectDrmReason(request.url, request.mimeType)
                        } else null,
                        pluginId = id,
                        pluginName = name,
                        sourceKind = request.sourceKind
                    )
                )
            }
        }

        return PluginExtractionResult(resources = out, handled = out.isNotEmpty())
    }
}

/**
 * Parses RFC 8216 HLS (.m3u8) master & media playlists, discovering resolutions, bitrates,
 * audio/subtitle tracks, and durations while flagging encrypted/DRM playlists strictly.
 */
class HlsPlugin : MediaPlugin {
    override val id = "core.hls_parser"
    override val name = "HLS Playlist Plugin"
    override val version = "1.0.0"
    override val category = PluginCategory.HLS_PARSER
    override val priority = 50
    override val supportedWebsites = "HLS (.m3u8) master & media playlists"

    override fun matches(request: PluginExtractionRequest): Boolean {
        val kind = MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint)
        return kind == MediaKind.HLS_STREAM
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val rawManifest = request.manifestContent ?: run {
            val headers = request.headers.ifEmpty {
                request.pageUrl.takeIf { it.isNotBlank() }?.let { mapOf("Referer" to it) }.orEmpty()
            }
            val fetch = httpEngine.fetchText(request.url, headers, request.cookies, request.userAgent, proxyConfig)
            fetch.getOrElse { err ->
                // Return the stream candidate honestly even if manifest fetch requires auth/failed
                return PluginExtractionResult(
                    resources = listOf(
                        ExtractedMediaResource(
                            url = request.url,
                            pageUrl = request.pageUrl,
                            title = request.title,
                            mimeType = "application/x-mpegURL",
                            kind = MediaKind.HLS_STREAM,
                            formatLabel = "HLS",
                            thumbnailUrl = request.thumbnailUrl,
                            durationMs = request.durationMs,
                            headers = headers,
                            cookies = request.cookies,
                            userAgent = request.userAgent,
                            pluginId = id,
                            pluginName = name,
                            sourceKind = request.sourceKind
                        )
                    ),
                    handled = true,
                    errorMessage = err.message ?: "Manifest fetch failed"
                )
            }
        }

        return runCatching {
            val pl = HlsParser.parse(rawManifest, request.url)
            val durMs = if (pl.totalDurationSec > 0.0) (pl.totalDurationSec * 1000.0).toLong() else request.durationMs

            if (pl.isEncryptedOrDrm) {
                return@runCatching PluginExtractionResult(
                    resources = listOf(
                        ExtractedMediaResource(
                            url = request.url,
                            pageUrl = request.pageUrl,
                            title = request.title,
                            mimeType = "application/x-mpegURL",
                            kind = MediaKind.UNSUPPORTED_OR_DRM,
                            formatLabel = "DRM",
                            thumbnailUrl = request.thumbnailUrl,
                            durationMs = durMs,
                            isDrmProtected = true,
                            drmReason = pl.drmReason ?: "Encrypted/DRM HLS stream",
                            pluginId = id,
                            pluginName = name,
                            sourceKind = request.sourceKind
                        )
                    ),
                    handled = true,
                    note = pl.drmReason
                )
            }

            val resources = if (pl.variants.isNotEmpty()) {
                pl.variants.map { t ->
                    ExtractedMediaResource(
                        url = t.url,
                        pageUrl = request.pageUrl,
                        title = request.title,
                        mimeType = "application/x-mpegURL",
                        kind = MediaKind.HLS_STREAM,
                        formatLabel = "HLS",
                        thumbnailUrl = request.thumbnailUrl,
                        durationMs = durMs,
                        width = t.width,
                        height = t.height,
                        bandwidthBps = t.bandwidthBps,
                        qualityLabel = t.label,
                        audioTracks = pl.audioTracks,
                        subtitleTracks = pl.subtitleTracks,
                        headers = request.headers,
                        cookies = request.cookies,
                        userAgent = request.userAgent,
                        pluginId = id,
                        pluginName = name,
                        sourceKind = request.sourceKind
                    )
                }
            } else {
                listOf(
                    ExtractedMediaResource(
                        url = request.url,
                        pageUrl = request.pageUrl,
                        title = request.title,
                        mimeType = "application/x-mpegURL",
                        kind = MediaKind.HLS_STREAM,
                        formatLabel = "HLS",
                        thumbnailUrl = request.thumbnailUrl,
                        durationMs = durMs,
                        qualityLabel = if (pl.segments.isNotEmpty()) "${pl.segments.size} segments" else "HLS",
                        audioTracks = pl.audioTracks,
                        subtitleTracks = pl.subtitleTracks,
                        headers = request.headers,
                        cookies = request.cookies,
                        userAgent = request.userAgent,
                        pluginId = id,
                        pluginName = name,
                        sourceKind = request.sourceKind
                    )
                )
            }
            PluginExtractionResult(
                resources = resources,
                handled = true,
                note = if (pl.isMaster) "${pl.variants.size} HLS variants" else "${pl.segments.size} HLS segments"
            )
        }.getOrElse { err ->
            PluginExtractionResult(handled = false, errorMessage = err.message ?: "Invalid HLS playlist")
        }
    }
}

/**
 * Parses MPEG-DASH (.mpd) manifests, identifying video/audio/subtitle representations
 * and strictly flagging ContentProtection (DRM) schemes without bypassing.
 */
class DashPlugin : MediaPlugin {
    override val id = "core.dash_parser"
    override val name = "DASH Manifest Plugin"
    override val version = "1.0.0"
    override val category = PluginCategory.DASH_PARSER
    override val priority = 50
    override val supportedWebsites = "MPEG-DASH (.mpd) manifests"

    override fun matches(request: PluginExtractionRequest): Boolean {
        val kind = MediaUrlClassifier.classify(request.url, request.mimeType, request.isDrmHint)
        return kind == MediaKind.DASH_STREAM
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val rawManifest = request.manifestContent ?: run {
            val headers = request.headers.ifEmpty {
                request.pageUrl.takeIf { it.isNotBlank() }?.let { mapOf("Referer" to it) }.orEmpty()
            }
            val fetch = httpEngine.fetchText(request.url, headers, request.cookies, request.userAgent, proxyConfig)
            fetch.getOrElse { err ->
                return PluginExtractionResult(
                    resources = listOf(
                        ExtractedMediaResource(
                            url = request.url,
                            pageUrl = request.pageUrl,
                            title = request.title,
                            mimeType = "application/dash+xml",
                            kind = MediaKind.DASH_STREAM,
                            formatLabel = "DASH",
                            thumbnailUrl = request.thumbnailUrl,
                            durationMs = request.durationMs,
                            headers = headers,
                            cookies = request.cookies,
                            userAgent = request.userAgent,
                            pluginId = id,
                            pluginName = name,
                            sourceKind = request.sourceKind
                        )
                    ),
                    handled = true,
                    errorMessage = err.message ?: "Manifest fetch failed"
                )
            }
        }

        return runCatching {
            val mpd = DashParser.parse(rawManifest, request.url)
            val durMs = if (mpd.durationSec > 0.0) (mpd.durationSec * 1000.0).toLong() else request.durationMs

            if (mpd.isDrmProtected) {
                return@runCatching PluginExtractionResult(
                    resources = listOf(
                        ExtractedMediaResource(
                            url = request.url,
                            pageUrl = request.pageUrl,
                            title = request.title,
                            mimeType = "application/dash+xml",
                            kind = MediaKind.UNSUPPORTED_OR_DRM,
                            formatLabel = "DRM",
                            thumbnailUrl = request.thumbnailUrl,
                            durationMs = durMs,
                            isDrmProtected = true,
                            drmReason = mpd.drmReason ?: "DRM-protected DASH manifest",
                            pluginId = id,
                            pluginName = name,
                            sourceKind = request.sourceKind
                        )
                    ),
                    handled = true,
                    note = mpd.drmReason
                )
            }

            val audioTracks = mpd.audioRepresentations.map { it.track }
            val resources = if (mpd.videoRepresentations.isNotEmpty()) {
                mpd.videoRepresentations.map { rep ->
                    ExtractedMediaResource(
                        url = request.url,
                        pageUrl = request.pageUrl,
                        title = request.title,
                        mimeType = rep.track.mimeType ?: "application/dash+xml",
                        kind = MediaKind.DASH_STREAM,
                        formatLabel = "DASH",
                        thumbnailUrl = request.thumbnailUrl,
                        durationMs = durMs,
                        width = rep.track.width,
                        height = rep.track.height,
                        bandwidthBps = rep.track.bandwidthBps,
                        qualityLabel = rep.track.label,
                        audioTracks = audioTracks,
                        subtitleTracks = mpd.subtitleTracks,
                        headers = request.headers,
                        cookies = request.cookies,
                        userAgent = request.userAgent,
                        pluginId = id,
                        pluginName = name,
                        sourceKind = request.sourceKind
                    )
                }
            } else {
                listOf(
                    ExtractedMediaResource(
                        url = request.url,
                        pageUrl = request.pageUrl,
                        title = request.title,
                        mimeType = "application/dash+xml",
                        kind = MediaKind.DASH_STREAM,
                        formatLabel = "DASH",
                        thumbnailUrl = request.thumbnailUrl,
                        durationMs = durMs,
                        audioTracks = audioTracks,
                        subtitleTracks = mpd.subtitleTracks,
                        headers = request.headers,
                        cookies = request.cookies,
                        userAgent = request.userAgent,
                        pluginId = id,
                        pluginName = name,
                        sourceKind = request.sourceKind
                    )
                )
            }
            PluginExtractionResult(
                resources = resources,
                handled = true,
                note = "${mpd.videoRepresentations.size} video / ${audioTracks.size} audio reps"
            )
        }.getOrElse { err ->
            PluginExtractionResult(handled = false, errorMessage = err.message ?: "Invalid DASH manifest")
        }
    }
}

internal fun resolveRelativeUrl(baseUrl: String, candidate: String): String? {
    val trimmed = candidate.trim()
    if (trimmed.isEmpty() || trimmed.startsWith("javascript:", true) || trimmed.startsWith("#")) return null
    if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
    if (trimmed.startsWith("blob:", true)) return trimmed
    return runCatching { java.net.URI(baseUrl).resolve(trimmed).toString() }.getOrNull()
}
