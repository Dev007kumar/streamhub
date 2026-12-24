package com.example.data.network

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * High-reliability multi-provider encrypted DNS-over-HTTPS (DoH) resolver supporting
 * Cloudflare, AdGuard, Google, Quad9, Custom HTTPS DoH endpoints, and System DNS.
 *
 * Uses RFC 8484 binary DNS wireformat (`application/dns-message`) as primary with
 * RFC 8484 JSON (`application/dns-json`) fallback where supported. Properly validates
 * HTTPS certificates, Content-Type headers, DNS transaction IDs, response flags,
 * A/AAAA/CNAME records, TTL caching, IPv4-first ordering, and explicit fail-safe state.
 */
class CloudflareDohResolver(
    @Volatile var enabled: Boolean = true,
    @Volatile var provider: DohProvider = DohProvider.CLOUDFLARE,
    private val systemDns: Dns = Dns.SYSTEM,
    private val customClientOverride: OkHttpClient? = null
) : Dns {

    enum class ConnectionState(val label: String) {
        CONNECTED("Connected"),
        RECONNECTING("Reconnecting"),
        FAILED("Failed"),
        DISABLED("System DNS")
    }

    data class DnsStats(
        val cacheHits: Long = 0L,
        val cacheMisses: Long = 0L,
        val fallbacks: Long = 0L,
        val failedQueries: Long = 0L,
        val blockedDomains: Long = 0L,
        val lastLatencyMs: Long = 0L,
        val lastSuccessMs: Long = 0L,
        val cacheSize: Int = 0,
        val activeProvider: DohProvider = DohProvider.CLOUDFLARE,
        val connectionState: ConnectionState = ConnectionState.CONNECTED,
        val usingFallbackResolver: Boolean = false,
        val protocolLabel: String = "DoH (RFC 8484)",
        val lastError: String? = null,
        val lastBlockedReason: String? = null
    ) {
        val hitRatePercent: Int
            get() {
                val total = cacheHits + cacheMisses
                return if (total <= 0L) 0 else ((cacheHits * 100L) / total).toInt()
            }
    }

    data class DiagnosticResult(
        val provider: DohProvider,
        val success: Boolean,
        val latencyMs: Long,
        val resolvedSampleIp: String?,
        val message: String,
        val protocolUsed: String = "DoH"
    )

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val providerFailureCount = ConcurrentHashMap<DohProvider, AtomicInteger>()
    private val providerBackoffUntil = ConcurrentHashMap<DohProvider, Long>()

    private val cacheHits = AtomicLong(0L)
    private val cacheMisses = AtomicLong(0L)
    private val fallbacks = AtomicLong(0L)
    private val failedQueries = AtomicLong(0L)
    private val blockedDomains = AtomicLong(0L)
    private val lastLatencyMs = AtomicLong(0L)
    private val lastSuccessMs = AtomicLong(0L)
    private val consecutiveTotalFailures = AtomicInteger(0)

    @Volatile
    private var connectionState: ConnectionState = if (enabled && provider.isEncryptedDoh) {
        ConnectionState.CONNECTED
    } else {
        ConnectionState.DISABLED
    }

    @Volatile
    private var usingFallbackResolver: Boolean = false

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastBlockedReason: String? = null

    @Volatile
    var customDohUrl: String? = null

    @Volatile
    var allowSafeFallbackToSystem: Boolean = true

    @Volatile
    var onFailSafeTriggered: ((reason: String) -> Unit)? = null

    private val _statsFlow = MutableStateFlow(
        DnsStats(
            activeProvider = provider,
            connectionState = connectionState,
            protocolLabel = protocolLabelFor(if (enabled) provider else DohProvider.SYSTEM)
        )
    )
    val statsFlow: StateFlow<DnsStats> = _statsFlow.asStateFlow()

    // Dedicated bootstrap client avoids recursive DNS lookup when SiteHub's main OkHttpClient uses us.
    private val dohClient: OkHttpClient by lazy {
        customClientOverride ?: run {
            val bootstrapDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val matched = DohProvider.entries.firstOrNull {
                        it.dohHost.isNotEmpty() && it.dohHost.equals(hostname, ignoreCase = true)
                    }
                    if (matched != null && matched.bootstrapIps.isNotEmpty()) {
                        val resolved = matched.bootstrapIps.mapNotNull { ip ->
                            runCatching { InetAddress.getByName(ip) }.getOrNull()
                        }
                        if (resolved.isNotEmpty()) {
                            return sortIpv4First(resolved)
                        }
                    }
                    return sortIpv4First(systemDns.lookup(hostname))
                }
            }
            OkHttpClient.Builder()
                .dns(bootstrapDns)
                .callTimeout(3500, TimeUnit.MILLISECONDS)
                .connectTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(3000, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }

    fun selectProvider(newProvider: DohProvider, customUrl: String? = null) {
        if (customUrl != null) {
            this.customDohUrl = DohProvider.validateCustomDohUrl(customUrl)
        }
        val changed = provider != newProvider
        provider = newProvider
        enabled = newProvider.isEncryptedDoh
        if (changed) {
            cache.clear()
            providerBackoffUntil.clear()
            providerFailureCount.clear()
            consecutiveTotalFailures.set(0)
        }
        usingFallbackResolver = false
        lastError = null
        connectionState = if (!newProvider.isEncryptedDoh) {
            ConnectionState.DISABLED
        } else if (newProvider == DohProvider.CUSTOM && DohProvider.validateCustomDohUrl(this.customDohUrl) == null) {
            lastError = "Invalid custom HTTPS DoH URL"
            ConnectionState.FAILED
        } else {
            ConnectionState.CONNECTED
        }
        publishStats()
    }

    fun recordBlockedDomain(reason: String) {
        blockedDomains.incrementAndGet()
        lastBlockedReason = reason
        publishStats()
    }

    fun onNetworkChanged(isOnline: Boolean) {
        cache.clear()
        providerBackoffUntil.clear()
        providerFailureCount.clear()
        consecutiveTotalFailures.set(0)
        if (!isOnline) {
            if (enabled && provider.isEncryptedDoh) {
                connectionState = ConnectionState.RECONNECTING
                lastError = "Device offline"
            }
        } else if (enabled && provider.isEncryptedDoh) {
            connectionState = ConnectionState.RECONNECTING
            lastError = null
        }
        publishStats()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim().lowercase().trimEnd('.')
        if (host.isEmpty()) throw UnknownHostException("Empty hostname")

        val active = if (enabled) provider else DohProvider.SYSTEM
        if (!active.isEncryptedDoh || shouldBypassDoh(host)) {
            return sortIpv4First(systemDns.lookup(hostname))
        }

        val now = System.currentTimeMillis()
        cache[host]?.let { entry ->
            if (entry.expiresAtMs > now && entry.addresses.isNotEmpty()) {
                cacheHits.incrementAndGet()
                publishStats()
                return entry.addresses
            }
            cache.remove(host)
        }

        cacheMisses.incrementAndGet()
        val attemptList = DohProvider.attemptOrder(active)
        var lastFailureMessage: String? = null

        for (candidate in attemptList) {
            val backoffUntil = providerBackoffUntil[candidate] ?: 0L
            if (now < backoffUntil) continue

            val startNs = System.nanoTime()
            val resolved = queryProvider(candidate, host, depth = 0)
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

            if (resolved != null && resolved.first.isNotEmpty()) {
                val ordered = sortIpv4First(resolved.first)
                providerBackoffUntil.remove(candidate)
                providerFailureCount.remove(candidate)
                consecutiveTotalFailures.set(0)
                lastLatencyMs.set(elapsedMs)
                lastSuccessMs.set(System.currentTimeMillis())
                usingFallbackResolver = candidate != active
                connectionState = if (candidate == active) ConnectionState.CONNECTED else ConnectionState.RECONNECTING
                lastError = if (candidate == active) null else "${active.displayName} unavailable; using ${candidate.displayName}"
                val ttlMs = resolved.second.coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS) * 1000L
                cache[host] = CacheEntry(ordered, now + ttlMs)
                publishStats()
                return ordered
            } else {
                lastFailureMessage = "${candidate.displayName} DoH query failed"
            }
        }

        // All encrypted DoH attempts failed
        failedQueries.incrementAndGet()
        val streak = consecutiveTotalFailures.incrementAndGet()
        lastError = lastFailureMessage ?: "Custom DNS unreachable"
        safeLog("DoH lookup failed (provider=${active.id}, streak=$streak)")

        if (streak >= FAIL_SAFE_THRESHOLD) {
            connectionState = ConnectionState.FAILED
            onFailSafeTriggered?.invoke(lastError ?: "Custom DNS unreachable")
        } else {
            connectionState = ConnectionState.RECONNECTING
        }

        if (allowSafeFallbackToSystem) {
            fallbacks.incrementAndGet()
            usingFallbackResolver = true
            publishStats()
            return sortIpv4First(systemDns.lookup(hostname))
        }

        publishStats()
        throw UnknownHostException("DoH resolver unavailable for host")
    }

    fun clearCache() {
        cache.clear()
        providerBackoffUntil.clear()
        providerFailureCount.clear()
        consecutiveTotalFailures.set(0)
        if (enabled && provider.isEncryptedDoh && connectionState == ConnectionState.FAILED) {
            connectionState = ConnectionState.RECONNECTING
            lastError = null
        }
        publishStats()
    }

    fun resetTelemetry() {
        cacheHits.set(0L)
        cacheMisses.set(0L)
        fallbacks.set(0L)
        failedQueries.set(0L)
        blockedDomains.set(0L)
        lastLatencyMs.set(0L)
        lastBlockedReason = null
        publishStats()
    }

    suspend fun runSelfTest(testHost: String = "example.com"): DiagnosticResult =
        withContext(Dispatchers.IO) {
            val active = if (enabled) provider else DohProvider.SYSTEM
            val startNs = System.nanoTime()
            if (!active.isEncryptedDoh) {
                return@withContext runCatching {
                    val addrs = sortIpv4First(systemDns.lookup(testHost))
                    val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    lastLatencyMs.set(ms)
                    lastSuccessMs.set(System.currentTimeMillis())
                    connectionState = ConnectionState.DISABLED
                    usingFallbackResolver = false
                    lastError = null
                    publishStats()
                    DiagnosticResult(
                        provider = active,
                        success = addrs.isNotEmpty(),
                        latencyMs = ms,
                        resolvedSampleIp = addrs.firstOrNull()?.hostAddress,
                        message = "System DNS OK ($ms ms)",
                        protocolUsed = "System UDP/TCP"
                    )
                }.getOrElse {
                    failedQueries.incrementAndGet()
                    lastError = "System DNS lookup failed"
                    publishStats()
                    DiagnosticResult(
                        provider = active,
                        success = false,
                        latencyMs = 0L,
                        resolvedSampleIp = null,
                        message = "System DNS lookup failed",
                        protocolUsed = "System UDP/TCP"
                    )
                }
            }

            if (active == DohProvider.CUSTOM && DohProvider.validateCustomDohUrl(customDohUrl) == null) {
                connectionState = ConnectionState.FAILED
                lastError = "Custom DoH URL must start with https://"
                publishStats()
                return@withContext DiagnosticResult(
                    provider = active,
                    success = false,
                    latencyMs = 0L,
                    resolvedSampleIp = null,
                    message = "Invalid custom DoH URL (HTTPS required)",
                    protocolUsed = "DoH (RFC 8484)"
                )
            }

            providerBackoffUntil.remove(active)
            providerFailureCount.remove(active)
            val result = queryProvider(active, testHost, depth = 0)
            val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            if (result != null && result.first.isNotEmpty()) {
                val ordered = sortIpv4First(result.first)
                consecutiveTotalFailures.set(0)
                lastLatencyMs.set(ms)
                lastSuccessMs.set(System.currentTimeMillis())
                connectionState = ConnectionState.CONNECTED
                usingFallbackResolver = false
                lastError = null
                publishStats()
                DiagnosticResult(
                    provider = active,
                    success = true,
                    latencyMs = ms,
                    resolvedSampleIp = ordered.firstOrNull()?.hostAddress,
                    message = "${active.displayName} DoH OK ($ms ms)",
                    protocolUsed = "DoH (RFC 8484)"
                )
            } else {
                failedQueries.incrementAndGet()
                connectionState = ConnectionState.FAILED
                lastError = "${active.displayName} DoH unreachable"
                publishStats()
                DiagnosticResult(
                    provider = active,
                    success = false,
                    latencyMs = ms,
                    resolvedSampleIp = null,
                    message = "${active.displayName} DoH unreachable — safe fallback active",
                    protocolUsed = "DoH (RFC 8484)"
                )
            }
        }

    private fun publishStats() {
        val active = if (enabled) provider else DohProvider.SYSTEM
        _statsFlow.value = DnsStats(
            cacheHits = cacheHits.get(),
            cacheMisses = cacheMisses.get(),
            fallbacks = fallbacks.get(),
            failedQueries = failedQueries.get(),
            blockedDomains = blockedDomains.get(),
            lastLatencyMs = lastLatencyMs.get(),
            lastSuccessMs = lastSuccessMs.get(),
            cacheSize = cache.size,
            activeProvider = active,
            connectionState = connectionState,
            usingFallbackResolver = usingFallbackResolver,
            protocolLabel = protocolLabelFor(active),
            lastError = lastError,
            lastBlockedReason = lastBlockedReason
        )
    }

    private fun queryProvider(
        targetProvider: DohProvider,
        host: String,
        depth: Int
    ): Pair<List<InetAddress>, Long>? {
        if (depth > MAX_CNAME_DEPTH) return null

        val aWire = executeDohWireQuery(targetProvider, host, DohWireCodec.TYPE_A)
        if (aWire != null) {
            if (aWire.addresses.isNotEmpty()) {
                return aWire.addresses to aWire.minTtlSeconds
            }
            if (aWire.cnames.isNotEmpty()) {
                val target = aWire.cnames.first()
                queryProvider(targetProvider, target, depth + 1)?.let { resolved ->
                    return resolved.first to minOf(aWire.minTtlSeconds, resolved.second)
                }
            }
            // No IPv4 A record -> check IPv6 AAAA record
            val aaaaWire = executeDohWireQuery(targetProvider, host, DohWireCodec.TYPE_AAAA)
            if (aaaaWire != null && aaaaWire.addresses.isNotEmpty()) {
                return aaaaWire.addresses to minOf(aWire.minTtlSeconds, aaaaWire.minTtlSeconds)
            }
            // Valid NXDOMAIN / empty answer — don't hammer fallback provider unnecessarily
            if (aWire.rcode == 0 || aWire.rcode == 3) {
                return emptyList<InetAddress>() to aWire.minTtlSeconds
            }
        }

        // Secondary fallback: RFC 8484 JSON for providers exposing it
        if (targetProvider.jsonPath != null) {
            val aJson = executeDohJsonQuery(targetProvider, host, "A")
            if (aJson != null) {
                if (aJson.first.isNotEmpty()) return aJson
                val aaaaJson = executeDohJsonQuery(targetProvider, host, "AAAA")
                if (aaaaJson != null) return aaaaJson
            }
        }

        return null
    }

    private fun executeDohWireQuery(
        targetProvider: DohProvider,
        host: String,
        recordType: Int
    ): DohWireCodec.DecodedResponse? {
        val url = targetProvider.wireUrl(customDohUrl)
        if (!url.startsWith("https://", ignoreCase = true)) {
            markProviderFailure(targetProvider)
            return null
        }

        val packet = runCatching {
            DohWireCodec.encodeQuery(hostname = host, recordType = recordType, transactionId = 0)
        }.getOrNull() ?: return null

        val request = Request.Builder()
            .url(url)
            .header("Accept", DNS_MESSAGE_MIME)
            .post(packet.toRequestBody(DNS_MESSAGE_MIME.toMediaType()))
            .build()

        return try {
            dohClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    safeLog("DoH wire HTTP ${response.code} from ${targetProvider.id}")
                    markProviderFailure(targetProvider)
                    return@use null
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.isNotEmpty() && !contentType.contains("dns-message")) {
                    safeLog("DoH wire unexpected Content-Type from ${targetProvider.id}")
                    markProviderFailure(targetProvider)
                    return@use null
                }
                val bytes = response.body?.bytes() ?: run {
                    markProviderFailure(targetProvider)
                    return@use null
                }
                val decoded = DohWireCodec.decodeResponse(bytes, expectedTransactionId = 0)
                if (decoded == null) {
                    safeLog("DoH wire invalid packet from ${targetProvider.id}")
                    markProviderFailure(targetProvider)
                    return@use null
                }
                decoded
            }
        } catch (e: Exception) {
            safeLog("DoH wire error from ${targetProvider.id}: ${e.javaClass.simpleName}")
            markProviderFailure(targetProvider)
            null
        }
    }

    private fun executeDohJsonQuery(
        targetProvider: DohProvider,
        host: String,
        recordType: String
    ): Pair<List<InetAddress>, Long>? {
        val url = targetProvider.jsonQueryUrl(host, recordType) ?: return null
        val request = Request.Builder()
            .url(url)
            .header("Accept", DNS_JSON_MIME)
            .get()
            .build()

        return try {
            dohClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    markProviderFailure(targetProvider)
                    return@use null
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.isNotEmpty() &&
                    !contentType.contains("dns-json") &&
                    !contentType.contains("application/json")
                ) {
                    markProviderFailure(targetProvider)
                    return@use null
                }
                val body = response.body?.string() ?: return@use null
                val (ipStrings, ttl) = parseDnsJsonResponse(body)
                val addresses = ipStrings.mapNotNull { ip ->
                    runCatching { InetAddress.getByName(ip) }.getOrNull()
                }
                addresses to ttl
            }
        } catch (e: Exception) {
            safeLog("DoH JSON error from ${targetProvider.id}: ${e.javaClass.simpleName}")
            markProviderFailure(targetProvider)
            null
        }
    }

    private fun markProviderFailure(targetProvider: DohProvider) {
        val count = providerFailureCount.getOrPut(targetProvider) { AtomicInteger(0) }.incrementAndGet()
        if (count >= 2) {
            providerBackoffUntil[targetProvider] = System.currentTimeMillis() + DOH_BACKOFF_MS
        }
    }

    private fun protocolLabelFor(p: DohProvider): String =
        if (p.isEncryptedDoh) "DoH (RFC 8484)" else "System UDP/TCP"

    private fun safeLog(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    companion object {
        private const val TAG = "StreamHubDNS"
        const val DOH_HOST = "cloudflare-dns.com"
        const val PRIVATE_DNS_HOSTNAME = "1dot1dot1dot1.cloudflare-dns.com"
        private const val DNS_MESSAGE_MIME = "application/dns-message"
        private const val DNS_JSON_MIME = "application/dns-json"
        private const val MIN_TTL_SECONDS = 30L
        private const val MAX_TTL_SECONDS = 600L
        private const val DEFAULT_TTL_SECONDS = 120L
        private const val DOH_BACKOFF_MS = 15_000L
        private const val MAX_CNAME_DEPTH = 4
        private const val FAIL_SAFE_THRESHOLD = 3

        private val IPV4_REGEX = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")

        internal fun shouldBypassDoh(host: String): Boolean {
            val bare = host.removeSurrounding("[", "]")
            return bare == "localhost" ||
                bare == "127.0.0.1" ||
                bare == "::1" ||
                bare.endsWith(".local") ||
                bare.endsWith(".lan") ||
                bare.endsWith(".home.arpa") ||
                IPV4_REGEX.matches(bare) ||
                bare.contains(':')
        }

        internal fun sortIpv4First(addresses: List<InetAddress>): List<InetAddress> {
            if (addresses.size <= 1) return addresses
            val ipv4 = addresses.filterIsInstance<Inet4Address>()
            val ipv6 = addresses.filterIsInstance<Inet6Address>()
            val other = addresses.filter { it !is Inet4Address && it !is Inet6Address }
            return ipv4 + ipv6 + other
        }

        /**
         * Parses RFC 8484 JSON DNS responses (`application/dns-json`),
         * returning extracted A/AAAA IP literals and the shortest TTL.
         */
        internal fun parseDnsJsonResponse(json: String): Pair<List<String>, Long> {
            val root = JSONObject(json)
            if (root.optInt("Status", -1) != 0) return emptyList<String>() to DEFAULT_TTL_SECONDS
            val answers = root.optJSONArray("Answer") ?: return emptyList<String>() to DEFAULT_TTL_SECONDS
            val ips = mutableListOf<String>()
            var minTtl = Long.MAX_VALUE
            for (i in 0 until answers.length()) {
                val entry = answers.optJSONObject(i) ?: continue
                val type = entry.optInt("type", -1)
                if (type == 1 || type == 28) {
                    val data = entry.optString("data").trim()
                    if (data.isNotEmpty()) {
                        ips.add(data)
                        val ttl = entry.optLong("TTL", DEFAULT_TTL_SECONDS)
                        if (ttl > 0L) minTtl = minOf(minTtl, ttl)
                    }
                }
            }
            val resolvedTtl = if (minTtl == Long.MAX_VALUE) DEFAULT_TTL_SECONDS else minTtl
            return ips to resolvedTtl
        }
    }
}
