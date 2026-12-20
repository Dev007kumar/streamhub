package com.example

import com.example.data.network.SiteMetadataFetcher
import com.example.util.FaviconCache
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import android.graphics.Bitmap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FaviconCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makePngBytes(color: Int = 0xFF0EA5E9.toInt(), size: Int = 16): ByteArray {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    fun putAndGet_persistsAcrossFreshInstanceAndPromotesToMemory() {
        val dir = tempFolder.newFolder("favicons_persist")
        val png = makePngBytes()
        val key = FaviconCache.siteKey("https://www.example.com/")

        val cache1 = FaviconCache(cacheDir = dir)
        cache1.put(key, png)

        assertArrayEquals(png, cache1.getMemoryOnly(key))
        assertTrue(cache1.diskSizeBytes() > 0L)

        // Fresh instance simulates app restart: L1 empty, L2 disk hit promotes back to L1
        val cache2 = FaviconCache(cacheDir = dir)
        assertNull(cache2.getMemoryOnly(key))
        val loaded = cache2.get(key)
        assertNotNull(loaded)
        assertArrayEquals(png, loaded)
        assertArrayEquals(png, cache2.getMemoryOnly(key))
    }

    @Test
    fun get_expiresEntriesPastTtlAndDeletesFromDisk() {
        val dir = tempFolder.newFolder("favicons_ttl")
        var clock = 1_000_000L
        val ttl = 10_000L
        val png = makePngBytes()
        val key = FaviconCache.iconUrlKey("https://example.com/icon.png")

        val cache = FaviconCache(cacheDir = dir, ttlMs = ttl, nowMs = { clock })
        cache.put(key, png)
        assertNotNull(cache.get(key))

        // Simulate restart after TTL elapsed
        clock += ttl + 1L
        val restarted = FaviconCache(cacheDir = dir, ttlMs = ttl, nowMs = { clock })
        assertNull(restarted.get(key))
        assertEquals(0L, restarted.diskSizeBytes())
    }

    @Test
    fun put_evictsOldestEntriesWhenDiskBudgetExceeded() {
        val dir = tempFolder.newFolder("favicons_evict")
        var clock = 10_000L
        val p1 = makePngBytes(color = 0xFF112233.toInt(), size = 32)
        val p2 = makePngBytes(color = 0xFF445566.toInt(), size = 32)
        val p3 = makePngBytes(color = 0xFF778899.toInt(), size = 32)
        val budget = (p1.size + p2.size).toLong() + 4L

        val cache = FaviconCache(cacheDir = dir, maxMemoryBytes = 1024, maxDiskBytes = budget, nowMs = { clock })
        cache.put("k1", p1)
        clock += 1_000L
        cache.put("k2", p2)
        clock += 1_000L
        // Writing k3 pushes disk over budget -> k1 (oldest) must be evicted
        cache.put("k3", p3)

        assertTrue("Expected disk usage <= budget", cache.diskSizeBytes() <= budget)
        val fresh = FaviconCache(cacheDir = dir, maxMemoryBytes = 1024, maxDiskBytes = budget, nowMs = { clock })
        assertNull("Expected oldest entry k1 to be evicted", fresh.get("k1"))
        assertNotNull("Expected newest entry k3 to stay cached", fresh.get("k3"))
    }

    @Test
    fun put_rejectsNonRasterAndInvalidatesSiteCleanly() {
        val dir = tempFolder.newFolder("favicons_invalid")
        val cache = FaviconCache(cacheDir = dir)
        val png = makePngBytes()

        cache.put("bad", "<html>not an image</html>".toByteArray())
        assertNull(cache.get("bad"))
        assertEquals(0L, cache.diskSizeBytes())

        cache.put(FaviconCache.siteKey("https://example.com/"), png)
        cache.put(FaviconCache.iconUrlKey("https://example.com/apple-touch-icon.png"), png)
        assertTrue(cache.diskSizeBytes() > 0L)

        cache.invalidateSite("https://example.com/", "/apple-touch-icon.png")
        assertNull(cache.get(FaviconCache.siteKey("https://example.com/")))
        assertNull(cache.get(FaviconCache.iconUrlKey("https://example.com/apple-touch-icon.png")))
        assertEquals(0L, cache.diskSizeBytes())
    }

    @Test
    fun siteMetadataFetcher_servesCachedFaviconWithoutRedundantRequestAndBypassesWhenRequested() = runBlocking {
        val dir = tempFolder.newFolder("favicons_fetcher")
        val cache = FaviconCache(cacheDir = dir)
        val png = makePngBytes()
        val iconRequests = AtomicInteger(0)

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if (url.endsWith("icon.png")) {
                    iconRequests.incrementAndGet()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(png.toResponseBody("image/png".toMediaType()))
                        .build()
                } else {
                    val html = """<html><head><title>Demo</title><link rel="icon" href="/icon.png"></head></html>"""
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(html.toResponseBody("text/html".toMediaType()))
                        .build()
                }
            }
            .build()

        val fetcher = SiteMetadataFetcher(client, cache)

        // First fetch downloads icon once and caches it
        val first = fetcher.fetchBestFavicon("https://demo.example.com/", "/icon.png")
        assertNotNull(first)
        assertEquals(1, iconRequests.get())

        // Second fetch hits cache -> no additional icon request
        val second = fetcher.fetchBestFavicon("https://demo.example.com/", "/icon.png")
        assertNotNull(second)
        assertEquals(1, iconRequests.get())

        // Explicit bypassCache hits network again
        val third = fetcher.fetchBestFavicon(
            siteUrl = "https://demo.example.com/",
            existingFaviconUrl = "/icon.png",
            bypassCache = true
        )
        assertNotNull(third)
        assertEquals(2, iconRequests.get())
    }
}
