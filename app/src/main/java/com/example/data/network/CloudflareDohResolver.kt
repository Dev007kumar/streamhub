package com.example.data.network

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Resolves hostnames through Cloudflare DNS-over-HTTPS (1.1.1.1) with bootstrap IPs so DNS
 * resolution works even when the ISP hijacks or blocks plain DNS. Falls back cleanly to
 * [Dns.SYSTEM] whenever DoH is disabled or unreachable.
 */
class CloudflareDohResolver(
    @Volatile var enabled: Boolean = true,
    private val systemDns: Dns = Dns.SYSTEM
) : Dns {

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    // Dedicated bootstrap client avoids recursive lookup when SiteHub's main OkHttpClient uses us.
    private val dohClient: OkHttpClient by lazy {
        val bootstrapDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return if (hostname.equals(DOH_HOST, ignoreCase = true)) {
                    BOOTSTRAP_IPS.mapNotNull { ip ->
                        runCatching { InetAddress.getByName(ip) }.getOrNull()
                    }.ifEmpty { systemDns.lookup(hostname) }
                } else {
                    systemDns.lookup(hostname)
                }
            }
        }
        OkHttpClient.Builder()
            .dns(bootstrapDns)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim().lowercase().trimEnd('.')
        if (host.isEmpty()) throw UnknownHostException("Empty hostname")

        if (!enabled || shouldBypassDoh(host)) {
            return systemDns.lookup(hostname)
        }

        val now = System.currentTimeMillis()
        cache[host]?.let { entry ->
            if (entry.expiresAtMs > now && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
            cache.remove(host)
        }

        val resolved = runCatching { queryCloudflare(host) }.getOrNull()
        if (resolved != null && resolved.first.isNotEmpty()) {
            val ttlMs = (resolved.second.coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS)) * 1000L
            cache[host] = CacheEntry(resolved.first, now + ttlMs)
            return resolved.first
        }

        // Graceful fallback keeps sites loading if Cloudflare DoH is unreachable or offline
        return systemDns.lookup(hostname)
    }

    fun clearCache() {
        cache.clear()
    }

    private fun queryCloudflare(host: String): Pair<List<InetAddress>, Long> {
        val results = mutableListOf<InetAddress>()
        var minTtl = DEFAULT_TTL_SECONDS

        // Query A (IPv4) first for fast, broadly routable mobile connections
        val aResult = executeDohQuery(host, "A")
        if (aResult != null) {
            results.addAll(aResult.first)
            minTtl = minOf(minTtl, aResult.second)
        }

        // Fall back to AAAA only when no IPv4 records are returned
        if (results.isEmpty()) {
            val aaaaResult = executeDohQuery(host, "AAAA")
            if (aaaaResult != null) {
                results.addAll(aaaaResult.first)
                minTtl = minOf(minTtl, aaaaResult.second)
            }
        }

        return results to minTtl
    }

    private fun executeDohQuery(host: String, recordType: String): Pair<List<InetAddress>, Long>? {
        val url = "https://$DOH_HOST/dns-query?name=$host&type=$recordType"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()

        return dohClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body?.string() ?: return@use null
            val (ipStrings, ttl) = parseDnsJsonResponse(body)
            val addresses = ipStrings.mapNotNull { ip ->
                runCatching { InetAddress.getByName(ip) }.getOrNull()
            }
            if (addresses.isEmpty()) null else addresses to ttl
        }
    }

    companion object {
        const val DOH_HOST = "cloudflare-dns.com"
        const val PRIVATE_DNS_HOSTNAME = "1dot1dot1dot1.cloudflare-dns.com"
        private val BOOTSTRAP_IPS = listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111")
        private const val MIN_TTL_SECONDS = 60L
        private const val MAX_TTL_SECONDS = 300L
        private const val DEFAULT_TTL_SECONDS = 120L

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
         * Parses Cloudflare's RFC 8484 JSON DNS response (`application/dns-json`),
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
