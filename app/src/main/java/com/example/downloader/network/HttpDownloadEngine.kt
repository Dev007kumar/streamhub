package com.example.downloader.network

import com.example.downloader.model.DownloadManagerError
import com.example.downloader.model.ProxyConfig
import com.example.downloader.model.RemoteFileMetadata
import com.example.downloader.storage.DownloadStorageManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * HTTP Download Engine built on top of SiteHub's OkHttpClient (inheriting DoH, HTTP/2, connection
 * pool) with support for custom headers, authentication cookies, custom User-Agent, HTTP/SOCKS
 * proxies, metadata probing (HEAD with Range 0-0 fallback), and structured error mapping.
 */
class HttpDownloadEngine(private val baseClient: OkHttpClient) {

    @Volatile
    private var cachedProxyKey: String = ""
    @Volatile
    private var cachedProxyClient: OkHttpClient? = null

    fun clientFor(proxyConfig: ProxyConfig): OkHttpClient {
        val builder = baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS) // Long downloads must never hit a fixed callTimeout
            .followRedirects(true)
            .followSslRedirects(true)

        if (!proxyConfig.isValid) {
            val key = "direct"
            if (cachedProxyKey == key) cachedProxyClient?.let { return it }
            return builder.build().also {
                cachedProxyKey = key
                cachedProxyClient = it
            }
        }

        val key = "${proxyConfig.isSocks}:${proxyConfig.host}:${proxyConfig.port}"
        if (cachedProxyKey == key) cachedProxyClient?.let { return it }

        val proxyType = if (proxyConfig.isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val proxy = Proxy(proxyType, InetSocketAddress(proxyConfig.host, proxyConfig.port))
        return builder.proxy(proxy).build().also {
            cachedProxyKey = key
            cachedProxyClient = it
        }
    }

    fun probe(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: String? = null,
        userAgent: String? = null,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): Result<RemoteFileMetadata> {
        val client = clientFor(proxyConfig)

        // Attempt 1: HEAD request (fast, zero payload)
        val headReq = buildRequest(url, headers, cookies, userAgent).head().build()
        val headAttempt = runCatching {
            client.newCall(headReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val length = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val acceptRanges = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                    val finalUrl = resp.request.url.toString()
                    val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()
                    val disp = resp.header("Content-Disposition")
                    val suggested = resolveFileName(finalUrl, disp, mime)
                    if (length > 0L || acceptRanges) {
                        return@use RemoteFileMetadata(
                            finalUrl = finalUrl,
                            contentLength = length,
                            supportsRanges = acceptRanges,
                            contentType = mime,
                            contentDisposition = disp,
                            eTag = resp.header("ETag"),
                            lastModified = resp.header("Last-Modified"),
                            suggestedFileName = suggested,
                            statusCode = resp.code
                        )
                    }
                } else if (resp.code == 401 || resp.code == 403 || resp.code == 404 || resp.code == 410) {
                    throw HttpProbeException(resp.code, resp.header("Retry-After"))
                }
                null
            }
        }

        headAttempt.getOrNull()?.let { return Result.success(it) }
        val headError = headAttempt.exceptionOrNull()
        if (headError is HttpProbeException) {
            return Result.failure(DownloadEngineException(mapHttpError(headError.code, headError.retryAfter)))
        }

        // Attempt 2: GET with Range: bytes=0-0 (determines true byte-range support & total size)
        val rangeReq = buildRequest(url, headers, cookies, userAgent)
            .header("Range", "bytes=0-0")
            .get()
            .build()

        return runCatching {
            client.newCall(rangeReq).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    throw DownloadEngineException(mapHttpError(resp.code, resp.header("Retry-After")))
                }
                val finalUrl = resp.request.url.toString()
                val isPartial = resp.code == 206
                val contentRangeTotal = parseTotalLengthFromContentRange(resp.header("Content-Range"))
                val contentLength = when {
                    contentRangeTotal > 0L -> contentRangeTotal
                    !isPartial -> resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    else -> -1L
                }
                val acceptRanges = isPartial ||
                    resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()
                val disp = resp.header("Content-Disposition")

                RemoteFileMetadata(
                    finalUrl = finalUrl,
                    contentLength = contentLength,
                    supportsRanges = acceptRanges && contentLength > 0L,
                    contentType = mime,
                    contentDisposition = disp,
                    eTag = resp.header("ETag"),
                    lastModified = resp.header("Last-Modified"),
                    suggestedFileName = resolveFileName(finalUrl, disp, mime),
                    statusCode = resp.code
                )
            }
        }.recoverCatching { throwable ->
            if (throwable is DownloadEngineException) throw throwable
            throw DownloadEngineException(mapThrowable(throwable))
        }
    }

    fun openCall(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: String? = null,
        userAgent: String? = null,
        rangeStart: Long? = null,
        rangeEnd: Long? = null,
        ifRange: String? = null,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): okhttp3.Call {
        val builder = buildRequest(url, headers, cookies, userAgent)
        if (rangeStart != null && rangeEnd != null) {
            builder.header("Range", "bytes=$rangeStart-$rangeEnd")
        } else if (rangeStart != null && rangeStart > 0L) {
            builder.header("Range", "bytes=$rangeStart-")
        }
        if (!ifRange.isNullOrBlank() && rangeStart != null) {
            builder.header("If-Range", ifRange)
        }
        // Disable transparent gzip so Content-Length matches exact disk byte offsets for ranged reads
        if (rangeStart != null) {
            builder.header("Accept-Encoding", "identity")
        }
        return clientFor(proxyConfig).newCall(builder.get().build())
    }

    fun fetchText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: String? = null,
        userAgent: String? = null,
        proxyConfig: ProxyConfig = ProxyConfig(),
        maxBytes: Long = 4L * 1024L * 1024L
    ): Result<String> = runCatching {
        val req = buildRequest(url, headers, cookies, userAgent).get().build()
        clientFor(proxyConfig).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw DownloadEngineException(mapHttpError(resp.code, resp.header("Retry-After")))
            }
            val body = resp.body ?: throw DownloadEngineException(
                DownloadManagerError.NetworkError("Empty server response")
            )
            val len = body.contentLength()
            if (len > maxBytes) {
                throw DownloadEngineException(
                    DownloadManagerError.InvalidPlaylist("Manifest exceeds maximum safe size")
                )
            }
            body.string()
        }
    }

    fun buildRequest(
        url: String,
        headers: Map<String, String>,
        cookies: String?,
        userAgent: String?
    ): Request.Builder {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                runCatching { builder.header(k.trim(), v.trim()) }
            }
        }
        if (!cookies.isNullOrBlank() && headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            builder.header("Cookie", cookies.trim())
        }
        val effectiveUa = userAgent?.takeIf { it.isNotBlank() }
            ?: headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: DEFAULT_USER_AGENT
        builder.header("User-Agent", effectiveUa)
        return builder
    }

    private class HttpProbeException(val code: Int, val retryAfter: String?) : IOException("HTTP $code")

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36 SiteHub/1.0"

        fun parseTotalLengthFromContentRange(header: String?): Long {
            if (header.isNullOrBlank()) return -1L
            val slashIdx = header.lastIndexOf('/')
            if (slashIdx < 0 || slashIdx + 1 >= header.length) return -1L
            val totalPart = header.substring(slashIdx + 1).trim()
            return if (totalPart == "*") -1L else totalPart.toLongOrNull() ?: -1L
        }

        fun resolveFileName(url: String, contentDisposition: String?, mimeType: String?): String {
            parseContentDispositionFilename(contentDisposition)?.let { parsed ->
                return DownloadStorageManager.ensureExtension(parsed, mimeType)
            }
            val fromPath = runCatching {
                val uri = URI(url)
                val last = uri.path.orEmpty().substringAfterLast('/')
                URLDecoder.decode(last, "UTF-8")
            }.getOrNull().orEmpty()
            val candidate = fromPath.ifBlank { "download_${System.currentTimeMillis()}" }
            return DownloadStorageManager.ensureExtension(candidate, mimeType)
        }

        fun parseContentDispositionFilename(header: String?): String? {
            if (header.isNullOrBlank()) return null
            // RFC 5987 filename*=UTF-8''...
            val utf8Match = Regex("""filename\*\s*=\s*(?:UTF-8|utf-8)''([^;\r\n]+)""").find(header)
            if (utf8Match != null) {
                val decoded = runCatching { URLDecoder.decode(utf8Match.groupValues[1].trim(), "UTF-8") }.getOrNull()
                if (!decoded.isNullOrBlank()) return decoded
            }
            val plainMatch = Regex("""filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\r\n]+)""").find(header)
            val value = plainMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: plainMatch?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
            return value?.trim()?.trim('"')
        }

        fun parseHeadersJson(json: String): Map<String, String> {
            if (json.isBlank() || json == "{}") return emptyMap()
            return runCatching {
                val obj = JSONObject(json)
                val out = linkedMapOf<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank()) out[k] = v
                }
                out
            }.getOrDefault(emptyMap())
        }

        fun encodeHeadersJson(headers: Map<String, String>): String {
            if (headers.isEmpty()) return "{}"
            val obj = JSONObject()
            headers.forEach { (k, v) -> if (k.isNotBlank()) obj.put(k.trim(), v.trim()) }
            return obj.toString()
        }

        fun mapHttpError(code: Int, retryAfterHeader: String? = null): DownloadManagerError.HttpError {
            val retryAfterSec = retryAfterHeader?.trim()?.toLongOrNull()?.coerceIn(1L, 120L) ?: 0L
            val msg = when (code) {
                401 -> "Authentication required (HTTP 401)"
                403 -> "Access forbidden (HTTP 403) — check cookies or authorization"
                404 -> "File not found (HTTP 404)"
                410 -> "Download link expired (HTTP 410)"
                416 -> "Byte range invalid (HTTP 416) — server file may have changed"
                429 -> if (retryAfterSec > 0L) "Rate limited (HTTP 429) — retrying in ${retryAfterSec}s" else "Rate limited by server (HTTP 429)"
                in 500..599 -> "Server error (HTTP $code)"
                else -> "Unexpected HTTP response ($code)"
            }
            return DownloadManagerError.HttpError(code = code, userMessage = msg, retryAfterSec = retryAfterSec)
        }

        fun mapThrowable(t: Throwable): DownloadManagerError = when (t) {
            is DownloadEngineException -> t.error
            is UnknownHostException -> DownloadManagerError.NetworkError("Cannot resolve host — check DNS or internet")
            is SocketTimeoutException -> DownloadManagerError.NetworkError("Connection timed out")
            is ConnectException -> DownloadManagerError.NetworkError("Failed to connect to server")
            is SSLException -> DownloadManagerError.NetworkError("Secure TLS connection failed")
            is IOException -> DownloadManagerError.NetworkError(t.message ?: "Network I/O error")
            else -> DownloadManagerError.Unknown(t.message ?: "Unexpected download error")
        }

        fun isRemoteIdentityChanged(
            savedETag: String?,
            savedLastModified: String?,
            currentETag: String?,
            currentLastModified: String?
        ): Boolean {
            if (!savedETag.isNullOrBlank() && !currentETag.isNullOrBlank()) {
                return savedETag.trim() != currentETag.trim()
            }
            if (!savedLastModified.isNullOrBlank() && !currentLastModified.isNullOrBlank()) {
                return savedLastModified.trim() != currentLastModified.trim()
            }
            return false
        }

        fun isRetryable(error: DownloadManagerError): Boolean = when (error) {
            is DownloadManagerError.HttpError -> error.code == 429 || error.code == 500 ||
                error.code == 502 || error.code == 503 || error.code == 504
            is DownloadManagerError.NetworkError -> true
            else -> false
        }
    }
}

class DownloadEngineException(val error: DownloadManagerError) : IOException(error.userMessage)
