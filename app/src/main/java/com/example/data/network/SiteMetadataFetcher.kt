package com.example.data.network

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Html
import android.util.Base64
import com.example.util.FaviconCache
import com.example.util.ImageBytesUtils
import com.example.util.UrlUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class FetchedSiteMetadata(
    val finalUrl: String,
    val title: String,
    val faviconUrl: String?,
    val faviconBytes: ByteArray?
)

class SiteMetadataFetcher(
    private val okHttpClient: OkHttpClient,
    private val faviconCache: FaviconCache? = null
) {

    // Tight per-call deadlines so slow/blocked hosts never hang the Add Site or Refresh UI
    private val probeClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .callTimeout(5, TimeUnit.SECONDS)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private val iconClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .callTimeout(3500, TimeUnit.MILLISECONDS)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    private val titleRegex = Regex(
        """<title[^>]*>(.*?)</title>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val ogTitleRegex = Regex(
        """<meta\b[^>]*\b(?:property|name)\s*=\s*["']?(?:og:title|twitter:title)["']?[^>]*\bcontent\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ogImageRegex = Regex(
        """<meta\b[^>]*\b(?:property|name)\s*=\s*["']?(?:og:image|twitter:image|og:image:secure_url)["']?[^>]*\bcontent\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val ogImageReversedRegex = Regex(
        """<meta\b[^>]*\bcontent\s*=\s*["']([^"']+)["'][^>]*\b(?:property|name)\s*=\s*["']?(?:og:image|twitter:image|og:image:secure_url)["']?""",
        RegexOption.IGNORE_CASE
    )
    private val linkTagRegex = Regex("""<link\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val relAttrRegex = Regex("""\brel\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val hrefAttrRegex = Regex("""\bhref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val sizesAttrRegex = Regex("""\bsizes\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val typeAttrRegex = Regex("""\btype\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)

    /**
     * Verifies that [normalizedUrl] loads over HTTP(S), extracts the page title and best
     * decodable icon/poster candidate (apple-touch-icon, PNG icon, manifest.json icon,
     * og:image/twitter:image, /favicon.ico, or S2 favicon fallback), and validates the
     * image bytes before returning them.
     */
    suspend fun verifyAndFetch(
        normalizedUrl: String,
        bypassCache: Boolean = false,
        fetchIcons: Boolean = true
    ): Result<FetchedSiteMetadata> =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(normalizedUrl)
                    .header("User-Agent", userAgent)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .get()
                    .build()

                probeClient.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code !in 200..399) {
                        return@withContext Result.failure(
                            IOException("Site responded with HTTP $code. Check the URL and try again.")
                        )
                    }

                    val finalUrl = response.request.url.toString()
                    val body = response.body
                    val contentType = body?.contentType()?.subtype.orEmpty().lowercase()

                    val html = if (body != null && (contentType.contains("html") || contentType.contains("xml") || contentType.isEmpty())) {
                        readBoundedText(body.source(), MAX_HTML_BYTES)
                    } else {
                        ""
                    }

                    val rawTitle = parseTitle(html)
                    val title = rawTitle?.takeIf { it.isNotBlank() } ?: UrlUtils.fallbackName(finalUrl)

                    val baseUrl = parseBaseHref(html, finalUrl) ?: finalUrl
                    val pageLinks = parseIconLinks(html, baseUrl)
                    val ogLinks = parseOgImageLinks(html, baseUrl)

                    if (!fetchIcons) {
                        val quickHint = (pageLinks + ogLinks).firstOrNull { !it.startsWith("data:", true) }
                            ?.let { UrlUtils.resolveIconUrl(finalUrl, it) }
                        return@withContext Result.success(
                            FetchedSiteMetadata(
                                finalUrl = finalUrl,
                                title = title,
                                faviconUrl = quickHint,
                                faviconBytes = null
                            )
                        )
                    }

                    val pageCandidates = buildList {
                        addAll(pageLinks)
                        parseManifestUrl(html, baseUrl)?.let { manifestUrl ->
                            addAll(fetchManifestIcons(manifestUrl, finalUrl))
                        }
                        addAll(ogLinks)
                    }.distinct()
                    val fallbackCandidates = UrlUtils.faviconFallbackUrls(finalUrl)
                    val iconCandidates = (pageCandidates.take(6) + fallbackCandidates).distinct()

                    val resolved = fetchFirstValidIcon(
                        candidates = iconCandidates,
                        refererUrl = finalUrl,
                        siteUrl = finalUrl,
                        bypassCache = bypassCache
                    )
                    val resolvedFaviconUrl = resolved?.first
                    val resolvedFaviconBytes = resolved?.second
                    val fallbackStoredUrl = resolvedFaviconUrl
                        ?: iconCandidates.firstOrNull { !it.startsWith("data:", true) }
                            ?.let { UrlUtils.resolveIconUrl(finalUrl, it) }

                    Result.success(
                        FetchedSiteMetadata(
                            finalUrl = finalUrl,
                            title = title,
                            faviconUrl = fallbackStoredUrl,
                            faviconBytes = resolvedFaviconBytes
                        )
                    )
                }
            } catch (_: UnknownHostException) {
                Result.failure(IOException("Could not find this host. Check the spelling or your internet connection."))
            } catch (_: SocketTimeoutException) {
                Result.failure(IOException("Connection timed out while checking the site."))
            } catch (_: SSLException) {
                Result.failure(IOException("Secure HTTPS connection failed for this site."))
            } catch (e: IOException) {
                Result.failure(IOException(e.message ?: "Unable to reach this site."))
            } catch (_: Exception) {
                Result.failure(IOException("Failed to load site metadata."))
            }
        }

    /**
     * Tries the resolved [existingFaviconUrl] and standard fallback icon URLs
     * (`/apple-touch-icon.png`, `/favicon.ico`, Google S2, DuckDuckGo) until a valid,
     * decodable raster image is retrieved.
     */
    suspend fun fetchBestFavicon(
        siteUrl: String,
        existingFaviconUrl: String? = null,
        refererUrl: String = siteUrl,
        bypassCache: Boolean = false
    ): Pair<String?, ByteArray>? = withContext(Dispatchers.IO) {
        val candidates = UrlUtils.faviconFallbackUrls(siteUrl, existingFaviconUrl)
        if (!bypassCache) {
            val cachedSiteBytes = faviconCache?.get(FaviconCache.siteKey(siteUrl))
            val validSiteBytes = cachedSiteBytes?.let { validateAndNormalizeImageBytes(it) }
            if (validSiteBytes != null && validSiteBytes.isNotEmpty()) {
                val url = UrlUtils.resolveIconUrl(siteUrl, existingFaviconUrl)
                    ?.takeUnless { it.startsWith("data:", true) }
                return@withContext url to validSiteBytes
            }
        }
        fetchFirstValidIcon(
            candidates = candidates,
            refererUrl = refererUrl,
            siteUrl = siteUrl,
            bypassCache = bypassCache
        )
    }

    private fun fetchFirstValidIcon(
        candidates: List<String>,
        refererUrl: String,
        siteUrl: String,
        bypassCache: Boolean
    ): Pair<String?, ByteArray>? {
        val cache = faviconCache
        for (candidate in candidates) {
            val isDataUri = candidate.startsWith("data:image/", ignoreCase = true)
            if (!bypassCache && !isDataUri && cache != null) {
                val cached = cache.get(FaviconCache.iconUrlKey(candidate))
                val validCached = cached?.let { validateAndNormalizeImageBytes(it) }
                if (validCached != null && validCached.isNotEmpty()) {
                    val storedUrl = UrlUtils.resolveIconUrl(refererUrl, candidate) ?: candidate
                    cache.put(FaviconCache.siteKey(siteUrl), validCached)
                    return storedUrl to validCached
                }
            }

            val rawBytes = if (isDataUri) {
                decodeDataImageUri(candidate)
            } else {
                downloadFavicon(candidate, refererUrl = refererUrl)
            }
            val validated = rawBytes?.let { validateAndNormalizeImageBytes(it) }
            if (validated != null && validated.isNotEmpty()) {
                val storedUrl = candidate
                    .takeUnless { it.startsWith("data:", true) }
                    ?.let { UrlUtils.resolveIconUrl(refererUrl, it) ?: it }
                cache?.put(FaviconCache.siteKey(siteUrl), validated)
                if (!isDataUri) {
                    cache?.put(FaviconCache.iconUrlKey(candidate), validated)
                }
                if (storedUrl != null && storedUrl != candidate) {
                    cache?.put(FaviconCache.iconUrlKey(storedUrl), validated)
                }
                return storedUrl to validated
            }
        }
        return null
    }

    private fun readBoundedText(source: okio.BufferedSource, maxBytes: Long): String {
        return try {
            source.request(maxBytes)
            val bufferSize = minOf(source.buffer.size, maxBytes)
            source.buffer.clone().readByteString(bufferSize).utf8()
        } catch (_: Exception) {
            ""
        }
    }

    internal fun parseTitle(html: String): String? {
        if (html.isBlank()) return null
        val match = titleRegex.find(html)?.groupValues?.get(1)
            ?: ogTitleRegex.find(html)?.groupValues?.get(1)
            ?: return null
        val collapsed = match.replace(Regex("""\s+"""), " ").trim()
        if (collapsed.isBlank()) return null
        return decodeHtmlEntities(collapsed).take(80)
    }

    internal fun parseIconLinks(html: String, baseUrl: String): List<String> {
        if (html.isBlank()) return emptyList()
        val ranked = mutableListOf<Triple<Int, Int, String>>() // (priority, -sizeScore, url)

        linkTagRegex.findAll(html).forEach { tagMatch ->
            val tag = tagMatch.value
            val rel = attrValue(relAttrRegex, tag)?.lowercase() ?: return@forEach
            val href = attrValue(hrefAttrRegex, tag)?.trim() ?: return@forEach
            val type = attrValue(typeAttrRegex, tag)?.lowercase().orEmpty()
            val sizes = attrValue(sizesAttrRegex, tag).orEmpty()

            if (type.contains("svg")) return@forEach

            val priority = when {
                rel.contains("apple-touch-icon") -> 0
                rel.contains("fluid-icon") -> 1
                rel.split(Regex("""\s+""")).contains("icon") -> 1
                rel.contains("shortcut icon") -> 2
                else -> return@forEach
            }

            val sizeScore = if (sizes.equals("any", ignoreCase = true)) 128 else parseMaxIconDimension(sizes)

            val resolved = UrlUtils.resolveIconUrl(baseUrl, href) ?: return@forEach
            if (resolved.startsWith("data:image/", ignoreCase = true)) {
                ranked.add(Triple(priority, -sizeScore, resolved))
                return@forEach
            }
            val lower = resolved.lowercase()
            if (lower.endsWith(".svg") || lower.contains(".svg?")) return@forEach

            val effectivePriority = if (lower.endsWith(".ico") && priority == 1 && sizeScore == 0) {
                3 // Prefer PNG/WebP icons over plain .ico when no size is specified
            } else {
                priority
            }
            ranked.add(Triple(effectivePriority, -sizeScore, resolved))
        }

        return ranked
            .sortedWith(compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second })
            .map { it.third }
            .distinct()
    }

    internal fun parseOgImageLinks(html: String, baseUrl: String): List<String> {
        if (html.isBlank()) return emptyList()
        val results = mutableListOf<String>()
        (ogImageRegex.findAll(html) + ogImageReversedRegex.findAll(html)).forEach { match ->
            val raw = match.groupValues.getOrNull(1)?.trim() ?: return@forEach
            val resolved = UrlUtils.resolveUrl(baseUrl, raw) ?: return@forEach
            if (!resolved.lowercase().contains(".svg")) {
                results.add(resolved)
            }
        }
        return results.distinct()
    }

    internal fun parseBaseHref(html: String, pageUrl: String): String? {
        val baseMatch = Regex("""<base\b[^>]*>""", RegexOption.IGNORE_CASE).find(html) ?: return null
        val href = attrValue(hrefAttrRegex, baseMatch.value)?.trim() ?: return null
        return UrlUtils.resolveUrl(pageUrl, href)
    }

    internal fun parseManifestUrl(html: String, baseUrl: String): String? {
        if (html.isBlank()) return null
        linkTagRegex.findAll(html).forEach { tagMatch ->
            val tag = tagMatch.value
            val rel = attrValue(relAttrRegex, tag)?.lowercase() ?: return@forEach
            if (!rel.split(Regex("""\s+""")).contains("manifest")) return@forEach
            val href = attrValue(hrefAttrRegex, tag)?.trim() ?: return@forEach
            return UrlUtils.resolveUrl(baseUrl, href)
        }
        return null
    }

    private fun fetchManifestIcons(manifestUrl: String, refererUrl: String): List<String> {
        return try {
            val request = Request.Builder()
                .url(upgradeToHttpsIfPossible(manifestUrl))
                .header("User-Agent", userAgent)
                .header("Referer", refererUrl)
                .header("Accept", "application/manifest+json,application/json,*/*")
                .get()
                .build()

            iconClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val text = response.body?.source()?.let { readBoundedText(it, 64L * 1024L) } ?: return emptyList()
                val root = JSONObject(text)
                val icons = root.optJSONArray("icons") ?: return emptyList()
                val ranked = mutableListOf<Pair<Int, String>>()
                for (i in 0 until icons.length()) {
                    val obj = icons.optJSONObject(i) ?: continue
                    val src = obj.optString("src").trim()
                    val type = obj.optString("type").lowercase()
                    if (src.isEmpty() || type.contains("svg") || src.lowercase().endsWith(".svg")) continue
                    val resolved = UrlUtils.resolveUrl(manifestUrl, src) ?: continue
                    val dim = parseMaxIconDimension(obj.optString("sizes"))
                    ranked.add(dim to resolved)
                }
                ranked.sortedByDescending { it.first }.map { it.second }.distinct()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun downloadFavicon(url: String, refererUrl: String): ByteArray? {
        val candidates = if (url.startsWith("http://", ignoreCase = true)) {
            listOf("https://${url.substring(7)}", url)
        } else {
            listOf(url)
        }
        for (attemptUrl in candidates) {
            val bytes = tryDownloadBytes(attemptUrl, refererUrl)
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        return null
    }

    private fun tryDownloadBytes(url: String, refererUrl: String): ByteArray? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Referer", refererUrl)
                .header("Accept", "image/png,image/webp,image/jpeg,image/x-icon,image/*;q=0.8,*/*;q=0.5")
                .get()
                .build()

            iconClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val contentType = response.body?.contentType()?.type.orEmpty().lowercase()
                val subtype = response.body?.contentType()?.subtype.orEmpty().lowercase()
                if (contentType == "text" || subtype.contains("svg") || subtype.contains("html") || subtype.contains("json")) {
                    return null
                }
                val bytes = response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(8 * 1024)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_FAVICON_BYTES) return null
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
                bytes?.takeIf { it.isNotEmpty() && ImageBytesUtils.looksLikeRasterImage(it) }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeDataImageUri(dataUri: String): ByteArray? {
        return try {
            val comma = dataUri.indexOf(',')
            if (comma < 0) return null
            val header = dataUri.substring(0, comma).lowercase()
            if (!header.contains(";base64") || header.contains("svg")) return null
            val payload = dataUri.substring(comma + 1)
            Base64.decode(payload, Base64.DEFAULT).takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Validates that [rawBytes] decodes into a real non-empty Bitmap (falling back to extracting
     * an embedded PNG frame from `.ico` containers). Large posters are downscaled cleanly so
     * Room rows stay fast and lightweight.
     */
    private fun validateAndNormalizeImageBytes(rawBytes: ByteArray): ByteArray? {
        val candidate = tryDecodeBounds(rawBytes)
            ?: ImageBytesUtils.extractLargestPngFromIco(rawBytes)?.let { extracted ->
                tryDecodeBounds(extracted)
            }
            ?: return null

        val (payload, width, height) = candidate
        if (width <= MAX_STORED_DIM && height <= MAX_STORED_DIM && payload.size <= 160 * 1024) {
            return payload
        }

        return try {
            var sampleSize = 1
            while (width / sampleSize > MAX_STORED_DIM || height / sampleSize > MAX_STORED_DIM) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bmp = BitmapFactory.decodeByteArray(payload, 0, payload.size, opts) ?: return payload
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
            bmp.recycle()
            out.toByteArray().takeIf { it.isNotEmpty() } ?: payload
        } catch (_: Throwable) {
            payload
        }
    }

    private fun tryDecodeBounds(bytes: ByteArray): Triple<ByteArray, Int, Int>? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth >= 2 && opts.outHeight >= 2) {
                Triple(bytes, opts.outWidth, opts.outHeight)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun attrValue(regex: Regex, tag: String): String? {
        val match = regex.find(tag) ?: return null
        return match.groups[1]?.value ?: match.groups[2]?.value ?: match.groups[3]?.value
    }

    private fun parseMaxIconDimension(sizes: String): Int {
        if (sizes.isBlank()) return 0
        var maxDim = 0
        Regex("""(\d+)x(\d+)""", RegexOption.IGNORE_CASE).findAll(sizes).forEach { m ->
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            maxDim = maxOf(maxDim, w, h)
        }
        return maxDim
    }

    private fun upgradeToHttpsIfPossible(url: String): String {
        return if (url.startsWith("http://", ignoreCase = true)) "https://${url.substring(7)}" else url
    }

    private fun decodeHtmlEntities(raw: String): String {
        return try {
            Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString().trim()
        } catch (_: Throwable) {
            raw
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .trim()
        }
    }

    companion object {
        private const val MAX_HTML_BYTES = 256L * 1024L
        private const val MAX_FAVICON_BYTES = 512 * 1024
        private const val MAX_STORED_DIM = 256
    }
}
