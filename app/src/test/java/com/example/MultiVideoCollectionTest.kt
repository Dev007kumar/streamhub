package com.example

import com.example.downloader.detector.AvailabilityFilter
import com.example.downloader.detector.CollectionSort
import com.example.downloader.detector.DetectionState
import com.example.downloader.detector.FormatFilter
import com.example.downloader.detector.MediaUrlClassifier
import com.example.downloader.detector.VideoAvailability
import com.example.downloader.detector.VideoDetectionEngine
import com.example.downloader.network.HttpDownloadEngine
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultiVideoCollectionTest {

    private lateinit var engine: VideoDetectionEngine

    @Before
    fun setUp() {
        engine = VideoDetectionEngine(HttpDownloadEngine(OkHttpClient()))
    }

    @Test
    fun detectsFiveOrMoreIndependentVideosOnSinglePage() {
        val page = "https://media.example.org/gallery"
        engine.registerCandidate("https://cdn.example.org/videos/clip_alpha.mp4", pageUrl = page, title = "Alpha", height = 1080)
        engine.registerCandidate("https://cdn.example.org/videos/clip_beta.mp4", pageUrl = page, title = "Beta", height = 720)
        engine.registerCandidate("https://cdn.example.org/hls/gamma/master.m3u8", pageUrl = page, title = "Gamma", height = 1080)
        engine.registerCandidate("https://cdn.example.org/videos/clip_delta.webm", pageUrl = page, title = "Delta", height = 720)
        engine.registerCandidate("https://cdn.example.org/dash/epsilon/manifest.mpd", pageUrl = page, title = "Epsilon", height = 1440)
        engine.registerCandidate("https://cdn.example.org/audio/podcast_ep1.mp3", pageUrl = page, title = "Podcast Ep 1")

        val groups = engine.collectionsFlow.value
        assertEquals(6, groups.size)
        assertTrue(groups.all { it.canDownload })
    }

    @Test
    fun groupsMultipleResolutionsAndFormatsOfSameVideo() {
        val page = "https://watch.example.org/movie"
        engine.registerCandidate(
            url = "https://cdn.example.org/movies/documentary_1080p.mp4",
            pageUrl = page,
            title = "Documentary",
            height = 1080,
            durationMs = 120_000L
        )
        engine.registerCandidate(
            url = "https://cdn.example.org/movies/documentary_720p.webm",
            pageUrl = page,
            title = "Documentary",
            height = 720,
            durationMs = 120_000L
        )

        val groups = engine.collectionsFlow.value
        assertEquals(1, groups.size)
        val group = groups.first()
        assertEquals(2, group.variants.size)
        assertEquals(1080, group.bestHeight)
        assertTrue(group.formatDisplay.contains("MP4"))
        assertTrue(group.formatDisplay.contains("WEBM"))
    }

    @Test
    fun doesNotMergeUnrelatedVideosWithGenericFilenames() {
        engine.registerCandidate(
            url = "https://cdn.example.org/a/video.mp4",
            pageUrl = "https://site.example.org/post-1",
            title = "Post 1 Video",
            durationMs = 60_000L
        )
        engine.registerCandidate(
            url = "https://cdn.example.org/b/video.mp4",
            pageUrl = "https://site.example.org/post-2",
            title = "Post 2 Video",
            durationMs = 60_000L
        )
        engine.registerCandidate(
            url = "https://cdn.example.org/a/video.mp4",
            pageUrl = "https://site.example.org/post-1",
            title = "Different duration clip",
            durationMs = 300_000L
        )

        assertEquals(3, engine.collectionsFlow.value.size)
    }

    @Test
    fun filtersOutIndividualHlsAndDashSegments() {
        val page = "https://stream.example.org/live"
        assertNull(engine.registerCandidate("https://cdn.example.org/hls/seg_001.ts", pageUrl = page))
        assertNull(engine.registerCandidate("https://cdn.example.org/dash/chunk_042.m4s", pageUrl = page))
        assertNull(engine.registerCandidate("https://cdn.example.org/dash/init.mp4", pageUrl = page))
        assertNull(engine.registerCandidate("https://cdn.example.org/hls/segment.mp4?byterange=0-1000", pageUrl = page))
        assertTrue(MediaUrlClassifier.isStreamSegment("https://cdn.example.org/v/frag_12.m4s"))
        assertFalse(MediaUrlClassifier.isStreamSegment("https://cdn.example.org/v/master.m3u8"))
        assertEquals(0, engine.collectionsFlow.value.size)
    }

    @Test
    fun marksDrmProtectedStreamsAsNonDownloadable() {
        val page = "https://drm.example.org/watch"
        val res = engine.registerCandidate(
            url = "https://cdn.example.org/widevine/movie.mpd",
            pageUrl = page,
            title = "Encrypted Movie"
        )
        assertNotNull(res)
        val group = engine.collectionsFlow.value.single()
        assertEquals(VideoAvailability.DRM_PROTECTED, group.availability)
        assertFalse(group.canDownload)
        assertNotNull(group.drmReason)
    }

    @Test
    fun marksEmeDrmHintAsProtected() {
        engine.registerCandidate(
            url = "https://cdn.example.org/protected/stream.m3u8",
            pageUrl = "https://drm.example.org/player",
            title = "EME Video",
            isDrmHint = true
        )
        val group = engine.collectionsFlow.value.single()
        assertEquals(VideoAvailability.DRM_PROTECTED, group.availability)
        assertFalse(group.canDownload)
    }

    @Test
    fun filterAndSortSupportsSearchFormatAvailabilityAndSortModes() {
        val pageA = "https://a.example.org/page"
        val pageB = "https://b.example.org/page"
        engine.registerCandidate("https://cdn.example.org/alpha.mp4", pageUrl = pageA, title = "Alpha 480", height = 480, durationMs = 300_000L)
        engine.registerCandidate("https://cdn.example.org/beta.webm", pageUrl = pageA, title = "Beta 1080", height = 1080, durationMs = 60_000L)
        engine.registerCandidate("https://cdn.example.org/hls/gamma.m3u8", pageUrl = pageB, title = "Gamma HLS", height = 720, durationMs = 180_000L)
        engine.registerCandidate("https://cdn.example.org/widevine/locked.mpd", pageUrl = pageA, title = "Locked DRM")

        val all = engine.collectionsFlow.value

        val webmOnly = engine.filterAndSort(all, null, "", FormatFilter.WEBM, AvailabilityFilter.ALL, CollectionSort.NEWEST)
        assertEquals(1, webmOnly.size)
        assertEquals("Beta 1080", webmOnly.first().title)

        val hlsOnly = engine.filterAndSort(all, null, "", FormatFilter.HLS, AvailabilityFilter.ALL, CollectionSort.NEWEST)
        assertEquals(1, hlsOnly.size)
        assertEquals("Gamma HLS", hlsOnly.first().title)

        val restricted = engine.filterAndSort(all, null, "", FormatFilter.ALL, AvailabilityFilter.RESTRICTED, CollectionSort.NEWEST)
        assertEquals(1, restricted.size)
        assertEquals("Locked DRM", restricted.first().title)

        val pageAOnly = engine.filterAndSort(all, pageA, "", FormatFilter.ALL, AvailabilityFilter.DOWNLOADABLE, CollectionSort.RESOLUTION)
        assertEquals(2, pageAOnly.size)
        assertEquals("Beta 1080", pageAOnly.first().title)

        val byDuration = engine.filterAndSort(all, null, "", FormatFilter.ALL, AvailabilityFilter.DOWNLOADABLE, CollectionSort.DURATION)
        assertEquals("Alpha 480", byDuration.first().title)

        val bySearch = engine.filterAndSort(all, null, "gamma", FormatFilter.ALL, AvailabilityFilter.ALL, CollectionSort.NEWEST)
        assertEquals(1, bySearch.size)
        assertEquals("Gamma HLS", bySearch.first().title)
    }

    @Test
    fun pauseAndDisableStopIngestionUntilResumed() {
        val page = "https://site.example.org"
        engine.registerCandidate("https://cdn.example.org/first.mp4", pageUrl = page, title = "First")
        assertEquals(1, engine.collectionsFlow.value.size)

        engine.pauseMonitoring()
        assertEquals(DetectionState.PAUSED, engine.detectionState.value)
        assertNull(engine.registerCandidate("https://cdn.example.org/second.mp4", pageUrl = page, title = "Second"))
        assertEquals(1, engine.collectionsFlow.value.size)

        engine.setEnabled(false)
        assertEquals(DetectionState.DISABLED, engine.detectionState.value)
        assertNull(engine.registerCandidate("https://cdn.example.org/third.mp4", pageUrl = page, title = "Third"))
        assertEquals(1, engine.collectionsFlow.value.size)

        engine.resumeMonitoring()
        assertEquals(DetectionState.ACTIVE, engine.detectionState.value)
        assertNotNull(engine.registerCandidate("https://cdn.example.org/fourth.mp4", pageUrl = page, title = "Fourth"))
        assertEquals(2, engine.collectionsFlow.value.size)
    }

    @Test
    fun selectionRemoveSelectedAndClearForPageWorkCorrectly() {
        val page1 = "https://one.example.org/v"
        val page2 = "https://two.example.org/v"
        engine.registerCandidate("https://cdn.example.org/v1.mp4", pageUrl = page1, title = "V1")
        engine.registerCandidate("https://cdn.example.org/v2.mp4", pageUrl = page1, title = "V2")
        engine.registerCandidate("https://cdn.example.org/v3.mp4", pageUrl = page2, title = "V3")

        val v1Id = engine.collectionsFlow.value.first { it.title == "V1" }.id
        engine.toggleSelect(v1Id)
        assertTrue(engine.collectionsFlow.value.first { it.id == v1Id }.isSelected)

        engine.removeSelected()
        assertEquals(2, engine.collectionsFlow.value.size)

        engine.clearForPage(page1)
        val remaining = engine.collectionsFlow.value
        assertEquals(1, remaining.size)
        assertEquals("V3", remaining.first().title)
    }

    @Test
    fun sortsDetectedVideosFromMaxToMinSizeWithUnknownLast() {
        val page = "https://sizes.example.org"
        engine.registerCandidate("https://cdn.example.org/small.mp4", pageUrl = page, title = "Small 5MB", height = 480)
        engine.registerCandidate("https://cdn.example.org/large.mp4", pageUrl = page, title = "Large 500MB", height = 1080)
        engine.registerCandidate("https://cdn.example.org/unknown.mp4", pageUrl = page, title = "Unknown Size", height = 720)
        engine.registerCandidate("https://cdn.example.org/medium.mp4", pageUrl = page, title = "Medium 50MB", height = 720)

        val groups = engine.collectionsFlow.value.map { g ->
            val sz = when (g.title) {
                "Small 5MB" -> 5L * 1024 * 1024
                "Medium 50MB" -> 50L * 1024 * 1024
                "Large 500MB" -> 500L * 1024 * 1024
                else -> -1L
            }
            g.copy(variants = g.variants.map { it.copy(sizeBytes = sz) })
        }

        val sorted = engine.filterAndSort(
            groups = groups,
            pageUrlFilter = null,
            searchQuery = "",
            formatFilter = FormatFilter.ALL,
            availabilityFilter = AvailabilityFilter.ALL,
            sort = CollectionSort.SIZE_DESC
        )

        assertEquals(
            listOf("Large 500MB", "Medium 50MB", "Small 5MB", "Unknown Size"),
            sorted.map { it.title }
        )
    }

    @Test
    fun ignoresLowKbFilesOnRegistrationAndKeepsUnknownAndLargeFiles() {
        val page = "https://filter.example.org/watch"
        val tinyMp4 = engine.registerCandidate(
            url = "https://cdn.example.org/tiny_ad.mp4",
            pageUrl = page,
            title = "Tiny Ad",
            knownSizeBytes = 20L * 1024L
        )
        val justBelowThreshold = engine.registerCandidate(
            url = "https://cdn.example.org/small_ping.mp3",
            pageUrl = page,
            title = "Small Ping",
            knownSizeBytes = VideoDetectionEngine.DEFAULT_MIN_MEDIA_SIZE_BYTES - 1L
        )
        val atThreshold = engine.registerCandidate(
            url = "https://cdn.example.org/boundary_clip.mp4",
            pageUrl = page,
            title = "Boundary Clip",
            knownSizeBytes = VideoDetectionEngine.DEFAULT_MIN_MEDIA_SIZE_BYTES
        )
        val largeVideo = engine.registerCandidate(
            url = "https://cdn.example.org/full_video.mp4",
            pageUrl = page,
            title = "Full Video",
            knownSizeBytes = 5L * 1024L * 1024L
        )
        val unknownHls = engine.registerCandidate(
            url = "https://cdn.example.org/stream/master.m3u8",
            pageUrl = page,
            title = "Unknown HLS"
        )

        assertNull(tinyMp4)
        assertNull(justBelowThreshold)
        assertNotNull(atThreshold)
        assertNotNull(largeVideo)
        assertNotNull(unknownHls)

        assertEquals(3, engine.collectionsFlow.value.size)
        assertEquals(3, engine.detectedFlow.value.size)
        assertEquals(3, engine.countForPage(page))
        assertEquals(
            setOf("Boundary Clip", "Full Video", "Unknown HLS"),
            engine.collectionsFlow.value.map { it.title }.toSet()
        )
        assertEquals(
            5L * 1024L * 1024L,
            engine.detectedFlow.value.first { it.title == "Full Video" }.sizeBytes
        )
    }

    @Test
    fun filterAndSortAndStatsExcludeLowKbGroupsAndVariants() {
        val page = "https://filter.example.org/list"
        engine.registerCandidate("https://cdn.example.org/a.mp4", pageUrl = page, title = "Tiny Only")
        engine.registerCandidate("https://cdn.example.org/b.mp4", pageUrl = page, title = "Real Video")
        engine.registerCandidate("https://cdn.example.org/c.mp4", pageUrl = page, title = "Unknown Size")

        val crafted = engine.collectionsFlow.value.map { g ->
            when (g.title) {
                "Tiny Only" -> g.copy(variants = g.variants.map { it.copy(sizeBytes = 42L * 1024L) })
                "Real Video" -> g.copy(
                    variants = listOf(
                        g.variants.first().copy(sizeBytes = 10L * 1024L, normalizedUrl = "tiny-variant"),
                        g.variants.first().copy(sizeBytes = 4L * 1024L * 1024L, normalizedUrl = "real-variant")
                    )
                )
                else -> g
            }
        }

        val stats = engine.statsForGroups(crafted, emptySet())
        assertEquals(2, stats.totalDetected)
        assertEquals(2, stats.downloadableCount)

        val visible = engine.filterAndSort(
            groups = crafted,
            pageUrlFilter = null,
            searchQuery = "",
            formatFilter = FormatFilter.ALL,
            availabilityFilter = AvailabilityFilter.ALL,
            sort = CollectionSort.SIZE_DESC
        )
        assertEquals(listOf("Real Video", "Unknown Size"), visible.map { it.title })
        assertEquals(1, visible.first { it.title == "Real Video" }.variants.size)
        assertEquals(4L * 1024L * 1024L, visible.first { it.title == "Real Video" }.bestSizeBytes)
    }

    @Test
    fun validateAndEnrichGroupRemovesProbedLowKbFileAndKeepsLargeFile() = kotlinx.coroutines.runBlocking {
        val stubClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val length = if (url.contains("tiny_clip")) (48L * 1024L) else (2L * 1024L * 1024L)
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "video/mp4")
                    .header("Content-Length", length.toString())
                    .header("Accept-Ranges", "bytes")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            .build()
        val probingEngine = VideoDetectionEngine(HttpDownloadEngine(stubClient), autoProbeSize = false)
        val page = "https://probe.example.org/watch"

        probingEngine.registerCandidate("https://probe.example.org/tiny_clip.mp4", pageUrl = page, title = "Tiny Clip")
        probingEngine.registerCandidate("https://probe.example.org/big_clip.mp4", pageUrl = page, title = "Big Clip")

        val tinyId = probingEngine.collectionsFlow.value.first { it.title == "Tiny Clip" }.id
        val bigId = probingEngine.collectionsFlow.value.first { it.title == "Big Clip" }.id

        val tinyResult = probingEngine.validateAndEnrichGroup(tinyId)
        val bigResult = probingEngine.validateAndEnrichGroup(bigId)

        assertNull(tinyResult)
        assertNotNull(bigResult)
        assertEquals(2L * 1024L * 1024L, bigResult!!.bestSizeBytes)
        assertEquals(listOf("Big Clip"), probingEngine.collectionsFlow.value.map { it.title })
        assertEquals(1, probingEngine.countForPage(page))
    }

    @Test
    fun autoSizeProbeRemovesLowKbFileInBackground() {
        val probed = java.util.concurrent.CountDownLatch(2)
        val stubClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val length = if (url.contains("tiny_auto")) (16L * 1024L) else (3L * 1024L * 1024L)
                probed.countDown()
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "video/mp4")
                    .header("Content-Length", length.toString())
                    .header("Accept-Ranges", "bytes")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            .build()
        val autoEngine = VideoDetectionEngine(HttpDownloadEngine(stubClient))
        val page = "https://auto.example.org/watch"

        autoEngine.registerCandidate("https://auto.example.org/tiny_auto.mp4", pageUrl = page, title = "Tiny Auto")
        autoEngine.registerCandidate("https://auto.example.org/big_auto.mp4", pageUrl = page, title = "Big Auto")

        assertTrue(probed.await(3, java.util.concurrent.TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 2000L
        while (System.currentTimeMillis() < deadline) {
            val current = autoEngine.collectionsFlow.value
            if (current.size == 1 && current.single().bestSizeBytes == 3L * 1024L * 1024L) {
                break
            }
            Thread.sleep(20L)
        }
        assertEquals(listOf("Big Auto"), autoEngine.collectionsFlow.value.map { it.title })
        assertEquals(3L * 1024L * 1024L, autoEngine.collectionsFlow.value.single().bestSizeBytes)
    }
}
