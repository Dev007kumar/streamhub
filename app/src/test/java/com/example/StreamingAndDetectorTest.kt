package com.example

import com.example.downloader.detector.VideoDetectionEngine
import com.example.downloader.model.MediaKind
import com.example.downloader.streaming.DashParser
import com.example.downloader.streaming.HlsParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StreamingAndDetectorTest {

    @Test
    fun hlsParserReadsMasterVariantsAndAudioRenditions() {
        val m3u8 = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",LANGUAGE="en",URI="audio_en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,AUDIO="aud"
            360p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080,AUDIO="aud"
            1080p/index.m3u8
        """.trimIndent()

        val pl = HlsParser.parse(m3u8, "https://cdn.example.com/live/master.m3u8")
        assertTrue(pl.isMaster)
        assertFalse(pl.isEncryptedOrDrm)
        assertEquals(2, pl.variants.size)
        assertEquals(1080, pl.variants.first().height)
        assertEquals("https://cdn.example.com/live/1080p/index.m3u8", pl.variants.first().url)
        assertEquals(1, pl.audioTracks.size)
        assertEquals("https://cdn.example.com/live/audio_en.m3u8", pl.audioTracks.first().url)
    }

    @Test
    fun hlsParserFlagsEncryptedAndDrmPlaylists() {
        val encrypted = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://license.example.com/key",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXTINF:4.0,
            seg1.ts
        """.trimIndent()

        val pl = HlsParser.parse(encrypted, "https://cdn.example.com/vod/index.m3u8")
        assertTrue(pl.isEncryptedOrDrm)
        assertTrue(pl.drmReason?.contains("FairPlay", ignoreCase = true) == true)
    }

    @Test
    fun hlsParserReadsMediaSegmentsAndFmp4Init() {
        val media = """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:6.0,
            seg0.m4s
            #EXTINF:6.0,
            seg1.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val pl = HlsParser.parse(media, "https://cdn.example.com/vod/media.m3u8")
        assertFalse(pl.isMaster)
        assertTrue(pl.isFmp4)
        assertEquals("https://cdn.example.com/vod/init.mp4", pl.initSegmentUrl)
        assertEquals(2, pl.segments.size)
        assertEquals(12.0, pl.totalDurationSec, 0.01)
    }

    @Test
    fun dashParserReadsRepresentationsAndDetectsDrm() {
        val mpd = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD type="static" mediaPresentationDuration="PT12S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate initialization="init_${'$'}RepresentationID${'$'}.mp4" media="seg_${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.m4s" timescale="1" duration="6" startNumber="1"/>
                  <Representation id="v720" width="1280" height="720" bandwidth="2500000"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                  <SegmentTemplate initialization="init_a.mp4" media="seg_a_${'$'}Number${'$'}.m4s" timescale="1" duration="6" startNumber="1"/>
                  <Representation id="a128" bandwidth="128000"/>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val manifest = DashParser.parse(mpd, "https://cdn.example.com/dash/stream.mpd")
        assertFalse(manifest.isDrmProtected)
        assertEquals(12.0, manifest.durationSec, 0.01)
        assertEquals(1, manifest.videoRepresentations.size)
        assertEquals(720, manifest.videoRepresentations.first().track.height)
        assertEquals(2, manifest.videoRepresentations.first().segmentUrls.size)
        assertEquals(1, manifest.audioRepresentations.size)

        val drmMpd = """
            <MPD type="static">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                  <Representation id="v1" width="1920" height="1080" bandwidth="4000000"/>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val drmManifest = DashParser.parse(drmMpd, "https://cdn.example.com/drm/stream.mpd")
        assertTrue(drmManifest.isDrmProtected)
        assertTrue(drmManifest.drmReason?.contains("Widevine", ignoreCase = true) == true)
    }

    @Test
    fun videoDetectionEngineClassifiesAllFiveMediaCategories() {
        assertEquals(MediaKind.DIRECT_VIDEO, VideoDetectionEngine.classify("https://example.com/movie.mp4"))
        assertEquals(MediaKind.HLS_STREAM, VideoDetectionEngine.classify("https://example.com/master.m3u8?token=abc"))
        assertEquals(MediaKind.DASH_STREAM, VideoDetectionEngine.classify("https://example.com/manifest.mpd"))
        assertEquals(MediaKind.AUDIO_FILE, VideoDetectionEngine.classify("https://example.com/song.flac"))
        assertEquals(MediaKind.UNSUPPORTED_OR_DRM, VideoDetectionEngine.classify("blob:https://example.com/1234"))
        assertEquals(MediaKind.UNSUPPORTED_OR_DRM, VideoDetectionEngine.classify("https://example.com/widevine/license"))
        assertEquals(MediaKind.UNSUPPORTED_OR_DRM, VideoDetectionEngine.classify("https://example.com/video.mp4", isDrmHint = true))
        assertNull(VideoDetectionEngine.classify("https://example.com/logo.png"))
        assertNull(VideoDetectionEngine.classify("https://example.com/app.js"))
    }
}
