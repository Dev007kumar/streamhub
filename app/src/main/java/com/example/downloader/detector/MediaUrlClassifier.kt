package com.example.downloader.detector

import com.example.downloader.model.MediaKind
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Classifies, normalizes, filters segments, and computes smart grouping keys for media URLs
 * without merging unrelated videos that happen to share generic filenames.
 */
object MediaUrlClassifier {

    private val VIDEO_EXTS = setOf("mp4", "webm", "mkv", "m4v", "mov", "avi", "flv", "wmv", "3gp")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "wma", "alac")
    private val SEGMENT_EXTS = setOf("ts", "m2ts", "m4s", "cmfv", "cmfa", "fmp4", "aacp")
    private val IGNORED_EXTS = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "svg", "ico",
        "css", "js", "mjs", "map", "woff", "woff2", "ttf", "otf",
        "json", "xml", "html", "htm", "txt", "vtt", "srt", "wasm"
    )
    private val TRACKING_PARAMS = setOf(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
        "fbclid", "gclid", "mc_cid", "mc_eid", "ref", "_ga", "t", "start", "ts"
    )
    private val DRM_KEYWORDS = listOf(
        "widevine", "playready", "fairplay", "/drm/", "license", "cenc", "encrypted_media", "getlicense", "pssh"
    )
    private val SEGMENT_PATH_REGEX = Regex(
        """(?i)(?:^|/)(?:seg|segment|chunk|frag|fragment|part|init|media_?\d+)[-_]?\d{1,6}(?:\.(?:m4s|ts|mp4|aac|m4a|webm))?(?:\?|$)"""
    )
    private val RESOLUTION_TOKEN_REGEX = Regex(
        """(?i)[-_.\s/](?:2160p?|1440p?|1080p?|720p?|540p?|480p?|360p?|240p?|144p?|4k|hd|sd|uhd|fhd|\d{3,4}x\d{3,4})(?=[-_.\s/]|$)"""
    )
    private val GENERIC_FILENAMES = setOf(
        "video", "index", "master", "playlist", "manifest", "stream", "media", "file", "watch", "play", "source", "default", "output"
    )

    fun extensionOf(url: String): String {
        val clean = url.substringBefore('#').substringBefore('?')
        val last = clean.substringAfterLast('/')
        return if (last.contains('.')) last.substringAfterLast('.').lowercase(Locale.US) else ""
    }

    /**
     * Returns true when a URL is almost certainly an individual HLS/DASH/fMP4 segment or init chunk
     * rather than a standalone playable video asset.
     */
    fun isStreamSegment(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        val ext = extensionOf(lower)
        if (ext in SEGMENT_EXTS) return true
        val pathOnly = lower.substringBefore('?').substringBefore('#')
        if (pathOnly.endsWith("init.mp4") || pathOnly.endsWith("/init") || pathOnly.contains("/init-")) return true
        if (lower.contains("byterange=") || lower.contains("bytestart=") || lower.contains("byteend=")) return true
        if (SEGMENT_PATH_REGEX.containsMatchIn(pathOnly)) {
            // Do not falsely discard full .mp4 files named "part1.mp4" unless paired with segment cues
            if (ext == "mp4" && !lower.contains("hls") && !lower.contains("dash") && !lower.contains("frag")) {
                return pathOnly.contains("/seg") || pathOnly.contains("/chunk")
            }
            return true
        }
        return false
    }

    fun normalizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return runCatching {
            val uri = URI(trimmed)
            val scheme = (uri.scheme ?: "https").lowercase(Locale.US)
            val host = (uri.host ?: "").lowercase(Locale.US)
            val port = if ((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80) || uri.port <= 0) {
                ""
            } else {
                ":${uri.port}"
            }
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val filteredQuery = uri.rawQuery?.split('&')
                ?.filter { pair ->
                    val key = pair.substringBefore('=').lowercase(Locale.US)
                    key.isNotEmpty() && key !in TRACKING_PARAMS
                }
                ?.sorted()
                ?.joinToString("&")
                ?.takeIf { it.isNotEmpty() }
            if (filteredQuery != null) "$scheme://$host$port$path?$filteredQuery" else "$scheme://$host$port$path"
        }.getOrDefault(trimmed.substringBefore('#'))
    }

    fun classify(url: String, mimeType: String? = null, isDrmHint: Boolean = false): MediaKind? {
        val lower = url.trim().lowercase(Locale.US)
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()

        if (isDrmHint || lower.startsWith("blob:") || lower.startsWith("data:video") || lower.startsWith("data:audio")) {
            return MediaKind.UNSUPPORTED_OR_DRM
        }
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null

        val ext = extensionOf(lower)
        if (ext in IGNORED_EXTS && !mime.startsWith("video/") && !mime.startsWith("audio/")) return null

        if (DRM_KEYWORDS.any { lower.contains(it) }) {
            return MediaKind.UNSUPPORTED_OR_DRM
        }

        // Skip raw media segments so HLS/DASH chunks never spam the collection
        if (isStreamSegment(lower) && ext != "m3u8" && ext != "mpd") {
            return null
        }

        return when {
            ext == "m3u8" || mime == "application/x-mpegurl" || mime == "application/vnd.apple.mpegurl" ||
                lower.contains(".m3u8?") -> MediaKind.HLS_STREAM
            ext == "mpd" || mime == "application/dash+xml" || lower.contains(".mpd?") -> MediaKind.DASH_STREAM
            ext in AUDIO_EXTS || mime.startsWith("audio/") -> MediaKind.AUDIO_FILE
            ext in VIDEO_EXTS || mime.startsWith("video/") ||
                lower.contains("mime=video") || lower.contains("format=mp4") -> MediaKind.DIRECT_VIDEO
            else -> null
        }
    }

    fun formatLabel(url: String, mimeType: String?, kind: MediaKind): String {
        val ext = extensionOf(url).uppercase(Locale.US)
        return when (kind) {
            MediaKind.HLS_STREAM -> "HLS"
            MediaKind.DASH_STREAM -> "DASH"
            MediaKind.UNSUPPORTED_OR_DRM -> if (url.startsWith("blob:", true)) "BLOB" else "DRM"
            MediaKind.AUDIO_FILE -> when {
                ext in AUDIO_EXTS.map { it.uppercase(Locale.US) } -> ext
                mimeType?.contains("mpeg", true) == true -> "MP3"
                mimeType?.contains("mp4", true) == true -> "M4A"
                mimeType?.contains("flac", true) == true -> "FLAC"
                mimeType?.contains("opus", true) == true -> "OPUS"
                else -> "AUDIO"
            }
            MediaKind.DIRECT_VIDEO -> when {
                ext in VIDEO_EXTS.map { it.uppercase(Locale.US) } -> ext
                mimeType?.contains("webm", true) == true -> "WebM"
                mimeType?.contains("matroska", true) == true -> "MKV"
                else -> "MP4"
            }
        }
    }

    fun detectDrmReason(url: String, mimeType: String?): String {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.startsWith("blob:") -> "MediaSource/blob stream — wait for manifest URL or unsupported"
            lower.contains("widevine") -> "DRM-protected (Widevine)"
            lower.contains("playready") -> "DRM-protected (PlayReady)"
            lower.contains("fairplay") -> "DRM-protected (FairPlay)"
            mimeType?.contains("drm", true) == true -> "DRM-protected media"
            else -> "Protected or unsupported media stream"
        }
    }

    fun requiresAuthHint(url: String, cookies: String?): Boolean {
        val lower = url.lowercase(Locale.US)
        val hasSignedParam = lower.contains("token=") || lower.contains("signature=") ||
            lower.contains("policy=") || lower.contains("key-pair-id=")
        return hasSignedParam && !cookies.isNullOrBlank()
    }

    /**
     * Computes a collision-resistant smart grouping key so multiple resolutions/formats of the
     * SAME video group together (`clip_1080p.mp4` + `clip_720p.webm`), while unrelated videos
     * (even with generic names like `video.mp4` in different folders/pages/durations) stay distinct!
     */
    fun computeGroupKey(
        url: String,
        pageUrl: String,
        title: String,
        durationMs: Long,
        kind: MediaKind
    ): String {
        val normalized = normalizeUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
        val host = uri?.host.orEmpty().lowercase(Locale.US)
        val rawPath = runCatching { URLDecoder.decode(uri?.path.orEmpty(), "UTF-8") }.getOrDefault(uri?.path.orEmpty())
        val dir = rawPath.substringBeforeLast('/', "").lowercase(Locale.US)
        val baseFile = rawPath.substringAfterLast('/').substringBeforeLast('.', "").lowercase(Locale.US)

        // Strip resolution suffixes (e.g., _1080p, -720, /4k) so variants of the same file group
        val stem = RESOLUTION_TOKEN_REGEX.replace(baseFile, "").trim('-', '_', '.', ' ')
        val cleanedDir = RESOLUTION_TOKEN_REGEX.replace(dir, "").trimEnd('/')

        val isGeneric = stem.isBlank() || stem in GENERIC_FILENAMES
        val durationBucket = if (durationMs > 0L) (durationMs / 2000L).toString() else ""
        val pageNorm = pageUrl.substringBefore('#').substringBefore('?').lowercase(Locale.US)

        return if (isGeneric) {
            // For generic names like `index.m3u8` or `video.mp4`, include full directory + host
            // so separate videos on the same site NEVER accidentally collapse together.
            val dirSig = "$host$cleanedDir/$stem"
            if (kind == MediaKind.HLS_STREAM || kind == MediaKind.DASH_STREAM) {
                "stream:$dirSig"
            } else {
                "generic:$dirSig|dur:$durationBucket|page:$pageNorm"
            }
        } else {
            // Distinct media name + parent dir (without resolution token) safely groups 1080p/720p/WebM
            val titleHint = if (title.isNotBlank() && !title.contains('.')) title.take(40).lowercase(Locale.US) else ""
            "named:$host$cleanedDir/$stem|dur:$durationBucket|t:${if (dir.isEmpty()) titleHint else ""}"
        }
    }

    fun inferResolutionFromUrl(url: String): Int {
        val m = Regex("""(?i)(?:^|[-_.\s/])(2160|1440|1080|720|540|480|360|240)p?(?:$|[-_.\s/?&])""").find(url)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }
}
