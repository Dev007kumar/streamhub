package com.example.data.network

/**
 * Supported encrypted DNS-over-HTTPS (DoH) providers. All three expose RFC 8484 JSON endpoints
 * (`application/dns-json`) with verified TLS certificates and bootstrap IP literals.
 */
enum class DohProvider(
    val id: String,
    val displayName: String,
    val dohHost: String,
    val dohPath: String,
    val bootstrapIps: List<String>,
    val privateDnsHostname: String
) {
    CLOUDFLARE(
        id = "cloudflare",
        displayName = "Cloudflare",
        dohHost = "cloudflare-dns.com",
        dohPath = "/dns-query",
        bootstrapIps = listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"),
        privateDnsHostname = "1dot1dot1dot1.cloudflare-dns.com"
    ),
    ADGUARD(
        id = "adguard",
        displayName = "AdGuard",
        dohHost = "dns.adguard-dns.com",
        dohPath = "/resolve",
        bootstrapIps = listOf("94.140.14.14", "94.140.15.15", "2a10:50c0::ad1:ff"),
        privateDnsHostname = "dns.adguard-dns.com"
    ),
    GOOGLE(
        id = "google",
        displayName = "Google",
        dohHost = "dns.google",
        dohPath = "/resolve",
        bootstrapIps = listOf("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888"),
        privateDnsHostname = "dns.google"
    ),
    SYSTEM(
        id = "system",
        displayName = "System",
        dohHost = "",
        dohPath = "",
        bootstrapIps = emptyList(),
        privateDnsHostname = "1dot1dot1dot1.cloudflare-dns.com"
    );

    val isEncryptedDoh: Boolean get() = this != SYSTEM

    fun queryUrl(hostname: String, recordType: String): String =
        "https://$dohHost$dohPath?name=$hostname&type=$recordType"

    companion object {
        fun fromId(id: String?): DohProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: CLOUDFLARE

        /**
         * Returns the ordered provider attempt list starting with [primary], followed by a
         * secondary encrypted fallback when [primary] is an encrypted DoH provider.
         */
        fun attemptOrder(primary: DohProvider): List<DohProvider> = when (primary) {
            CLOUDFLARE -> listOf(CLOUDFLARE, GOOGLE)
            ADGUARD -> listOf(ADGUARD, CLOUDFLARE)
            GOOGLE -> listOf(GOOGLE, CLOUDFLARE)
            SYSTEM -> emptyList()
        }
    }
}
