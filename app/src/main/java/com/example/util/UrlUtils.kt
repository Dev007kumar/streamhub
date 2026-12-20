package com.example.util

import java.net.URI
import java.net.URL

object UrlUtils {

    private val URL_IN_TEXT_REGEX = Regex(
        """(https?://[^\s<>"')\]}]+)""",
        RegexOption.IGNORE_CASE
    )

    private val DOMAIN_IN_TEXT_REGEX = Regex(
        """\b((?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}(?::\d{1,5})?(?:/[^\s<>"')\]}]*)?)\b""",
        RegexOption.IGNORE_CASE
    )

    private val HOST_VALIDATION_REGEX = Regex(
        """^(?:localhost|(?:\d{1,3}\.){3}\d{1,3}|\[[0-9a-fA-F:]+\]|(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,})$"""
    )

    sealed interface NormalizationResult {
        data class Success(val url: String) : NormalizationResult
        data class Error(val message: String) : NormalizationResult
    }

    /**
     * Normalizes user-entered URLs: trims spaces, strips control whitespace, prepends https://
     * when no scheme is present, rejects non-HTTP(S) schemes, and validates host syntax.
     */
    fun normalize(rawInput: String): NormalizationResult {
        val cleaned = rawInput
            .trim()
            .replace("\n", "")
            .replace("\r", "")
            .replace("\t", "")

        if (cleaned.isBlank()) {
            return NormalizationResult.Error("Please enter a website URL.")
        }

        if (cleaned.any { it.isWhitespace() }) {
            return NormalizationResult.Error("URL cannot contain spaces.")
        }

        val schemeMatch = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*):""").find(cleaned)
        val withScheme = when {
            cleaned.startsWith("//") -> "https:$cleaned"
            schemeMatch != null -> {
                val scheme = schemeMatch.groupValues[1].lowercase()
                if (scheme != "http" && scheme != "https") {
                    return NormalizationResult.Error("Only http:// and https:// links are supported.")
                }
                val afterScheme = cleaned.substring(schemeMatch.value.length)
                if (!afterScheme.startsWith("//")) {
                    return NormalizationResult.Error("Enter a valid URL starting with https:// or http://.")
                }
                cleaned
            }
            else -> "https://$cleaned"
        }

        return try {
            val uri = URI(withScheme).normalize()
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                return NormalizationResult.Error("Only http:// and https:// links are supported.")
            }

            val host = uri.host?.lowercase()
            if (host.isNullOrBlank() || !HOST_VALIDATION_REGEX.matches(host)) {
                return NormalizationResult.Error("Enter a valid domain name (for example, example.com).")
            }

            if (isValidIpv4Format(host) && !isValidIpv4Range(host)) {
                return NormalizationResult.Error("Enter a valid IPv4 address.")
            }

            val port = uri.port
            if (port != -1 && port !in 1..65535) {
                return NormalizationResult.Error("Port number must be between 1 and 65535.")
            }

            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
            val portPart = if (port != -1 &&
                !((scheme == "https" && port == 443) || (scheme == "http" && port == 80))
            ) {
                ":$port"
            } else {
                ""
            }

            val normalized = "$scheme://$host$portPart$path$query$fragment"
            NormalizationResult.Success(normalized)
        } catch (_: Exception) {
            NormalizationResult.Error("That doesn't look like a valid website URL.")
        }
    }

    /**
     * Extracts the first likely URL from text shared via ACTION_SEND.
     */
    fun extractFirstUrl(sharedText: String?): String? {
        if (sharedText.isNullOrBlank()) return null
        val trimmed = sharedText.trim()

        URL_IN_TEXT_REGEX.find(trimmed)?.value?.let { candidate ->
            val sanitized = candidate.trimEnd('.', ',', ';', '!', '?')
            if (normalize(sanitized) is NormalizationResult.Success) {
                return (normalize(sanitized) as NormalizationResult.Success).url
            }
        }

        DOMAIN_IN_TEXT_REGEX.find(trimmed)?.value?.let { candidate ->
            val sanitized = candidate.trimEnd('.', ',', ';', '!', '?')
            val res = normalize(sanitized)
            if (res is NormalizationResult.Success) {
                return res.url
            }
        }

        val direct = normalize(trimmed)
        return (direct as? NormalizationResult.Success)?.url
    }

    fun originOf(url: String): String? {
        return try {
            val uri = URI(url)
            val scheme = uri.scheme ?: return null
            val host = uri.host ?: return null
            val port = uri.port
            val portPart = if (port != -1 &&
                !((scheme.equals("https", true) && port == 443) ||
                    (scheme.equals("http", true) && port == 80))
            ) {
                ":$port"
            } else {
                ""
            }
            "$scheme://$host$portPart"
        } catch (_: Exception) {
            null
        }
    }

    fun resolveUrl(baseUrl: String, candidate: String): String? {
        val cleaned = unescapeHtmlEntities(candidate)
            .trim()
            .replace('\\', '/')
            .substringBefore('#')
        if (cleaned.isEmpty() ||
            cleaned.startsWith("data:", ignoreCase = true) ||
            cleaned.startsWith("javascript:", ignoreCase = true) ||
            cleaned.startsWith("mailto:", ignoreCase = true)
        ) {
            return null
        }

        val normalizedCandidate = when {
            cleaned.startsWith("//") -> {
                val baseScheme = runCatching { URI(baseUrl).scheme?.lowercase() }.getOrNull()
                val scheme = if (baseScheme == "http" || baseScheme == "https") baseScheme else "https"
                "$scheme:$cleaned"
            }
            else -> cleaned
        }.replace(" ", "%20")

        return try {
            val resolved = URL(URL(baseUrl), normalizedCandidate).toString()
            if (resolved.startsWith("http://", true) || resolved.startsWith("https://", true)) {
                resolved
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves an icon URL against [baseUrl], preserving `data:image/...` URIs (non-SVG)
     * and normalizing relative, protocol-relative, and HTML-escaped HTTP(S) URLs.
     */
    fun resolveIconUrl(baseUrl: String, candidate: String?): String? {
        if (candidate.isNullOrBlank()) return null
        val cleaned = unescapeHtmlEntities(candidate).trim()
        if (cleaned.startsWith("data:image/", ignoreCase = true)) {
            return cleaned.takeUnless { it.contains("svg", ignoreCase = true) }
        }
        return resolveUrl(baseUrl, cleaned)
    }

    fun upgradeToHttps(url: String): String {
        return if (url.startsWith("http://", ignoreCase = true)) "https://${url.substring(7)}" else url
    }

    /**
     * Builds an ordered, deduplicated fallback list of candidate icon URLs for [siteUrl].
     */
    fun faviconFallbackUrls(siteUrl: String, faviconUrl: String? = null): List<String> {
        val origin = originOf(siteUrl)
        val host = runCatching { URI(siteUrl).host?.lowercase()?.takeIf { it.isNotBlank() } }.getOrNull()
        val resolvedPrimary = resolveIconUrl(siteUrl, faviconUrl)

        return buildList {
            if (resolvedPrimary != null) {
                if (resolvedPrimary.startsWith("http://", ignoreCase = true)) {
                    add(upgradeToHttps(resolvedPrimary))
                }
                add(resolvedPrimary)
            }
            if (origin != null) {
                val secureOrigin = upgradeToHttps(origin)
                add("$secureOrigin/apple-touch-icon.png")
                add("$secureOrigin/favicon.ico")
            }
            if (host != null) {
                add("https://www.google.com/s2/favicons?domain=$host&sz=128")
                add("https://icons.duckduckgo.com/ip3/$host.ico")
            }
        }.distinct()
    }

    fun unescapeHtmlEntities(raw: String): String {
        return raw
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&#38;", "&")
            .replace("&#x26;", "&", ignoreCase = true)
            .replace("&#x2F;", "/", ignoreCase = true)
            .replace("&#47;", "/")
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'")
            .replace("&#x27;", "'", ignoreCase = true)
    }

    fun displayHost(url: String): String {
        return try {
            val host = URI(url).host.orEmpty()
            host.removePrefix("www.").ifBlank { url }
        } catch (_: Exception) {
            url
        }
    }

    fun fallbackName(url: String): String {
        val host = displayHost(url)
        val mainPart = host.substringBefore('.').ifBlank { host }
        return mainPart.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    fun canonicalKey(url: String): String {
        return try {
            val uri = URI(url).normalize()
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.lowercase()?.removePrefix("www.").orEmpty()
            val path = uri.rawPath.orEmpty().trimEnd('/').ifEmpty { "" }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            "$scheme://$host$path$query"
        } catch (_: Exception) {
            url.lowercase().trimEnd('/')
        }
    }

    private fun isValidIpv4Format(host: String): Boolean =
        Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""").matches(host)

    private fun isValidIpv4Range(host: String): Boolean =
        host.split('.').all { octet -> octet.toIntOrNull() in 0..255 }
}
