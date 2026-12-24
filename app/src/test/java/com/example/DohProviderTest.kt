package com.example

import com.example.data.network.CloudflareDohResolver
import com.example.data.network.DohProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DohProviderTest {

    @Test
    fun fromIdResolvesKnownProvidersAndFallsBackToCloudflare() {
        assertEquals(DohProvider.CLOUDFLARE, DohProvider.fromId("cloudflare"))
        assertEquals(DohProvider.ADGUARD, DohProvider.fromId("ADGUARD"))
        assertEquals(DohProvider.GOOGLE, DohProvider.fromId("google"))
        assertEquals(DohProvider.SYSTEM, DohProvider.fromId("system"))
        assertEquals(DohProvider.CLOUDFLARE, DohProvider.fromId("unknown"))
        assertEquals(DohProvider.CLOUDFLARE, DohProvider.fromId(null))
    }

    @Test
    fun attemptOrderProvidesEncryptedFailover() {
        assertEquals(
            listOf(DohProvider.CLOUDFLARE, DohProvider.GOOGLE),
            DohProvider.attemptOrder(DohProvider.CLOUDFLARE)
        )
        assertEquals(
            listOf(DohProvider.ADGUARD, DohProvider.CLOUDFLARE),
            DohProvider.attemptOrder(DohProvider.ADGUARD)
        )
        assertEquals(
            listOf(DohProvider.GOOGLE, DohProvider.CLOUDFLARE),
            DohProvider.attemptOrder(DohProvider.GOOGLE)
        )
        assertTrue(DohProvider.attemptOrder(DohProvider.SYSTEM).isEmpty())
    }

    @Test
    fun queryUrlAndEncryptionFlagMatchProviderConfig() {
        assertTrue(DohProvider.CLOUDFLARE.isEncryptedDoh)
        assertTrue(DohProvider.ADGUARD.isEncryptedDoh)
        assertTrue(DohProvider.GOOGLE.isEncryptedDoh)
        assertTrue(DohProvider.QUAD9.isEncryptedDoh)
        assertFalse(DohProvider.SYSTEM.isEncryptedDoh)

        assertEquals("https://cloudflare-dns.com/dns-query", DohProvider.CLOUDFLARE.wireUrl())
        assertEquals("https://dns.adguard-dns.com/dns-query", DohProvider.ADGUARD.wireUrl())
        assertEquals("https://dns.google/dns-query", DohProvider.GOOGLE.wireUrl())
        assertEquals("https://dns.quad9.net/dns-query", DohProvider.QUAD9.wireUrl())

        assertEquals(
            "https://cloudflare-dns.com/dns-query?name=example.com&type=A",
            DohProvider.CLOUDFLARE.jsonQueryUrl("example.com", "A")
        )
        assertEquals(null, DohProvider.ADGUARD.jsonQueryUrl("example.com", "AAAA"))
        assertEquals(
            "https://dns.google/resolve?name=example.com&type=A",
            DohProvider.GOOGLE.jsonQueryUrl("example.com", "A")
        )
    }

    @Test
    fun dnsStatsHitRatePercentHandlesZeroAndNonZeroTotals() {
        assertEquals(0, CloudflareDohResolver.DnsStats().hitRatePercent)
        assertEquals(
            75,
            CloudflareDohResolver.DnsStats(cacheHits = 3L, cacheMisses = 1L).hitRatePercent
        )
        assertEquals(
            100,
            CloudflareDohResolver.DnsStats(cacheHits = 5L, cacheMisses = 0L).hitRatePercent
        )
    }
}
