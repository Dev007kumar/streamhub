package com.example.downloader.streaming

import com.example.downloader.model.MediaTrack
import com.example.downloader.model.SubtitleTrack
import java.net.URI

data class HlsSegment(
    val index: Int,
    val url: String,
    val durationSec: Double,
    val byteRangeLength: Long? = null,
    val byteRangeOffset: Long? = null
)

data class HlsPlaylist(
    val url: String,
    val isMaster: Boolean,
    val variants: List<MediaTrack> = emptyList(),
    val audioTracks: List<MediaTrack> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val segments: List<HlsSegment> = emptyList(),
    val initSegmentUrl: String? = null,
    val totalDurationSec: Double = 0.0,
    val isEncryptedOrDrm: Boolean = false,
    val drmReason: String? = null,
    val isFmp4: Boolean = false
)

/**
 * RFC 8216 HLS (.m3u8) master & media playlist parser.
 * Detects resolutions, bitrates, audio/subtitle renditions, init segments, byte ranges,
 * and strictly refuses to bypass DRM or encrypted access-controlled playlists.
 */
object HlsParser {

    fun parse(content: String, baseUrl: String): HlsPlaylist {
        val lines = content.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (lines.isEmpty() || !lines.first().startsWith("#EXTM3U")) {
            throw IllegalArgumentException("Not a valid HLS (#EXTM3U) playlist")
        }

        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF:") || it.startsWith("#EXT-X-MEDIA:") }
        return if (isMaster) parseMaster(lines, baseUrl) else parseMedia(lines, baseUrl)
    }

    private fun parseMaster(lines: List<String>, baseUrl: String): HlsPlaylist {
        val variants = mutableListOf<MediaTrack>()
        val audioTracks = mutableListOf<MediaTrack>()
        val subtitleTracks = mutableListOf<SubtitleTrack>()
        var drmReason: String? = null

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith("#EXT-X-SESSION-KEY:") -> {
                    checkEncryptionTag(line)?.let { drmReason = it }
                }
                line.startsWith("#EXT-X-MEDIA:") -> {
                    val attrs = parseAttributes(line.removePrefix("#EXT-X-MEDIA:"))
                    val type = attrs["TYPE"]?.uppercase().orEmpty()
                    val uri = attrs["URI"]?.let { resolveUrl(baseUrl, it) }
                    val name = attrs["NAME"] ?: attrs["LANGUAGE"] ?: type
                    val lang = attrs["LANGUAGE"]
                    val groupId = attrs["GROUP-ID"]

                    if (type == "AUDIO" && uri != null) {
                        audioTracks.add(
                            MediaTrack(
                                label = buildString {
                                    append(name)
                                    if (!lang.isNullOrBlank() && !name.contains(lang, ignoreCase = true)) {
                                        append(" ($lang)")
                                    }
                                },
                                url = uri,
                                language = lang,
                                isAudioOnly = true,
                                audioGroupId = groupId
                            )
                        )
                    } else if ((type == "SUBTITLES" || type == "CLOSED-CAPTIONS") && uri != null) {
                        subtitleTracks.add(
                            SubtitleTrack(
                                label = name,
                                language = lang,
                                url = uri,
                                mimeType = "application/x-mpegURL"
                            )
                        )
                    }
                }
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val attrs = parseAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
                    val nextUrl = lines.drop(i + 1).firstOrNull { !it.startsWith("#") }
                    if (nextUrl != null) {
                        val resolved = resolveUrl(baseUrl, nextUrl)
                        val bandwidth = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                            ?: attrs["BANDWIDTH"]?.toLongOrNull()
                            ?: 0L
                        val res = attrs["RESOLUTION"]?.split("x", ignoreCase = true)
                        val width = res?.getOrNull(0)?.toIntOrNull() ?: 0
                        val height = res?.getOrNull(1)?.toIntOrNull() ?: 0
                        val frameRate = attrs["FRAME-RATE"]?.toFloatOrNull() ?: 0f
                        val codecs = attrs["CODECS"]
                        val audioGroup = attrs["AUDIO"]
                        val subGroup = attrs["SUBTITLES"]
                        val label = buildString {
                            if (height > 0) append("${height}p") else append("Stream")
                            if (frameRate >= 50f) append("${frameRate.toInt()}")
                            if (bandwidth > 0L) {
                                val mbps = bandwidth / 1_000_000.0
                                append(if (mbps >= 1.0) " • %.1f Mbps".format(mbps) else " • ${bandwidth / 1000} kbps")
                            }
                        }
                        variants.add(
                            MediaTrack(
                                label = label,
                                url = resolved,
                                codecs = codecs,
                                width = width,
                                height = height,
                                bandwidthBps = bandwidth,
                                frameRate = frameRate,
                                audioGroupId = audioGroup,
                                subtitleGroupId = subGroup,
                                isDrmProtected = drmReason != null
                            )
                        )
                    }
                }
            }
            i++
        }

        val sortedVariants = variants.sortedWith(
            compareByDescending<MediaTrack> { it.height }.thenByDescending { it.bandwidthBps }
        )

        return HlsPlaylist(
            url = baseUrl,
            isMaster = true,
            variants = sortedVariants,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            isEncryptedOrDrm = drmReason != null,
            drmReason = drmReason
        )
    }

    private fun parseMedia(lines: List<String>, baseUrl: String): HlsPlaylist {
        val segments = mutableListOf<HlsSegment>()
        var initSegmentUrl: String? = null
        var isFmp4 = false
        var drmReason: String? = null
        var pendingDuration = 0.0
        var pendingByteRange: Pair<Long, Long?>? = null
        var lastByteRangeEnd = 0L
        var totalDuration = 0.0

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-KEY:") -> {
                    checkEncryptionTag(line)?.let { drmReason = it }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.removePrefix("#EXT-X-MAP:"))
                    val uri = attrs["URI"]
                    if (!uri.isNullOrBlank()) {
                        initSegmentUrl = resolveUrl(baseUrl, uri)
                        isFmp4 = true
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    val durStr = line.removePrefix("#EXTINF:").substringBefore(',').trim()
                    pendingDuration = durStr.toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = line.removePrefix("#EXT-X-BYTERANGE:").trim()
                    val length = spec.substringBefore('@').toLongOrNull()
                    val offset = if (spec.contains('@')) spec.substringAfter('@').toLongOrNull() else lastByteRangeEnd
                    if (length != null && offset != null) {
                        pendingByteRange = length to offset
                        lastByteRangeEnd = offset + length
                    }
                }
                !line.startsWith("#") -> {
                    val resolved = resolveUrl(baseUrl, line)
                    if (resolved.contains(".m4s", ignoreCase = true) || resolved.contains(".mp4", ignoreCase = true)) {
                        isFmp4 = true
                    }
                    segments.add(
                        HlsSegment(
                            index = segments.size,
                            url = resolved,
                            durationSec = pendingDuration,
                            byteRangeLength = pendingByteRange?.first,
                            byteRangeOffset = pendingByteRange?.second
                        )
                    )
                    totalDuration += pendingDuration
                    pendingDuration = 0.0
                    pendingByteRange = null
                }
            }
        }

        return HlsPlaylist(
            url = baseUrl,
            isMaster = false,
            segments = segments,
            initSegmentUrl = initSegmentUrl,
            totalDurationSec = totalDuration,
            isEncryptedOrDrm = drmReason != null,
            drmReason = drmReason,
            isFmp4 = isFmp4
        )
    }

    private fun checkEncryptionTag(line: String): String? {
        val attrs = parseAttributes(line.substringAfter(':'))
        val method = attrs["METHOD"]?.uppercase() ?: return null
        if (method == "NONE") return null
        val keyFormat = attrs["KEYFORMAT"]?.lowercase().orEmpty()
        val uri = attrs["URI"]?.lowercase().orEmpty()
        return when {
            keyFormat.contains("widevine") || uri.contains("widevine") -> "DRM-protected (Widevine)"
            keyFormat.contains("playready") || uri.contains("playready") -> "DRM-protected (PlayReady)"
            keyFormat.contains("streamingkeydelivery") || uri.startsWith("skd://") -> "DRM-protected (FairPlay)"
            method == "SAMPLE-AES" || method == "SAMPLE-AES-CTR" || method == "SAMPLE-AES-CENC" ->
                "DRM/encrypted stream ($method)"
            method == "AES-128" -> "Encrypted HLS stream (AES-128) — not decrypted by SiteHub"
            else -> "Encrypted stream ($method)"
        }
    }

    internal fun parseAttributes(raw: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        val regex = Regex("""([A-Z0-9-]+)=("([^"]*)"|[^,]*)""")
        regex.findAll(raw).forEach { match ->
            val key = match.groupValues[1].uppercase()
            val quoted = match.groupValues.getOrNull(3)
            val fullVal = match.groupValues[2]
            val value = if (fullVal.startsWith("\"") && fullVal.endsWith("\"") && quoted != null) {
                quoted
            } else {
                fullVal.trim()
            }
            map[key] = value
        }
        return map
    }

    fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
        val trimmed = relativeOrAbsolute.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        return runCatching {
            URI(baseUrl).resolve(trimmed).toString()
        }.getOrDefault(trimmed)
    }
}
