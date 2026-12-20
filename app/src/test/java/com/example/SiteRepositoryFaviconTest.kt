package com.example

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppPreferences
import com.example.data.local.SiteDao
import com.example.data.local.SiteEntity
import com.example.data.network.SiteMetadataFetcher
import com.example.data.repository.SiteRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SiteRepositoryFaviconTest {

    private val validPngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    )
    private val replacementPngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x53
    )
    private val corruptBytes = "<html>404 Not Found</html>".toByteArray()

    private fun isPngHeader(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 8) return false
        return bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
    }

    private fun createFetcher(responseCode: Int = 500, bodyText: String = ""): SiteMetadataFetcher {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(responseCode)
                    .message(if (responseCode in 200..299) "OK" else "Error")
                    .body(bodyText.toResponseBody())
                    .build()
            }
            .build()
        return SiteMetadataFetcher(client)
    }

    private fun createRepo(
        dao: FakeSiteDao,
        fetcher: SiteMetadataFetcher = createFetcher(),
        fallback: suspend (String, String?) -> Pair<String?, ByteArray>? = { _, _ -> null }
    ): SiteRepository {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return SiteRepository(
            siteDao = dao,
            appPreferences = AppPreferences(context),
            metadataFetcher = fetcher,
            isValidImageBytes = { isPngHeader(it) },
            fallbackFaviconFetcher = fallback
        )
    }

    @Test
    fun saveFaviconIfMissingOrBroken_rejectsCorruptIncomingAndReplacesCorruptExisting() = runBlocking {
        val dao = FakeSiteDao()
        val id = dao.insertSite(
            SiteEntity(
                name = "Demo",
                url = "https://example.com/app/",
                faviconUrl = "/icons/old.png",
                faviconBytes = corruptBytes,
                sortOrder = 0
            )
        )
        val repo = createRepo(dao)

        // Corrupt incoming bytes must be rejected
        repo.saveFaviconIfMissingOrBroken(id, corruptBytes, "/icons/bad.png")
        assertArrayEquals(corruptBytes, dao.getSiteById(id)?.faviconBytes)

        // Valid incoming bytes replace corrupt stored bytes and resolve relative URL
        repo.saveFaviconIfMissingOrBroken(id, validPngBytes, "/icons/good.png")
        val updated = dao.getSiteById(id)
        assertNotNull(updated)
        assertArrayEquals(validPngBytes, updated?.faviconBytes)
        assertEquals("https://example.com/icons/good.png", updated?.faviconUrl)

        // Already-valid stored bytes are not overwritten
        repo.saveFaviconIfMissingOrBroken(id, replacementPngBytes, "/icons/other.png")
        assertArrayEquals(validPngBytes, dao.getSiteById(id)?.faviconBytes)
    }

    @Test
    fun hydrateMissingMetadata_usesFallbackWhenPrimaryFailsAndResolvesUrl() = runBlocking {
        val dao = FakeSiteDao()
        val id = dao.insertSite(
            SiteEntity(
                name = "SPA",
                url = "https://spa.example.com/",
                faviconUrl = "/assets/logo.png?v=1&amp;size=128",
                faviconBytes = corruptBytes,
                sortOrder = 0
            )
        )
        var capturedFallbackUrl: String? = null
        val repo = createRepo(
            dao = dao,
            fetcher = createFetcher(responseCode = 503),
            fallback = { _, existingUrl ->
                capturedFallbackUrl = existingUrl
                "https://www.google.com/s2/favicons?domain=spa.example.com&sz=128" to validPngBytes
            }
        )

        repo.hydrateMissingMetadata()

        assertEquals("https://spa.example.com/assets/logo.png?v=1&size=128", capturedFallbackUrl)
        val updated = dao.getSiteById(id)
        assertArrayEquals(validPngBytes, updated?.faviconBytes)
        assertEquals(
            "https://www.google.com/s2/favicons?domain=spa.example.com&sz=128",
            updated?.faviconUrl
        )
    }

    @Test
    fun hydrateMissingMetadata_clearsCorruptBytesWhenNoReplacementAvailable() = runBlocking {
        val dao = FakeSiteDao()
        val id = dao.insertSite(
            SiteEntity(
                name = "Broken",
                url = "https://broken.example.com/",
                faviconUrl = "/favicon.png",
                faviconBytes = corruptBytes,
                sortOrder = 0
            )
        )
        val repo = createRepo(dao = dao, fetcher = createFetcher(responseCode = 404))

        repo.hydrateMissingMetadata()

        val updated = dao.getSiteById(id)
        assertNull(updated?.faviconBytes)
        assertEquals("https://broken.example.com/favicon.png", updated?.faviconUrl)
    }

    @Test
    fun refreshSiteMetadata_clearsCorruptBytesAndPreservesValidBytesWhenFetchHasNoIcon() = runBlocking {
        val dao = FakeSiteDao()
        val corruptId = dao.insertSite(
            SiteEntity(
                name = "OldCorrupt",
                url = "https://corrupt.example.com/",
                faviconUrl = "/bad.ico",
                faviconBytes = corruptBytes,
                sortOrder = 0
            )
        )
        val validId = dao.insertSite(
            SiteEntity(
                name = "OldValid",
                url = "https://valid.example.com/",
                faviconUrl = "/good.png",
                faviconBytes = validPngBytes,
                sortOrder = 1
            )
        )
        val htmlWithoutIcons = "<html><head><title>Refreshed</title></head><body></body></html>"
        val repo = createRepo(
            dao = dao,
            fetcher = createFetcher(responseCode = 200, bodyText = htmlWithoutIcons)
        )

        val corruptResult = repo.refreshSiteMetadata(corruptId)
        assertTrue(corruptResult.isSuccess)
        assertNull(dao.getSiteById(corruptId)?.faviconBytes)
        assertEquals("Refreshed", dao.getSiteById(corruptId)?.name)

        val validResult = repo.refreshSiteMetadata(validId)
        assertTrue(validResult.isSuccess)
        assertArrayEquals(validPngBytes, dao.getSiteById(validId)?.faviconBytes)
        assertEquals("Refreshed", dao.getSiteById(validId)?.name)
    }

    @Test
    fun importSitesFromJson_resolvesRelativeFaviconUrlAndDropsCorruptBytes() = runBlocking {
        val dao = FakeSiteDao()
        val repo = createRepo(dao)
        val badBase64 = Base64.encodeToString(corruptBytes, Base64.NO_WRAP)
        val goodBase64 = Base64.encodeToString(validPngBytes, Base64.NO_WRAP)
        val json = """
            {
              "sites": [
                {
                  "name": "BadIcon",
                  "url": "https://one.example.com/",
                  "faviconUrl": "/icons/one.png?a=1&amp;b=2",
                  "faviconBase64": "$badBase64"
                },
                {
                  "name": "GoodIcon",
                  "url": "https://two.example.com/",
                  "faviconUrl": "//cdn.example.com/two.png",
                  "faviconBase64": "$goodBase64"
                }
              ]
            }
        """.trimIndent()

        val result = repo.importSitesFromJson(json)
        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrThrow().addedCount)

        val sites = dao.getAllSitesSnapshot()
        assertEquals("https://one.example.com/icons/one.png?a=1&b=2", sites[0].faviconUrl)
        assertNull(sites[0].faviconBytes)

        assertEquals("https://cdn.example.com/two.png", sites[1].faviconUrl)
        assertArrayEquals(validPngBytes, sites[1].faviconBytes)
    }

    @Test
    fun addSiteFromUrl_savesGracefullyOnTimeoutOrBotBlock() = runBlocking {
        val dao = FakeSiteDao()
        val timeoutClient = OkHttpClient.Builder()
            .addInterceptor { throw java.net.SocketTimeoutException("Read timed out") }
            .build()
        val repoTimeout = createRepo(dao, fetcher = SiteMetadataFetcher(timeoutClient))

        val timeoutResult = repoTimeout.addSiteFromUrl("https://slow.example.com/")
        assertTrue(timeoutResult.isSuccess)
        assertEquals("https://slow.example.com/", timeoutResult.getOrThrow().url)
        assertEquals("Slow", timeoutResult.getOrThrow().name)

        // Duplicate URL is still rejected
        val dupResult = repoTimeout.addSiteFromUrl("https://slow.example.com/")
        assertTrue(dupResult.isFailure)

        // Cloudflare-style HTTP 403 still saves cleanly
        val repo403 = createRepo(dao, fetcher = createFetcher(responseCode = 403))
        val cfResult = repo403.addSiteFromUrl("protected.example.org")
        assertTrue(cfResult.isSuccess)
        assertEquals("https://protected.example.org/", cfResult.getOrThrow().url)
        assertEquals("Protected", cfResult.getOrThrow().name)

        // Invalid syntax is still rejected
        val badResult = repo403.addSiteFromUrl("not a valid url")
        assertTrue(badResult.isFailure)
    }

    @Test
    fun updateSiteDetails_normalizesUrlPreventsDuplicatesAndSavesCategory() = runBlocking {
        val dao = FakeSiteDao()
        val id1 = dao.insertSite(
            SiteEntity(name = "One", url = "https://one.example.com/", category = "Video", sortOrder = 0)
        )
        dao.insertSite(
            SiteEntity(name = "Two", url = "https://two.example.com/", category = "Music", sortOrder = 1)
        )
        val repo = createRepo(dao, fetcher = createFetcher(responseCode = 500))

        // Duplicate URL rejected
        val dup = repo.updateSiteDetails(id1, "One", "two.example.com", "News")
        assertTrue(dup.isFailure)

        // Valid URL change normalized & category updated
        val ok = repo.updateSiteDetails(id1, "One Updated", "updated.example.com", "News")
        assertTrue(ok.isSuccess)
        val saved = dao.getSiteById(id1)
        assertEquals("One Updated", saved?.name)
        assertEquals("https://updated.example.com/", saved?.url)
        assertEquals("News", saved?.category)
    }

    private class FakeSiteDao : SiteDao {
        private var nextId = 1L
        private val items = mutableListOf<SiteEntity>()
        private val state = MutableStateFlow<List<SiteEntity>>(emptyList())

        private fun emit() {
            state.value = items.sortedWith(compareBy<SiteEntity> { it.sortOrder }.thenBy { it.id })
        }

        override fun observeAllSites(): Flow<List<SiteEntity>> = state

        override fun observeDefaultSite(): Flow<SiteEntity?> =
            state.map { list -> list.firstOrNull { it.isDefault } }

        override suspend fun getAllSitesSnapshot(): List<SiteEntity> = state.value

        override suspend fun getSiteById(id: Long): SiteEntity? = items.firstOrNull { it.id == id }

        override suspend fun findByUrl(url: String): SiteEntity? = items.firstOrNull { it.url == url }

        override suspend fun countSites(): Int = items.size

        override suspend fun getMaxSortOrder(): Int = items.maxOfOrNull { it.sortOrder } ?: -1

        override suspend fun insertSite(site: SiteEntity): Long {
            val id = if (site.id == 0L) nextId++ else site.id
            items.add(site.copy(id = id))
            emit()
            return id
        }

        override suspend fun insertSitesIgnore(sites: List<SiteEntity>): List<Long> {
            return sites.map { site ->
                if (items.any { it.url == site.url }) -1L else insertSite(site)
            }
        }

        override suspend fun updateSite(site: SiteEntity) {
            val idx = items.indexOfFirst { it.id == site.id }
            if (idx >= 0) {
                items[idx] = site
                emit()
            }
        }

        override suspend fun renameSite(id: Long, name: String, updatedAt: Long) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items[idx] = items[idx].copy(name = name, updatedAt = updatedAt)
                emit()
            }
        }

        override suspend fun updateMetadata(
            id: Long,
            name: String,
            faviconUrl: String?,
            faviconBytes: ByteArray?,
            updatedAt: Long
        ) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items[idx] = items[idx].copy(
                    name = name,
                    faviconUrl = faviconUrl,
                    faviconBytes = faviconBytes,
                    updatedAt = updatedAt
                )
                emit()
            }
        }

        override suspend fun updateSiteDetails(
            id: Long,
            url: String,
            name: String,
            category: String,
            faviconUrl: String?,
            faviconBytes: ByteArray?,
            updatedAt: Long
        ) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items[idx] = items[idx].copy(
                    url = url,
                    name = name,
                    category = category,
                    faviconUrl = faviconUrl,
                    faviconBytes = faviconBytes,
                    updatedAt = updatedAt
                )
                emit()
            }
        }

        override suspend fun updateCategory(id: Long, category: String, updatedAt: Long) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items[idx] = items[idx].copy(category = category, updatedAt = updatedAt)
                emit()
            }
        }

        override suspend fun updateSettings(
            id: Long,
            desktopMode: Boolean,
            blockPopups: Boolean,
            keepScreenOn: Boolean,
            useNativePlayer: Boolean,
            blockAds: Boolean,
            updatedAt: Long
        ) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items[idx] = items[idx].copy(
                    desktopMode = desktopMode,
                    blockPopups = blockPopups,
                    keepScreenOn = keepScreenOn,
                    useNativePlayer = useNativePlayer,
                    blockAds = blockAds,
                    updatedAt = updatedAt
                )
                emit()
            }
        }

        override suspend fun updateSortOrder(id: Long, sortOrder: Int, updatedAt: Long) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items[idx] = items[idx].copy(sortOrder = sortOrder, updatedAt = updatedAt)
                emit()
            }
        }

        override suspend fun clearDefaultFlags() {
            for (i in items.indices) {
                items[i] = items[i].copy(isDefault = false)
            }
            emit()
        }

        override suspend fun markAsDefault(id: Long, updatedAt: Long) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items[idx] = items[idx].copy(isDefault = true, updatedAt = updatedAt)
                emit()
            }
        }

        override suspend fun deleteSiteById(id: Long) {
            items.removeAll { it.id == id }
            emit()
        }
    }
}
