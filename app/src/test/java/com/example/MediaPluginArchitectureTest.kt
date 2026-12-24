package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.downloader.detector.VideoDetectionEngine
import com.example.downloader.model.MediaKind
import com.example.downloader.network.HttpDownloadEngine
import com.example.downloader.plugins.ArchiveOrgCrawlerPlugin
import com.example.downloader.plugins.DailymotionCrawlerPlugin
import com.example.downloader.plugins.DashPlugin
import com.example.downloader.plugins.DeclarativeCrawlerPlugin
import com.example.downloader.plugins.DeclarativeCrawlerRule
import com.example.downloader.plugins.DomVideoDetectionPlugin
import com.example.downloader.plugins.GenericMediaPlugin
import com.example.downloader.plugins.HlsPlugin
import com.example.downloader.plugins.MediaPluginRegistry
import com.example.downloader.plugins.NetworkMonitorPlugin
import com.example.downloader.plugins.OpenGraphVideoCrawlerPlugin
import com.example.downloader.plugins.PluginExtractionRequest
import com.example.downloader.plugins.PluginHealthStatus
import com.example.downloader.plugins.PluginUpdateManager
import com.example.downloader.plugins.VimeoCrawlerPlugin
import com.example.downloader.plugins.WikimediaCommonsCrawlerPlugin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaPluginArchitectureTest {

    private lateinit var httpEngine: HttpDownloadEngine
    private lateinit var registry: MediaPluginRegistry
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        httpEngine = HttpDownloadEngine(OkHttpClient())
        registry = MediaPluginRegistry(httpEngine)
    }

    @Test
    fun genericMediaPluginDetectsDirectVideoAndAudioAndSkipsSegments(): Unit = runBlocking {
        val plugin = GenericMediaPlugin()
        assertTrue(plugin.matches(PluginExtractionRequest(url = "https://cdn.example.org/movie.mp4")))
        assertTrue(plugin.matches(PluginExtractionRequest(url = "https://cdn.example.org/song.mp3")))
        assertTrue(plugin.matches(PluginExtractionRequest(url = "https://cdn.example.org/clip.webm")))
        assertFalse(plugin.matches(PluginExtractionRequest(url = "https://cdn.example.org/seg_001.ts")))
        assertFalse(plugin.matches(PluginExtractionRequest(url = "https://cdn.example.org/master.m3u8")))

        val res = plugin.extract(PluginExtractionRequest(url = "https://cdn.example.org/demo_1080p.mkv"), httpEngine)
        assertTrue(res.handled)
        assertEquals(1, res.resources.size)
        assertEquals(MediaKind.DIRECT_VIDEO, res.resources.first().kind)
        assertEquals(1080, res.resources.first().height)
    }

    @Test
    fun networkMonitorPluginHandlesFetchXhrAndWebResourceRequest(): Unit = runBlocking {
        val plugin = NetworkMonitorPlugin()
        val req = PluginExtractionRequest(
            url = "https://cdn.example.org/stream/video.mp4",
            sourceKind = "FETCH"
        )
        assertTrue(plugin.matches(req))
        assertFalse(plugin.matches(req.copy(sourceKind = "HTML5")))

        val res = plugin.extract(req, httpEngine)
        assertTrue(res.handled)
        assertEquals("FETCH", res.resources.first().sourceKind)
        assertEquals("Network Monitor Plugin", res.resources.first().pluginName)
    }

    @Test
    fun domVideoDetectionPluginExtractsVideoSourceLazyAndJsonLdFromHtml(): Unit = runBlocking {
        val plugin = DomVideoDetectionPlugin()
        val html = """
            <html>
              <head>
                <script type="application/ld+json">
                  {"@type":"VideoObject","contentUrl":"https://cdn.example.org/ld_clip.mp4"}
                </script>
              </head>
              <body>
                <video poster="https://cdn.example.org/thumb.jpg">
                  <source src="/media/trailer_720p.mp4" type="video/mp4" />
                </video>
                <video data-video-url="https://cdn.example.org/lazy.webm"></video>
              </body>
            </html>
        """.trimIndent()
        val req = PluginExtractionRequest(
            url = "https://site.example.org/watch",
            pageUrl = "https://site.example.org/watch",
            htmlContent = html,
            title = "Sample Page"
        )
        assertTrue(plugin.matches(req))
        val res = plugin.extract(req, httpEngine)
        assertTrue(res.handled)
        assertEquals(3, res.resources.size)
        assertTrue(res.resources.any { it.url == "https://site.example.org/media/trailer_720p.mp4" })
        assertTrue(res.resources.any { it.url == "https://cdn.example.org/lazy.webm" })
        assertTrue(res.resources.any { it.url == "https://cdn.example.org/ld_clip.mp4" })
    }

    @Test
    fun hlsPluginParsesMasterPlaylistAndFlagsEncryptedStreams(): Unit = runBlocking {
        val plugin = HlsPlugin()
        val masterM3u8 = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080
            high/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720
            med/index.m3u8
        """.trimIndent()
        val res = plugin.extract(
            PluginExtractionRequest(
                url = "https://cdn.example.org/video/master.m3u8",
                manifestContent = masterM3u8,
                title = "HLS Demo"
            ),
            httpEngine
        )
        assertTrue(res.handled)
        assertEquals(2, res.resources.size)
        assertTrue(res.resources.any { it.height == 1080 })
        assertTrue(res.resources.any { it.height == 720 })

        val drmM3u8 = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://fairplay-key"
            #EXTINF:6.0,
            seg1.ts
        """.trimIndent()
        val drmRes = plugin.extract(
            PluginExtractionRequest(
                url = "https://cdn.example.org/protected/master.m3u8",
                manifestContent = drmM3u8
            ),
            httpEngine
        )
        assertTrue(drmRes.resources.single().isDrmProtected)
    }

    @Test
    fun dashPluginParsesRepresentationsAndFlagsContentProtection(): Unit = runBlocking {
        val plugin = DashPlugin()
        val mpdXml = """
            <MPD type="static" mediaPresentationDuration="PT1M30S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" width="1280" height="720" bandwidth="2000000">
                    <BaseURL>video_720p.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                  <Representation id="a1" bandwidth="128000">
                    <BaseURL>audio_en.m4a</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val res = plugin.extract(
            PluginExtractionRequest(url = "https://cdn.example.org/dash/manifest.mpd", manifestContent = mpdXml),
            httpEngine
        )
        assertTrue(res.handled)
        assertEquals(1, res.resources.size)
        assertEquals(720, res.resources.first().height)
        assertEquals(90_000L, res.resources.first().durationMs)
        assertEquals(1, res.resources.first().audioTracks.size)

        val drmMpd = """
            <MPD type="static">
              <Period>
                <AdaptationSet contentType="video">
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                  <Representation id="v1" width="1920" height="1080" bandwidth="5000000" />
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val drmRes = plugin.extract(
            PluginExtractionRequest(url = "https://cdn.example.org/drm/manifest.mpd", manifestContent = drmMpd),
            httpEngine
        )
        assertTrue(drmRes.resources.single().isDrmProtected)
    }

    @Test
    fun archiveOrgCrawlerParsesRealMetadataSchemaAndSkipsPrivateFiles(): Unit = runBlocking {
        val plugin = ArchiveOrgCrawlerPlugin()
        val json = """
            {
              "metadata": {"title": "Public Domain Film"},
              "files": [
                {"name": "film_1080p.mp4", "size": "104857600", "length": "125.5", "height": "1080", "width": "1920"},
                {"name": "film_audio.mp3", "size": "5242880", "length": "125.5"},
                {"name": "secret.mp4", "size": "1000", "private": "true"}
              ]
            }
        """.trimIndent()
        val req = PluginExtractionRequest(
            url = "https://archive.org/details/sample-film",
            manifestContent = json
        )
        assertTrue(plugin.matches(req))
        val res = plugin.extract(req, httpEngine)
        assertTrue(res.handled)
        assertEquals(2, res.resources.size)
        assertTrue(res.resources.none { it.url.contains("secret.mp4") })
        assertEquals(104857600L, res.resources.first().sizeBytes)
        assertEquals(125_500L, res.resources.first().durationMs)
    }

    @Test
    fun wikimediaCommonsCrawlerParsesApiResponse(): Unit = runBlocking {
        val plugin = WikimediaCommonsCrawlerPlugin()
        val json = """
            {
              "query": {
                "pages": {
                  "12345": {
                    "title": "File:Big_Buck_Bunny.webm",
                    "imageinfo": [
                      {"url": "https://upload.wikimedia.org/wikipedia/commons/a/ab/Big_Buck_Bunny.webm", "mime": "video/webm", "width": 1280, "height": 720, "size": 44000000}
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val req = PluginExtractionRequest(
            url = "https://commons.wikimedia.org/wiki/File:Big_Buck_Bunny.webm",
            manifestContent = json
        )
        assertTrue(plugin.matches(req))
        val res = plugin.extract(req, httpEngine)
        assertTrue(res.handled)
        assertEquals(1, res.resources.size)
        assertEquals(44000000L, res.resources.first().sizeBytes)
        assertEquals(720, res.resources.first().height)
    }

    @Test
    fun vimeoAndDailymotionRespectProtectedAndExtractOpenGraphMetadata(): Unit = runBlocking {
        val vimeo = VimeoCrawlerPlugin()
        val dm = DailymotionCrawlerPlugin()
        val ogHtml = """
            <meta property="og:title" content="Sample Talk" />
            <meta property="og:video:secure_url" content="https://cdn.example.org/talk.mp4" />
        """.trimIndent()

        val vRes = vimeo.extract(PluginExtractionRequest(url = "https://vimeo.com/123456", htmlContent = ogHtml), httpEngine)
        assertEquals(1, vRes.resources.size)
        val vLocked = vimeo.extract(PluginExtractionRequest(url = "https://vimeo.com/999", htmlContent = "This video is password protected"), httpEngine)
        assertTrue(vLocked.resources.isEmpty())
        assertNotNull(vLocked.note)

        val dRes = dm.extract(PluginExtractionRequest(url = "https://www.dailymotion.com/video/x9abc", htmlContent = ogHtml), httpEngine)
        assertEquals(1, dRes.resources.size)

        val ogCrawler = OpenGraphVideoCrawlerPlugin()
        val ogRes = ogCrawler.extract(PluginExtractionRequest(url = "https://blog.example.org/post", htmlContent = ogHtml), httpEngine)
        assertEquals(1, ogRes.resources.size)
    }

    @Test
    fun registrySelectsCrawlerFallsBackToGenericAndTracksDiagnostics(): Unit = runBlocking {
        val extracted = registry.extract(
            PluginExtractionRequest(url = "https://unknown-site.example.org/clip.mp4")
        )
        assertEquals(1, extracted.size)
        val diag = registry.diagnosticsSnapshot().first { it.pluginId == "core.generic_media" }
        assertEquals(PluginHealthStatus.MATCHED, diag.status)
        assertEquals(1, diag.extractedCount)

        registry.setPluginEnabled("core.generic_media", false)
        val disabled = registry.diagnosticsSnapshot().first { it.pluginId == "core.generic_media" }
        assertEquals(PluginHealthStatus.DISABLED, disabled.status)
        assertTrue(registry.extract(PluginExtractionRequest(url = "https://unknown-site.example.org/clip2.mp4")).isEmpty())
    }

    @Test
    fun declarativeRulePackUpdatesIndependentlyAndRejectsInvalidSchema(): Unit = runBlocking {
        val updater = PluginUpdateManager(context, registry, httpEngine)
        val validPack = """
            {
              "schemaVersion": 1,
              "packVersion": "2.4.0",
              "rules": [
                {
                  "id": "rule.custom_demo",
                  "name": "Custom Demo Crawler",
                  "version": "2.4.0",
                  "supportedWebsites": "demo-media.example.org",
                  "hostPatterns": ["demo-media\\.example\\.org"],
                  "mediaUrlRegexes": ["(https?://[^\\s\"']+\\.mp4)"]
                }
              ]
            }
        """.trimIndent()
        val ok = updater.importRulePackJson(validPack)
        assertTrue(ok.isSuccess)
        assertEquals("2.4.0", updater.statusFlow.value.packVersion)

        val customPlugin = registry.allPlugins().first { it.id == "rule.custom_demo" } as DeclarativeCrawlerPlugin
        val crawled = customPlugin.extract(
            PluginExtractionRequest(
                url = "https://demo-media.example.org/watch/1",
                htmlContent = """<meta property="og:title" content="Rule Demo"/><a href="https://demo-media.example.org/v/file.mp4">DL</a>"""
            ),
            httpEngine
        )
        assertEquals(1, crawled.resources.size)

        // Reject invalid schema or bad regex
        val bad = updater.importRulePackJson("""{"schemaVersion": 99, "packVersion": "bad", "rules": []}""")
        assertTrue(bad.isFailure)

        // Ingesting into VideoDetectionEngine links seamlessly into LinkGrabber
        val detector = VideoDetectionEngine(httpEngine)
        detector.attachPluginRegistry(registry)
        detector.ingestExtractedResource(crawled.resources.first())
        assertEquals(1, detector.collectionsFlow.value.size)

        updater.resetToBundled()
        assertTrue(updater.statusFlow.value.packVersion.startsWith("bundled-"))
    }
}
