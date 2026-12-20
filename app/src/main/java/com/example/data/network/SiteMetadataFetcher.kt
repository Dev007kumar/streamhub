package com.example.data.network

import android.text.Html
import com.example.util.UrlUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

data class FetchedSiteMetadata(
    val finalUrl: String,
    val title: String,
    val faviconUrl: String?,
    val faviconBytes: ByteArray?
)

class SiteMetadataFetcher(
    private val okHttpClient: OkHttpClient
) {

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    private val titleRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ogTitleRegex = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val linkTagRegex = Regex("""<link\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val relAttrRegex = Regex("""\brel\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val hrefAttrRegex = Regex("""\bhref\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    /**
     * Verifies that [normalizedUrl] loads over HTTP(S), extracts the page title and best favicon
     * candidate (`<link rel="icon">`, `<link rel="apple-touch-icon">`, or `/favicon.ico`),
     * and downloads the favicon bytes (capped to 256 KB).
     */
    suspend fun verifyAndFetch(normalizedUrl: String): Result<FetchedSiteMetadata> =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(normalizedUrl)
                    .header("User-Agent", userAgent)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .get()
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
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

                    val iconCandidates = buildList {
                        addAll(parseIconLinks(html, finalUrl))
                        UrlUtils.originOf(finalUrl)?.let { origin ->
                            add("$origin/favicon.ico")
                        }
                    }.distinct()

                    var resolvedFaviconUrl: String? = null
                    var resolvedFaviconBytes: ByteArray? = null

                    for (candidate in iconCandidates.take(5)) {
                        val bytes = downloadFavicon(candidate)
                        if (bytes != null && bytes.isNotEmpty()) {
                            resolvedFaviconUrl = candidate
                            resolvedFaviconBytes = bytes
                            break
                        }
                    }

                    Result.success(
                        FetchedSiteMetadata(
                            finalUrl = finalUrl,
                            title = title,
                            faviconUrl = resolvedFaviconUrl ?: iconCandidates.firstOrNull(),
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
        val ranked = mutableListOf<Pair<Int, String>>()

        linkTagRegex.findAll(html).forEach { tagMatch ->
            val tag = tagMatch.value
            val rel = relAttrRegex.find(tag)?.groupValues?.get(1)?.lowercase() ?: return@forEach
            val href = hrefAttrRegex.find(tag)?.groupValues?.get(1)?.trim() ?: return@forEach

            val priority = when {
                rel.contains("apple-touch-icon") -> 1
                rel.contains("shortcut icon") -> 2
                rel.split(Regex("""\s+""")).contains("icon") -> 0
                else -> return@forEach
            }

            // Skip vector SVGs as BitmapFactory cannot decode them directly
            val resolved = UrlUtils.resolveUrl(baseUrl, href) ?: return@forEach
            val lower = resolved.lowercase()
            if (lower.endsWith(".svg") || lower.contains(".svg?")) return@forEach
            ranked.add(priority to resolved)
        }

        return ranked.sortedBy { it.first }.map { it.second }.distinct()
    }

    private fun downloadFavicon(url: String): ByteArray? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "image/png,image/webp,image/x-icon,image/*;q=0.8,*/*;q=0.5")
                .get()
                .build()

            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val contentType = response.body?.contentType()?.type.orEmpty().lowercase()
                val subtype = response.body?.contentType()?.subtype.orEmpty().lowercase()
                if (contentType == "text" || subtype.contains("svg") || subtype.contains("html")) {
                    return null
                }
                val bytes = response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(8 * 1024)
                    val out = java.io.ByteArrayOutputStream()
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
                bytes?.takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            null
        }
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
        private const val MAX_HTML_BYTES = 128L * 1024L
        private const val MAX_FAVICON_BYTES = 256 * 1024
    }
}
