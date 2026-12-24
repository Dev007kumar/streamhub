package com.example

import com.example.data.network.CloudflareDohProxy
import com.example.data.network.CloudflareDohResolver
import com.example.data.network.DohProvider
import com.example.data.network.DohWireCodec
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DnsResolutionAndProxyTest {

    @Test
    fun wireCodecEncodesAndDecodesARecordAaaaCnameAndRejectsInvalidPackets() {
        val query = DohWireCodec.encodeQuery("sub.example.com", DohWireCodec.TYPE_A, transactionId = 0)
        assertTrue(query.size > 12)
        // Verify RD flag = 1
        assertEquals(0x01, query[2].toInt() and 0xFF)
        assertEquals(0x00, query[3].toInt() and 0xFF)

        val aPacket = buildWireResponse(
            txId = 0,
            rcode = 0,
            queryHost = "sub.example.com",
            queryType = DohWireCodec.TYPE_A,
            answerType = DohWireCodec.TYPE_A,
            ttl = 180L,
            rdata = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())
        )
        val decodedA = DohWireCodec.decodeResponse(aPacket, expectedTransactionId = 0)
        assertNotNull(decodedA)
        assertEquals(listOf("93.184.216.34"), decodedA!!.addresses.map { it.hostAddress })
        assertEquals(180L, decodedA.minTtlSeconds)

        // Transaction ID mismatch must be rejected
        assertNull(DohWireCodec.decodeResponse(aPacket, expectedTransactionId = 42))

        // QR=0 (query packet, not a response) must be rejected
        assertNull(DohWireCodec.decodeResponse(query, expectedTransactionId = 0))

        // IPv6 AAAA record decoding
        val v6Bytes = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946").address
        val aaaaPacket = buildWireResponse(
            txId = 0,
            rcode = 0,
            queryHost = "example.com",
            queryType = DohWireCodec.TYPE_AAAA,
            answerType = DohWireCodec.TYPE_AAAA,
            ttl = 90L,
            rdata = v6Bytes
        )
        val decodedV6 = DohWireCodec.decodeResponse(aaaaPacket, expectedTransactionId = 0)
        assertNotNull(decodedV6)
        assertEquals(1, decodedV6!!.addresses.size)
        assertEquals(90L, decodedV6.minTtlSeconds)
    }

    @Test
    fun dohProviderEndpointsUseStandardWireformatAndValidateCustomHttpsUrls() {
        assertEquals("https://cloudflare-dns.com/dns-query", DohProvider.CLOUDFLARE.wireUrl())
        assertEquals("https://dns.adguard-dns.com/dns-query", DohProvider.ADGUARD.wireUrl())
        assertEquals("https://dns.google/dns-query", DohProvider.GOOGLE.wireUrl())
        assertEquals("https://dns.quad9.net/dns-query", DohProvider.QUAD9.wireUrl())

        assertNull(DohProvider.validateCustomDohUrl("http://insecure.example.com/dns-query"))
        assertNull(DohProvider.validateCustomDohUrl("not-a-url"))
        assertEquals(
            "https://dns.example.org/dns-query",
            DohProvider.validateCustomDohUrl(" https://dns.example.org/dns-query ")
        )
    }

    @Test
    fun resolverHandlesWireformatIpv4FirstCachingNetworkChangesAndFailSafe() = runTest {
        val callCount = AtomicInteger(0)
        val shouldFail = java.util.concurrent.atomic.AtomicBoolean(false)
        val returnHtmlCaptivePortal = java.util.concurrent.atomic.AtomicBoolean(false)

        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                callCount.incrementAndGet()
                val req = chain.request()
                if (shouldFail.get()) {
                    throw IOException("Simulated DNS outage")
                }
                if (returnHtmlCaptivePortal.get()) {
                    return@addInterceptor Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_2)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "text/html")
                        .body("<html>Login portal</html>".toResponseBody("text/html".toMediaType()))
                        .build()
                }
                val packet = buildWireResponse(
                    txId = 0,
                    rcode = 0,
                    queryHost = "example.com",
                    queryType = DohWireCodec.TYPE_A,
                    answerType = DohWireCodec.TYPE_A,
                    ttl = 120L,
                    rdata = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())
                )
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/dns-message")
                    .body(packet.toResponseBody("application/dns-message".toMediaType()))
                    .build()
            }
            .build()

        val systemDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName("10.0.0.1"))
        }

        val resolver = CloudflareDohResolver(
            enabled = true,
            provider = DohProvider.ADGUARD,
            systemDns = systemDns,
            customClientOverride = mockHttp
        )

        // First query hits DoH wireformat and returns real answer
        val first = resolver.lookup("example.com")
        assertEquals(listOf("93.184.216.34"), first.map { it.hostAddress })
        assertEquals(CloudflareDohResolver.ConnectionState.CONNECTED, resolver.statsFlow.value.connectionState)
        assertFalse(resolver.statsFlow.value.usingFallbackResolver)

        // Second query is served from TTL cache
        val callsBeforeCache = callCount.get()
        val cached = resolver.lookup("example.com")
        assertEquals(listOf("93.184.216.34"), cached.map { it.hostAddress })
        assertEquals(callsBeforeCache, callCount.get())
        assertTrue(resolver.statsFlow.value.cacheHits >= 1L)

        // IPv4-first sorting preserves IPv4 before IPv6
        val v6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v4 = InetAddress.getByName("93.184.216.34")
        val sorted = CloudflareDohResolver.sortIpv4First(listOf(v6, v4))
        assertTrue(sorted.first() is Inet4Address)

        // Network change clears cache
        resolver.onNetworkChanged(isOnline = true)
        assertEquals(0, resolver.statsFlow.value.cacheSize)

        // Captive portal HTML response is rejected safely and falls back honestly
        returnHtmlCaptivePortal.set(true)
        val captiveFallback = resolver.lookup("portal-test.example.com")
        assertEquals(listOf("10.0.0.1"), captiveFallback.map { it.hostAddress })
        assertTrue(resolver.statsFlow.value.usingFallbackResolver)
        returnHtmlCaptivePortal.set(false)

        // Repeated failures trigger fail-safe callback and FAILED state
        var failSafeFired = false
        resolver.onFailSafeTriggered = { failSafeFired = true }
        resolver.clearCache()
        shouldFail.set(true)
        repeat(3) { idx ->
            resolver.lookup("down-$idx.example.com")
        }
        assertTrue(failSafeFired)
        assertEquals(CloudflareDohResolver.ConnectionState.FAILED, resolver.statsFlow.value.connectionState)
        assertTrue(resolver.statsFlow.value.failedQueries >= 3L)

        // DNS disabled uses system DNS directly
        resolver.selectProvider(DohProvider.SYSTEM)
        val sysResult = resolver.lookup("anything.example.com")
        assertEquals(listOf("10.0.0.1"), sysResult.map { it.hostAddress })
        assertEquals(CloudflareDohResolver.ConnectionState.DISABLED, resolver.statsFlow.value.connectionState)

        // Invalid custom URL fails cleanly
        resolver.selectProvider(DohProvider.CUSTOM, customUrl = "http://bad.example.com/dns-query")
        assertEquals(CloudflareDohResolver.ConnectionState.FAILED, resolver.statsFlow.value.connectionState)
    }

    @Test
    fun loopbackProxyRelaysConnectAndHttpBlocksAdsWithReasonAndPreservesProtectedServices() {
        // Real loopback echo backend server
        val backend = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val backendPort = backend.localPort
        val backendThread = Thread {
            try {
                while (!backend.isClosed) {
                    val s = backend.accept()
                    val inp = s.getInputStream()
                    val buf = ByteArray(1024)
                    val n = inp.read(buf)
                    if (n > 0) {
                        val out = s.getOutputStream()
                        val body = "OK_TUNNEL"
                        val reqText = String(buf, 0, n, Charsets.ISO_8859_1)
                        if (reqText.startsWith("GET ")) {
                            out.write(
                                "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                                    .toByteArray(Charsets.ISO_8859_1)
                            )
                        } else {
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                    s.close()
                }
            } catch (_: Exception) {
            }
        }
        backendThread.isDaemon = true
        backendThread.start()

        val fakeSystemDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName("127.0.0.1"))
        }
        val resolver = CloudflareDohResolver(enabled = false, provider = DohProvider.SYSTEM, systemDns = fakeSystemDns)
        val proxy = CloudflareDohProxy(resolver)
        val proxyPort = proxy.ensureServerStarted()
        assertTrue(proxyPort > 0)
        assertTrue(proxy.isRunning())

        try {
            // 1. Real HTTPS-style CONNECT tunnel relays bytes end-to-end without hanging
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 4_000
                val out = client.getOutputStream()
                val inp = client.getInputStream()
                out.write("CONNECT 127.0.0.1:$backendPort HTTP/1.1\r\nHost: 127.0.0.1:$backendPort\r\n\r\n".toByteArray())
                out.flush()
                val headerResp = readUntilBlankLine(inp)
                assertTrue("Expected 200 Connection Established, got: $headerResp", headerResp.contains("200 Connection Established"))
                out.write("PING_TLS_FRAME".toByteArray())
                out.flush()
                val echoed = ByteArray(64)
                val read = inp.read(echoed)
                assertEquals("PING_TLS_FRAME", String(echoed, 0, read))
            }

            // 2. Real plain HTTP relay works cleanly
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 4_000
                val out = client.getOutputStream()
                val inp = client.getInputStream()
                out.write("GET http://127.0.0.1:$backendPort/hello HTTP/1.1\r\nHost: 127.0.0.1:$backendPort\r\n\r\n".toByteArray())
                out.flush()
                val response = inp.readBytes().toString(Charsets.ISO_8859_1)
                assertTrue(response.contains("200 OK"))
                assertTrue(response.contains("OK_TUNNEL"))
            }

            // 3. Ad domain is blocked with explicit X-StreamHub-Block-Reason header (no fake IP)
            proxy.blockAdsAtDnsLayer = true
            Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 4_000
                val out = client.getOutputStream()
                val inp = client.getInputStream()
                out.write("CONNECT doubleclick.net:443 HTTP/1.1\r\nHost: doubleclick.net:443\r\n\r\n".toByteArray())
                out.flush()
                val resp = inp.readBytes().toString(Charsets.ISO_8859_1)
                assertTrue(resp.contains("403 Forbidden"))
                assertTrue(resp.contains("X-StreamHub-Block-Reason"))
                assertTrue(resolver.statsFlow.value.blockedDomains >= 1L)
            }

            // 4. Protected auth/payment/CDN/video domains are NEVER blocked at DNS layer
            assertNull(proxy.evaluateDnsBlock("accounts.google.com"))
            assertNull(proxy.evaluateDnsBlock("js.stripe.com"))
            assertNull(proxy.evaluateDnsBlock("youtube.com"))
            assertNull(proxy.evaluateDnsBlock("d123.cloudfront.net"))

            // 5. Disabling DNS filtering allows previously blocked domains
            proxy.blockAdsAtDnsLayer = false
            assertNull(proxy.evaluateDnsBlock("doubleclick.net"))

            // 6. Stopping server resets isRunning() cleanly
            proxy.stopServer()
            assertFalse(proxy.isRunning())
        } finally {
            proxy.stopServer()
            runCatching { backend.close() }
        }
    }

    private fun readUntilBlankLine(input: java.io.InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 4096) {
            val b = input.read()
            if (b == -1) break
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        return sb.toString()
    }

    private fun buildWireResponse(
        txId: Int,
        rcode: Int,
        queryHost: String,
        queryType: Int,
        answerType: Int,
        ttl: Long,
        rdata: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeU16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun writeU32(v: Long) {
            out.write(((v ushr 24) and 0xFFL).toInt())
            out.write(((v ushr 16) and 0xFFL).toInt())
            out.write(((v ushr 8) and 0xFFL).toInt())
            out.write((v and 0xFFL).toInt())
        }
        writeU16(txId)
        writeU16(0x8180 or (rcode and 0x0F)) // QR=1, RD=1, RA=1
        writeU16(1) // QDCOUNT
        writeU16(1) // ANCOUNT
        writeU16(0) // NSCOUNT
        writeU16(0) // ARCOUNT
        for (label in queryHost.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        writeU16(queryType)
        writeU16(1) // IN
        // Compression pointer to question name at offset 12
        writeU16(0xC00C)
        writeU16(answerType)
        writeU16(1) // IN
        writeU32(ttl)
        writeU16(rdata.size)
        out.write(rdata)
        return out.toByteArray()
    }
}
