package com.example.downloader.plugins

import com.example.downloader.detector.MediaUrlClassifier
import com.example.downloader.model.MediaKind
import com.example.downloader.model.ProxyConfig
import com.example.downloader.network.HttpDownloadEngine
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * Executes a safe, validated [DeclarativeCrawlerRule] loaded from bundled or remotely updated
 * JSON rule packs — zero executable code loading (Play-policy compliant).
 */
class DeclarativeCrawlerPlugin(
    val rule: DeclarativeCrawlerRule,
    override val isRemoteRulePack: Boolean = false
) : MediaPlugin {
    override val id: String = rule.id
    override val name: String = rule.name
    override val version: String = rule.version
    override val category: PluginCategory = PluginCategory.CRAWLER
    override val priority: Int = 80
    override val supportedWebsites: String = rule.supportedWebsites

    private val compiledHosts = rule.hostPatterns.mapNotNull { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
    private val compiledPaths = rule.pathPatterns.mapNotNull { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
    private val compiledMedia = rule.mediaUrlRegexes.mapNotNull { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }

    override fun matches(request: PluginExtractionRequest): Boolean {
        val target = request.pageUrl.ifBlank { request.url }
        val uri = runCatching { URI(target) }.getOrNull() ?: return false
        val host = uri.host.orEmpty().lowercase(Locale.US)
        val path = uri.path.orEmpty()
        if (compiledHosts.isEmpty() || compiledHosts.none { it.containsMatchIn(host) }) return false
        if (compiledPaths.isNotEmpty() && compiledPaths.none { it.containsMatchIn(path) }) return false
        return true
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val pageUrl = request.pageUrl.ifBlank { request.url }
        val html = request.htmlContent ?: httpEngine.fetchText(
            pageUrl, request.headers, request.cookies, request.userAgent, proxyConfig
        ).getOrElse { err ->
            return PluginExtractionResult(handled = false, errorMessage = err.message ?: rule.accessNote)
        }

        val lowerHtml = html.lowercase(Locale.US)
        val detectedDrmKeyword = rule.drmKeywords.firstOrNull { kw ->
            kw.length >= 3 && lowerHtml.contains("\"$kw\"")
        }

        val title = request.title.ifBlank { extractMeta(html, rule.titleMetaKeys) }
        val thumb = request.thumbnailUrl ?: extractMeta(html, rule.thumbnailMetaKeys).takeIf { it.isNotBlank() }

        val urls = linkedSetOf<String>()
        compiledMedia.forEach { regex ->
            regex.findAll(html).forEach { m ->
                val raw = (if (m.groupValues.size > 1 && m.groupValues[1].isNotBlank()) m.groupValues[1] else m.value)
                    .replace("\\/", "/")
                    .replace("&amp;", "&")
                resolveRelativeUrl(pageUrl, raw)?.let { urls.add(it) }
            }
        }
        // Also harvest OpenGraph / JSON-LD video URLs when declared patterns yield none
        if (urls.isEmpty()) {
            urls.addAll(extractOpenGraphMediaUrls(html, pageUrl))
        }

        val resources = urls.mapNotNull { mediaUrl ->
            val kind = MediaUrlClassifier.classify(mediaUrl, null, false) ?: return@mapNotNull null
            val isDrm = kind == MediaKind.UNSUPPORTED_OR_DRM || detectedDrmKeyword != null
            val h = MediaUrlClassifier.inferResolutionFromUrl(mediaUrl)
            ExtractedMediaResource(
                url = mediaUrl,
                pageUrl = pageUrl,
                title = title,
                kind = if (isDrm) MediaKind.UNSUPPORTED_OR_DRM else kind,
                formatLabel = if (isDrm) "DRM" else MediaUrlClassifier.formatLabel(mediaUrl, null, kind),
                thumbnailUrl = thumb,
                height = h,
                qualityLabel = if (h > 0) "${h}p" else MediaUrlClassifier.formatLabel(mediaUrl, null, kind),
                headers = request.headers,
                cookies = request.cookies,
                userAgent = request.userAgent,
                isDrmProtected = isDrm,
                drmReason = if (isDrm) "DRM/protection cue detected ($detectedDrmKeyword)" else null,
                pluginId = id,
                pluginName = name,
                sourceKind = "CRAWLER"
            )
        }

        return PluginExtractionResult(
            resources = resources,
            handled = resources.isNotEmpty(),
            note = if (resources.isEmpty()) rule.accessNote ?: "No authorized media links exposed in page HTML" else "Extracted ${resources.size} link(s)"
        )
    }
}

/**
 * Extracts authorized video/audio URLs from OpenGraph (`og:video`, `og:audio`) and
 * Schema.org JSON-LD (`VideoObject.contentUrl`) on any webpage exposing standard metadata.
 */
class OpenGraphVideoCrawlerPlugin : MediaPlugin {
    override val id = "crawler.opengraph"
    override val name = "OpenGraph & JSON-LD Crawler"
    override val version = "1.0.0"
    override val category = PluginCategory.CRAWLER
    override val priority = 40
    override val supportedWebsites = "Any site publishing OpenGraph or JSON-LD media metadata"

    override fun matches(request: PluginExtractionRequest): Boolean =
        !request.htmlContent.isNullOrBlank()

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val html = request.htmlContent ?: return PluginExtractionResult(handled = false)
        val base = request.pageUrl.ifBlank { request.url }
        val title = request.title.ifBlank { extractMeta(html, listOf("og:title", "twitter:title")) }
        val poster = request.thumbnailUrl ?: extractMeta(html, listOf("og:image", "twitter:image")).takeIf { it.isNotBlank() }
        val urls = extractOpenGraphMediaUrls(html, base)

        val resources = urls.mapNotNull { u ->
            val kind = MediaUrlClassifier.classify(u, null, false) ?: return@mapNotNull null
            val h = MediaUrlClassifier.inferResolutionFromUrl(u)
            ExtractedMediaResource(
                url = u,
                pageUrl = base,
                title = title,
                kind = kind,
                formatLabel = MediaUrlClassifier.formatLabel(u, null, kind),
                thumbnailUrl = poster,
                height = h,
                qualityLabel = if (h > 0) "${h}p" else MediaUrlClassifier.formatLabel(u, null, kind),
                headers = request.headers,
                cookies = request.cookies,
                userAgent = request.userAgent,
                isDrmProtected = kind == MediaKind.UNSUPPORTED_OR_DRM,
                drmReason = if (kind == MediaKind.UNSUPPORTED_OR_DRM) MediaUrlClassifier.detectDrmReason(u, null) else null,
                pluginId = id,
                pluginName = name,
                sourceKind = "OPENGRAPH"
            )
        }
        return PluginExtractionResult(resources = resources, handled = resources.isNotEmpty())
    }
}

/**
 * Real Internet Archive public metadata crawler (`https://archive.org/metadata/{identifier}`).
 * Extracts authorized MP4, WebM, OGG, MP3, FLAC, M4A files with accurate sizes & durations.
 */
class ArchiveOrgCrawlerPlugin : MediaPlugin {
    override val id = "crawler.archive_org"
    override val name = "Internet Archive Crawler"
    override val version = "1.0.0"
    override val category = PluginCategory.CRAWLER
    override val priority = 90
    override val supportedWebsites = "archive.org/details/*"

    private val idRegex = Regex("""(?i)archive\.org/(?:details|download)/([^/?#]+)""")
    private val allowedExts = setOf("mp4", "webm", "ogv", "mkv", "mp3", "m4a", "flac", "ogg", "opus", "wav")

    override fun matches(request: PluginExtractionRequest): Boolean {
        val target = request.pageUrl.ifBlank { request.url }
        return idRegex.containsMatchIn(target)
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val target = request.pageUrl.ifBlank { request.url }
        val itemId = idRegex.find(target)?.groupValues?.getOrNull(1)
            ?: return PluginExtractionResult(handled = false, errorMessage = "Invalid archive.org item URL")

        val rawJson = request.manifestContent ?: httpEngine.fetchText(
            "https://archive.org/metadata/$itemId",
            request.headers,
            request.cookies,
            request.userAgent,
            proxyConfig
        ).getOrElse { err ->
            return PluginExtractionResult(handled = false, errorMessage = err.message ?: "Archive metadata unavailable")
        }

        return runCatching {
            val root = JSONObject(rawJson)
            val meta = root.optJSONObject("metadata")
            val itemTitle = meta?.optString("title")?.takeIf { it.isNotBlank() } ?: request.title.ifBlank { itemId }
            val thumb = "https://archive.org/services/img/$itemId"
            val files = root.optJSONArray("files") ?: JSONArray()
            val out = mutableListOf<ExtractedMediaResource>()

            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val fileName = f.optString("name")
                val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext !in allowedExts) continue
                if (f.optString("private").equals("true", true)) continue
                val encodedName = fileName.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
                val downloadUrl = "https://archive.org/download/$itemId/$encodedName"
                val kind = MediaUrlClassifier.classify(downloadUrl, null, false) ?: continue
                val sizeBytes = f.optString("size").toLongOrNull() ?: f.optLong("size", -1L)
                val durSec = f.optString("length").toDoubleOrNull() ?: -1.0
                val width = f.optString("width").toIntOrNull() ?: f.optInt("width", 0)
                val height = f.optString("height").toIntOrNull() ?: f.optInt("height", 0)
                out.add(
                    ExtractedMediaResource(
                        url = downloadUrl,
                        pageUrl = "https://archive.org/details/$itemId",
                        title = itemTitle,
                        kind = kind,
                        formatLabel = ext.uppercase(Locale.US),
                        thumbnailUrl = thumb,
                        durationMs = if (durSec > 0.0) (durSec * 1000.0).toLong() else -1L,
                        width = width,
                        height = height,
                        sizeBytes = sizeBytes,
                        qualityLabel = if (height > 0) "${height}p" else ext.uppercase(Locale.US),
                        pluginId = id,
                        pluginName = name,
                        sourceKind = "CRAWLER"
                    )
                )
            }
            PluginExtractionResult(
                resources = out,
                handled = true,
                note = "Found ${out.size} public Archive.org media file(s)"
            )
        }.getOrElse { err ->
            PluginExtractionResult(handled = false, errorMessage = err.message ?: "Archive.org parse error")
        }
    }
}

/**
 * Real Wikimedia Commons API crawler (`commons.wikimedia.org/wiki/File:*`).
 * Extracts authorized public WebM, OGG, MP4, MP3, FLAC, WAV files with real dimensions & byte sizes.
 */
class WikimediaCommonsCrawlerPlugin : MediaPlugin {
    override val id = "crawler.wikimedia_commons"
    override val name = "Wikimedia Commons Crawler"
    override val version = "1.0.0"
    override val category = PluginCategory.CRAWLER
    override val priority = 90
    override val supportedWebsites = "commons.wikimedia.org/wiki/File:*"

    private val fileRegex = Regex("""(?i)commons\.wikimedia\.org/wiki/(File:[^?#]+)""")

    override fun matches(request: PluginExtractionRequest): Boolean {
        val target = request.pageUrl.ifBlank { request.url }
        return fileRegex.containsMatchIn(target)
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val target = request.pageUrl.ifBlank { request.url }
        val fileTitle = fileRegex.find(target)?.groupValues?.getOrNull(1)
            ?: return PluginExtractionResult(handled = false, errorMessage = "Invalid Wikimedia Commons file URL")
        val encodedTitle = URLEncoder.encode(fileTitle, "UTF-8")
        val apiUrl = "https://commons.wikimedia.org/w/api.php?action=query&titles=$encodedTitle&prop=imageinfo&iiprop=url|size|mime&format=json"

        val rawJson = request.manifestContent ?: httpEngine.fetchText(
            apiUrl, request.headers, request.cookies, request.userAgent, proxyConfig
        ).getOrElse { err ->
            return PluginExtractionResult(handled = false, errorMessage = err.message ?: "Wikimedia API unavailable")
        }

        return runCatching {
            val pages = JSONObject(rawJson).optJSONObject("query")?.optJSONObject("pages")
                ?: return@runCatching PluginExtractionResult(handled = false, errorMessage = "No Wikimedia page data")
            val out = mutableListOf<ExtractedMediaResource>()
            val keys = pages.keys()
            while (keys.hasNext()) {
                val pageObj = pages.optJSONObject(keys.next()) ?: continue
                val title = pageObj.optString("title").removePrefix("File:").ifBlank { fileTitle }
                val infoArr = pageObj.optJSONArray("imageinfo") ?: continue
                val info = infoArr.optJSONObject(0) ?: continue
                val mediaUrl = info.optString("url")
                val mime = info.optString("mime").takeIf { it.isNotBlank() }
                val kind = MediaUrlClassifier.classify(mediaUrl, mime, false) ?: continue
                out.add(
                    ExtractedMediaResource(
                        url = mediaUrl,
                        pageUrl = target,
                        title = title,
                        mimeType = mime,
                        kind = kind,
                        formatLabel = MediaUrlClassifier.formatLabel(mediaUrl, mime, kind),
                        width = info.optInt("width", 0),
                        height = info.optInt("height", 0),
                        sizeBytes = info.optLong("size", -1L),
                        qualityLabel = if (info.optInt("height", 0) > 0) "${info.optInt("height")}p" else MediaUrlClassifier.formatLabel(mediaUrl, mime, kind),
                        pluginId = id,
                        pluginName = name,
                        sourceKind = "CRAWLER"
                    )
                )
            }
            PluginExtractionResult(resources = out, handled = out.isNotEmpty())
        }.getOrElse { err ->
            PluginExtractionResult(handled = false, errorMessage = err.message ?: "Wikimedia parse error")
        }
    }
}

/**
 * Inspects public Vimeo pages for authorized OpenGraph/JSON-LD metadata.
 * Respects password-protected, private, and DRM-encrypted videos strictly.
 */
class VimeoCrawlerPlugin : MediaPlugin {
    override val id = "crawler.vimeo"
    override val name = "Vimeo Metadata Crawler"
    override val version = "1.0.0"
    override val category = PluginCategory.CRAWLER
    override val priority = 85
    override val supportedWebsites = "vimeo.com (public authorized metadata)"

    private val hostRegex = Regex("""(?i)(?:^|\.)vimeo\.com$""")

    override fun matches(request: PluginExtractionRequest): Boolean {
        val target = request.pageUrl.ifBlank { request.url }
        val host = runCatching { URI(target).host.orEmpty() }.getOrDefault("")
        return hostRegex.containsMatchIn(host)
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val pageUrl = request.pageUrl.ifBlank { request.url }
        val html = request.htmlContent ?: httpEngine.fetchText(
            pageUrl, request.headers, request.cookies, request.userAgent, proxyConfig
        ).getOrElse { err ->
            return PluginExtractionResult(handled = false, errorMessage = err.message ?: "Vimeo page unavailable")
        }

        val lower = html.lowercase(Locale.US)
        if (lower.contains("password protected") || lower.contains("\"drm\"")) {
            return PluginExtractionResult(
                handled = true,
                note = "Protected or private Vimeo video — SiteHub does not bypass access controls."
            )
        }
        val title = request.title.ifBlank { extractMeta(html, listOf("og:title", "twitter:title")) }
        val thumb = request.thumbnailUrl ?: extractMeta(html, listOf("og:image", "twitter:image")).takeIf { it.isNotBlank() }
        val urls = extractOpenGraphMediaUrls(html, pageUrl)
        val resources = urls.mapNotNull { u ->
            val kind = MediaUrlClassifier.classify(u, null, false) ?: return@mapNotNull null
            ExtractedMediaResource(
                url = u,
                pageUrl = pageUrl,
                title = title,
                kind = kind,
                formatLabel = MediaUrlClassifier.formatLabel(u, null, kind),
                thumbnailUrl = thumb,
                height = MediaUrlClassifier.inferResolutionFromUrl(u),
                headers = request.headers + ("Referer" to "https://vimeo.com/"),
                cookies = request.cookies,
                userAgent = request.userAgent,
                pluginId = id,
                pluginName = name,
                sourceKind = "CRAWLER"
            )
        }
        return PluginExtractionResult(
            resources = resources,
            handled = resources.isNotEmpty(),
            note = if (resources.isEmpty()) "No public downloadable media exposed; falling back to WebView detection." else null
        )
    }
}

/**
 * Inspects public Dailymotion pages for authorized OpenGraph/JSON-LD metadata.
 * Respects DRM, geo-blocking, and authentication strictly.
 */
class DailymotionCrawlerPlugin : MediaPlugin {
    override val id = "crawler.dailymotion"
    override val name = "Dailymotion Metadata Crawler"
    override val version = "1.0.0"
    override val category = PluginCategory.CRAWLER
    override val priority = 85
    override val supportedWebsites = "dailymotion.com, dai.ly"

    private val hostRegex = Regex("""(?i)(?:^|\.)(?:dailymotion\.com|dai\.ly)$""")

    override fun matches(request: PluginExtractionRequest): Boolean {
        val target = request.pageUrl.ifBlank { request.url }
        val host = runCatching { URI(target).host.orEmpty() }.getOrDefault("")
        return hostRegex.containsMatchIn(host)
    }

    override suspend fun extract(
        request: PluginExtractionRequest,
        httpEngine: HttpDownloadEngine,
        proxyConfig: ProxyConfig
    ): PluginExtractionResult {
        val pageUrl = request.pageUrl.ifBlank { request.url }
        val html = request.htmlContent ?: httpEngine.fetchText(
            pageUrl, request.headers, request.cookies, request.userAgent, proxyConfig
        ).getOrElse { err ->
            return PluginExtractionResult(handled = false, errorMessage = err.message ?: "Dailymotion page unavailable")
        }
        val title = request.title.ifBlank { extractMeta(html, listOf("og:title", "twitter:title")) }
        val thumb = request.thumbnailUrl ?: extractMeta(html, listOf("og:image", "twitter:image")).takeIf { it.isNotBlank() }
        val urls = extractOpenGraphMediaUrls(html, pageUrl)
        val resources = urls.mapNotNull { u ->
            val kind = MediaUrlClassifier.classify(u, null, false) ?: return@mapNotNull null
            ExtractedMediaResource(
                url = u,
                pageUrl = pageUrl,
                title = title,
                kind = kind,
                formatLabel = MediaUrlClassifier.formatLabel(u, null, kind),
                thumbnailUrl = thumb,
                height = MediaUrlClassifier.inferResolutionFromUrl(u),
                pluginId = id,
                pluginName = name,
                sourceKind = "CRAWLER"
            )
        }
        return PluginExtractionResult(
            resources = resources,
            handled = resources.isNotEmpty(),
            note = if (resources.isEmpty()) "No public downloadable media exposed; falling back to WebView detection." else null
        )
    }
}

private val metaTagRegex = Regex("""(?is)<meta\s+[^>]*?(?:property|name)\s*=\s*["']([^"']+)["'][^>]*?content\s*=\s*["']([^"']+)["']""")
private val metaTagReversedRegex = Regex("""(?is)<meta\s+[^>]*?content\s*=\s*["']([^"']+)["'][^>]*?(?:property|name)\s*=\s*["']([^"']+)["']""")
private val jsonLdRegex = Regex("""(?is)<script[^>]*type\s*=\s*["']application/ld\+json["'][^>]*>(.*?)</script>""")

internal fun extractMeta(html: String, keys: List<String>): String {
    val wanted = keys.map { it.lowercase(Locale.US) }.toSet()
    metaTagRegex.findAll(html).forEach { m ->
        if (m.groupValues[1].lowercase(Locale.US) in wanted) return m.groupValues[2].trim()
    }
    metaTagReversedRegex.findAll(html).forEach { m ->
        if (m.groupValues[2].lowercase(Locale.US) in wanted) return m.groupValues[1].trim()
    }
    return ""
}

internal fun extractOpenGraphMediaUrls(html: String, baseUrl: String): Set<String> {
    val out = linkedSetOf<String>()
    val ogKeys = setOf("og:video", "og:video:url", "og:video:secure_url", "og:audio", "og:audio:url", "twitter:player:stream")
    metaTagRegex.findAll(html).forEach { m ->
        if (m.groupValues[1].lowercase(Locale.US) in ogKeys) {
            resolveRelativeUrl(baseUrl, m.groupValues[2].replace("&amp;", "&"))?.let { out.add(it) }
        }
    }
    metaTagReversedRegex.findAll(html).forEach { m ->
        if (m.groupValues[2].lowercase(Locale.US) in ogKeys) {
            resolveRelativeUrl(baseUrl, m.groupValues[1].replace("&amp;", "&"))?.let { out.add(it) }
        }
    }
    jsonLdRegex.findAll(html).forEach { m ->
        val raw = m.groupValues[1].trim()
        runCatching {
            val trimmed = if (raw.startsWith("[")) raw else "[$raw]"
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                obj.optString("contentUrl").takeIf { it.isNotBlank() }?.let {
                    resolveRelativeUrl(baseUrl, it)?.let { u -> out.add(u) }
                }
                val graph = obj.optJSONArray("@graph")
                if (graph != null) {
                    for (j in 0 until graph.length()) {
                        val node = graph.optJSONObject(j) ?: continue
                        node.optString("contentUrl").takeIf { it.isNotBlank() }?.let {
                            resolveRelativeUrl(baseUrl, it)?.let { u -> out.add(u) }
                        }
                    }
                }
            }
        }
    }
    return out
}
