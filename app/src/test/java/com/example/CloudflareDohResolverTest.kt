package com.example

import com.example.data.network.CloudflareDohResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CloudflareDohResolverTest {

    @Test
    fun `parses valid Cloudflare DoH JSON response with A and AAAA records`() {
        val json = """
            {
              "Status": 0,
              "Answer": [
                {"name": "example.com", "type": 5, "TTL": 300, "data": "alias.example.com."},
                {"name": "alias.example.com", "type": 1, "TTL": 180, "data": "93.184.216.34"},
                {"name": "alias.example.com", "type": 28, "TTL": 95, "data": "2606:2800:220:1:248:1893:25c8:1946"}
              ]
            }
        """.trimIndent()

        val (ips, ttl) = CloudflareDohResolver.parseDnsJsonResponse(json)
        assertEquals(listOf("93.184.216.34", "2606:2800:220:1:248:1893:25c8:1946"), ips)
        assertEquals(95L, ttl)
    }

    @Test
    fun `returns empty list when DoH status is NXDOMAIN or error`() {
        val json = """{"Status": 3, "Answer": []}"""
        val (ips, _) = CloudflareDohResolver.parseDnsJsonResponse(json)
        assertTrue(ips.isEmpty())
    }

    @Test
    fun `shouldBypassDoh skips loopback, local, and raw IP hosts`() {
        assertTrue(CloudflareDohResolver.shouldBypassDoh("localhost"))
        assertTrue(CloudflareDohResolver.shouldBypassDoh("127.0.0.1"))
        assertTrue(CloudflareDohResolver.shouldBypassDoh("::1"))
        assertTrue(CloudflareDohResolver.shouldBypassDoh("162.252.214.4"))
        assertTrue(CloudflareDohResolver.shouldBypassDoh("printer.local"))
        assertFalse(CloudflareDohResolver.shouldBypassDoh("vumeto.live"))
    }
}
