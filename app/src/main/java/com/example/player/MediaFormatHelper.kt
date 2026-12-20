package com.example.player

import androidx.media3.common.MimeTypes
import java.net.URI

/**
 * Utility covering all supported audio, video, streaming, and subtitle formats for SiteHub's
 * native Media3 ExoPlayer + FFmpeg player.
 */
object MediaFormatHelper {

    val SUPPORTED_AUDIO_EXTENSIONS = setOf(
        "mp3", "aac", "m4a", "flac", "ogg", "opus", "wav", "wma", "alac", "ape"
    )

    val SUPPORTED_VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "webm", "avi", "mov", "wmv", "flv", "ts", "3gp"
    )

    val SUPPORTED_STREAM_EXTENSIONS = setOf(
        "m3u8", "mpd"
    )

    val ALL_MEDIA_EXTENSIONS =
        SUPPORTED_AUDIO_EXTENSIONS + SUPPORTED_VIDEO_EXTENSIONS + SUPPORTED_STREAM_EXTENSIONS

    val SUBTITLE_EXTENSIONS = setOf("srt", "vtt")

    val SAF_MEDIA_MIME_TYPES = arrayOf(
        "video/*",
        "audio/*",
        "application/x-mpegURL",
        "application/vnd.apple.mpegurl",
        "application/dash+xml",
        "application/octet-stream"
    )

    val SAF_SUBTITLE_MIME_TYPES = arrayOf(
        "application/x-subrip",
        "text/vtt",
        "text/plain",
        "*/*"
    )

    fun extensionOf(urlOrName: String): String {
        val clean = urlOrName.substringBefore('#').substringBefore('?')
        val lastSegment = clean.substringAfterLast('/')
        return lastSegment.substringAfterLast('.', "").lowercase()
    }

    fun isSupportedMediaExtension(urlOrName: String): Boolean {
        val ext = extensionOf(urlOrName)
        return ext.isNotEmpty() && ext in ALL_MEDIA_EXTENSIONS
    }

    fun inferMimeType(urlOrName: String, fallbackMime: String? = null): String? {
        return when (extensionOf(urlOrName)) {
            "m3u8" -> MimeTypes.APPLICATION_M3U8
            "mpd" -> MimeTypes.APPLICATION_MPD
            "mp4" -> MimeTypes.VIDEO_MP4
            "mkv" -> MimeTypes.VIDEO_MATROSKA
            "webm" -> MimeTypes.VIDEO_WEBM
            "3gp" -> MimeTypes.VIDEO_H263
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "wmv" -> "video/x-ms-wmv"
            "flv" -> "video/x-flv"
            "ts" -> MimeTypes.VIDEO_MP2T
            "mp3" -> MimeTypes.AUDIO_MPEG
            "aac" -> MimeTypes.AUDIO_AAC
            "m4a" -> MimeTypes.AUDIO_MP4
            "flac" -> MimeTypes.AUDIO_FLAC
            "ogg" -> MimeTypes.AUDIO_OGG
            "opus" -> MimeTypes.AUDIO_OPUS
            "wav" -> MimeTypes.AUDIO_WAV
            "wma" -> "audio/x-ms-wma"
            "alac" -> MimeTypes.AUDIO_ALAC
            "ape" -> "audio/x-ape"
            else -> fallbackMime?.takeIf { it.isNotBlank() }
        }
    }

    fun inferSubtitleMimeType(urlOrName: String): String {
        return when (extensionOf(urlOrName)) {
            "vtt" -> MimeTypes.TEXT_VTT
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    /**
     * Strictly validates media or artwork URLs passed from the web-to-native JS bridge.
     */
    fun sanitizeHttpUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase()
            if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) {
                trimmed
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun sanitizeTitle(raw: String?, fallbackUrl: String): String {
        val cleaned = raw?.trim()?.take(160)
        if (!cleaned.isNullOrBlank()) return cleaned
        return fallbackUrl
            .substringBefore('#')
            .substringBefore('?')
            .substringAfterLast('/')
            .ifBlank { "SiteHub Media" }
    }
}
