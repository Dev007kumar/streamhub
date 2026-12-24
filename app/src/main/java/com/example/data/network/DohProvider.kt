package com.example.data.network

import java.net.URI

/**
 * Supported encrypted DNS-over-HTTPS (DoH) providers.
 * All encrypted providers use RFC 8484 binary DNS wireformat (`/dns-query` with `application/dns-message`)
 * as primary and fall back to RFC 8484 JSON (`application/dns-json`) when supported.
 */
enum class DohProvider(
    val id: String,
    val displayName: String,
    val dohHost: String,
    val wirePath: String,
    val jsonPath: String?,
    val bootstrapIps: List<String>,
    val privateDnsHostname: String
) {
    CLOUDFLARE(
        id = "cloudflare",
        displayName = "Cloudflare",
        dohHost = "cloudflare-dns.com",
        wirePath = "/dns-query",
        jsonPath = "/dns-query",
        bootstrapIps = listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"),
        privateDnsHostname = "1dot1dot1dot1.cloudflare-dns.com"
    ),
    ADGUARD(
        id = "adguard",
        displayName = "AdGuard",
        dohHost = "dns.adguard-dns.com",
        wirePath = "/dns-query",
        jsonPath = null, // AdGuard public DoH uses RFC 8484 binary wireformat on /dns-query
        bootstrapIps = listOf("94.140.14.14", "94.140.15.15", "2a10:50c0::ad1:ff"),
        privateDnsHostname = "dns.adguard-dns.com"
    ),
    GOOGLE(
        id = "google",
        displayName = "Google",
        dohHost = "dns.google",
        wirePath = "/dns-query",
        jsonPath = "/resolve",
        bootstrapIps = listOf("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888"),
        privateDnsHostname = "dns.google"
    ),
    QUAD9(
        id = "quad9",
        displayName = "Quad9",
        dohHost = "dns.quad9.net",
        wirePath = "/dns-query",
        jsonPath = null,
        bootstrapIps = listOf("9.9.9.9", "149.112.112.112", "2620:fe::fe"),
        privateDnsHostname = "dns.quad9.net"
    ),
    CUSTOM(
        id = "custom",
        displayName = "Custom",
        dohHost = "",
        wirePath = "/dns-query",
        jsonPath = null,
        bootstrapIps = emptyList(),
        privateDnsHostname = ""
    ),
    SYSTEM(
        id = "system",
        displayName = "System",
        dohHost = "",
        wirePath = "",
        jsonPath = null,
        bootstrapIps = emptyList(),
        privateDnsHostname = "1dot1dot1dot1.cloudflare-dns.com"
    );

    val isEncryptedDoh: Boolean get() = this != SYSTEM

    fun wireUrl(customUrl: String? = null): String {
        if (this == CUSTOM) return customUrl?.trim().orEmpty()
        return "https://$dohHost$wirePath"
    }

    fun jsonQueryUrl(hostname: String, recordType: String): String? {
        val path = jsonPath ?: return null
        val encoded = java.net.URLEncoder.encode(hostname, "UTF-8")
        return "https://$dohHost$path?name=$encoded&type=$recordType"
    }

    companion object {
        fun fromId(id: String?): DohProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: CLOUDFLARE

        fun validateCustomDohUrl(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            val host = uri.host?.trim().orEmpty()
            if (host.isEmpty() || host.contains(' ')) return null
            return trimmed
        }

        /**
         * Ordered provider attempt list starting with [primary].
         * Does not include unsafe/infinite retries.
         */
        fun attemptOrder(primary: DohProvider): List<DohProvider> = when (primary) {
            CLOUDFLARE -> listOf(CLOUDFLARE, GOOGLE)
            ADGUARD -> listOf(ADGUARD, CLOUDFLARE)
            GOOGLE -> listOf(GOOGLE, CLOUDFLARE)
            QUAD9 -> listOf(QUAD9, CLOUDFLARE)
            CUSTOM -> listOf(CUSTOM)
            SYSTEM -> emptyList()
        }
    }
}
