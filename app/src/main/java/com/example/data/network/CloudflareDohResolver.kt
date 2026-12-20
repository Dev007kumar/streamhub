package com.example.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-provider encrypted DNS-over-HTTPS resolver supporting Cloudflare (1.1.1.1),
 * AdGuard DNS, Google DNS, and System DNS with bootstrap IPs, automatic provider failover,
 * per-provider backoff, TTL caching, and live latency/hit-rate telemetry.
 */
class CloudflareDohResolver(
    @Volatile var enabled: Boolean = true,
    @Volatile var provider: DohProvider = DohProvider.CLOUDFLARE,
    private val systemDns: Dns = Dns.SYSTEM
) : Dns {

    data class DnsStats(
        val cacheHits: Long = 0L,
        val cacheMisses: Long = 0L,
        val fallbacks: Long = 0L,
        val lastLatencyMs: Long = 0L,
        val cacheSize: Int = 0,
        val activeProvider: DohProvider = DohProvider.CLOUDFLARE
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
        val message: String
    )

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val providerBackoffUntil = ConcurrentHashMap<DohProvider, Long>()

    private val cacheHits = AtomicLong(0L)
    private val cacheMisses = AtomicLong(0L)
    private val fallbacks = AtomicLong(0L)
    private val lastLatencyMs = AtomicLong(0L)

    private val _statsFlow = MutableStateFlow(DnsStats(activeProvider = provider))
    val statsFlow: StateFlow<DnsStats> = _statsFlow.asStateFlow()

    // Dedicated bootstrap client avoids recursive lookup when SiteHub's main OkHttpClient uses us.
    private val dohClient: OkHttpClient by lazy {
        val bootstrapDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val matched = DohProvider.entries.firstOrNull {
                    it.dohHost.equals(hostname, ignoreCase = true)
                }
                if (matched != null && matched.bootstrapIps.isNotEmpty()) {
                    val resolved = matched.bootstrapIps.mapNotNull { ip ->
                        runCatching { InetAddress.getByName(ip) }.getOrNull()
                    }
                    if (resolved.isNotEmpty()) return resolved
                }
                return systemDns.lookup(hostname)
            }
        }
        OkHttpClient.Builder()
            .dns(bootstrapDns)
            .callTimeout(2500, TimeUnit.MILLISECONDS)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    fun selectProvider(newProvider: DohProvider) {
        if (provider != newProvider) {
            provider = newProvider
            enabled = newProvider.isEncryptedDoh
            cache.clear()
            providerBackoffUntil.clear()
            publishStats()
        } else {
            enabled = newProvider.isEncryptedDoh
            publishStats()
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim().lowercase().trimEnd('.')
        if (host.isEmpty()) throw UnknownHostException("Empty hostname")

        val active = if (enabled) provider else DohProvider.SYSTEM
        if (!active.isEncryptedDoh || shouldBypassDoh(host)) {
            return systemDns.lookup(hostname)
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
        for (candidate in attemptList) {
            val backoffUntil = providerBackoffUntil[candidate] ?: 0L
            if (now < backoffUntil) continue

            val startNs = System.nanoTime()
            val resolved = queryProvider(candidate, host)
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

            if (resolved != null && resolved.first.isNotEmpty()) {
                providerBackoffUntil.remove(candidate)
                lastLatencyMs.set(elapsedMs)
                val ttlMs = (resolved.second.coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS)) * 1000L
                cache[host] = CacheEntry(resolved.first, now + ttlMs)
                publishStats()
                return resolved.first
            }
        }

        // Graceful fallback keeps sites loading if encrypted DoH is unreachable or offline
        fallbacks.incrementAndGet()
        publishStats()
        return systemDns.lookup(hostname)
    }

    fun clearCache() {
        cache.clear()
        providerBackoffUntil.clear()
        publishStats()
    }

    suspend fun runSelfTest(testHost: String = "example.com"): DiagnosticResult =
        withContext(Dispatchers.IO) {
            val active = if (enabled) provider else DohProvider.SYSTEM
            val startNs = System.nanoTime()
            if (!active.isEncryptedDoh) {
                return@withContext runCatching {
                    val addrs = systemDns.lookup(testHost)
                    val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    lastLatencyMs.set(ms)
                    publishStats()
                    DiagnosticResult(
                        provider = active,
                        success = addrs.isNotEmpty(),
                        latencyMs = ms,
                        resolvedSampleIp = addrs.firstOrNull()?.hostAddress,
                        message = "System DNS OK (${ms} ms)"
                    )
                }.getOrElse {
                    DiagnosticResult(
                        provider = active,
                        success = false,
                        latencyMs = 0L,
                        resolvedSampleIp = null,
                        message = "System DNS lookup failed"
                    )
                }
            }

            providerBackoffUntil.remove(active)
            val result = queryProvider(active, testHost)
            val ms = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            if (result != null && result.first.isNotEmpty()) {
                lastLatencyMs.set(ms)
                publishStats()
                DiagnosticResult(
                    provider = active,
                    success = true,
                    latencyMs = ms,
                    resolvedSampleIp = result.first.firstOrNull()?.hostAddress,
                    message = "${active.displayName} DoH OK (${ms} ms)"
                )
            } else {
                DiagnosticResult(
                    provider = active,
                    success = false,
                    latencyMs = ms,
                    resolvedSampleIp = null,
                    message = "${active.displayName} DoH unreachable — using fallback"
                )
            }
        }

    private fun publishStats() {
        _statsFlow.value = DnsStats(
            cacheHits = cacheHits.get(),
            cacheMisses = cacheMisses.get(),
            fallbacks = fallbacks.get(),
            lastLatencyMs = lastLatencyMs.get(),
            cacheSize = cache.size,
            activeProvider = if (enabled) provider else DohProvider.SYSTEM
        )
    }

    private fun queryProvider(targetProvider: DohProvider, host: String): Pair<List<InetAddress>, Long>? {
        val results = mutableListOf<InetAddress>()
        var minTtl = DEFAULT_TTL_SECONDS

        val aResult = executeDohQuery(targetProvider, host, "A") ?: return null
        results.addAll(aResult.first)
        minTtl = minOf(minTtl, aResult.second)

        // Query AAAA only when A succeeded with zero IPv4 records (avoid double timeouts)
        if (results.isEmpty()) {
            val aaaaResult = executeDohQuery(targetProvider, host, "AAAA")
            if (aaaaResult != null) {
                results.addAll(aaaaResult.first)
                minTtl = minOf(minTtl, aaaaResult.second)
            }
        }

        return results to minTtl
    }

    private fun executeDohQuery(
        targetProvider: DohProvider,
        host: String,
        recordType: String
    ): Pair<List<InetAddress>, Long>? {
        val request = Request.Builder()
            .url(targetProvider.queryUrl(host, recordType))
            .header("Accept", "application/dns-json")
            .get()
            .build()

        return try {
            dohClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    providerBackoffUntil[targetProvider] = System.currentTimeMillis() + DOH_BACKOFF_MS
                    return@use null
                }
                val body = response.body?.string() ?: return@use null
                val (ipStrings, ttl) = parseDnsJsonResponse(body)
                val addresses = ipStrings.mapNotNull { ip ->
                    runCatching { InetAddress.getByName(ip) }.getOrNull()
                }
                addresses to ttl
            }
        } catch (_: Exception) {
            providerBackoffUntil[targetProvider] = System.currentTimeMillis() + DOH_BACKOFF_MS
            null
        }
    }

    companion object {
        const val DOH_HOST = "cloudflare-dns.com"
        const val PRIVATE_DNS_HOSTNAME = "1dot1dot1dot1.cloudflare-dns.com"
        private const val MIN_TTL_SECONDS = 60L
        private const val MAX_TTL_SECONDS = 300L
        private const val DEFAULT_TTL_SECONDS = 120L
        private const val DOH_BACKOFF_MS = 60_000L

        private val IPV4_REGEX = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")

        internal fun shouldBypassDoh(host: String): Boolean {
            val bare = host.removeSurrounding("[", "]")
            return bare == "localhost" ||
                bare == "127.0.0.1" ||
                bare == "::1" ||
                bare.endsWith(".local") ||
                IPV4_REGEX.matches(bare) ||
                bare.contains(':')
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
