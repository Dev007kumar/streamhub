package com.example

import com.example.player.MediaFormatHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFormatHelperTest {

    @Test
    fun `all requested media extensions are recognized`() {
        val required = listOf(
            "mp3", "aac", "m4a", "flac", "ogg", "opus", "wav", "wma", "alac", "ape",
            "mp4", "mkv", "webm", "avi", "mov", "wmv", "flv", "ts", "3gp", "m3u8", "mpd"
        )
        required.forEach { ext ->
            assertTrue(
                "Expected .$ext to be supported",
                MediaFormatHelper.isSupportedMediaExtension("https://cdn.example.com/media/item.$ext?token=123")
            )
            assertNotNull(
                "Expected MIME type for .$ext",
                MediaFormatHelper.inferMimeType("https://cdn.example.com/media/item.$ext")
            )
        }
    }

    @Test
    fun `subtitle mime types match srt and vtt`() {
        assertEquals("application/x-subrip", MediaFormatHelper.inferSubtitleMimeType("movie.srt"))
        assertEquals("text/vtt", MediaFormatHelper.inferSubtitleMimeType("captions.vtt"))
    }

    @Test
    fun `bridge url sanitizer rejects unsafe schemes`() {
        assertNull(MediaFormatHelper.sanitizeHttpUrl("javascript:alert(1)"))
        assertNull(MediaFormatHelper.sanitizeHttpUrl("file:///etc/passwd"))
        assertEquals(
            "https://cdn.example.com/stream.m3u8",
            MediaFormatHelper.sanitizeHttpUrl("  https://cdn.example.com/stream.m3u8  ")
        )
    }
}
