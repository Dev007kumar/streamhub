package com.example.downloader.model

import java.util.UUID

enum class DownloadStatus(val label: String) {
    QUEUED("Queued"),
    PROBING("Probing"),
    DOWNLOADING("Downloading"),
    MERGING("Merging"),
    PAUSED("Paused"),
    SCHEDULED("Scheduled"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELED("Canceled");

    val isActive: Boolean
        get() = this == PROBING || this == DOWNLOADING || this == MERGING

    val isResumable: Boolean
        get() = this == PAUSED || this == FAILED || this == CANCELED || this == SCHEDULED

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELED
}

enum class DownloadCategory(val label: String) {
    ALL("All"),
    VIDEO("Video"),
    AUDIO("Audio"),
    DOCUMENTS("Documents"),
    ARCHIVES("Archives"),
    APPLICATIONS("Apps"),
    OTHER("Other");

    companion object {
        fun fromName(name: String?): DownloadCategory =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: OTHER

        fun inferFromFile(fileName: String, mimeType: String?): DownloadCategory {
            val mime = mimeType?.lowercase().orEmpty()
            val ext = fileName.substringBefore('#').substringBefore('?')
                .substringAfterLast('/', fileName)
                .substringAfterLast('.', "")
                .lowercase()

            return when {
                mime.startsWith("video/") || ext in VIDEO_EXTS -> VIDEO
                mime.startsWith("audio/") || ext in AUDIO_EXTS -> AUDIO
                mime.contains("pdf") || mime.startsWith("text/") || ext in DOC_EXTS -> DOCUMENTS
                mime.contains("zip") || mime.contains("tar") || mime.contains("rar") ||
                    mime.contains("7z") || mime.contains("gzip") || ext in ARCHIVE_EXTS -> ARCHIVES
                mime.contains("android.package-archive") || mime.contains("octet-stream") && ext in APP_EXTS ||
                    ext in APP_EXTS -> APPLICATIONS
                else -> OTHER
            }
        }

        private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "m4v", "mov", "avi", "flv", "wmv", "ts", "m2ts", "3gp")
        private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "wma", "alac", "ape")
        private val DOC_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "epub", "srt", "vtt")
        private val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso")
        private val APP_EXTS = setOf("apk", "apks", "xapk", "aab", "exe", "dmg", "deb", "msi")
    }
}

enum class MediaKind(val label: String) {
    DIRECT_VIDEO("Direct Video"),
    HLS_STREAM("HLS Stream"),
    DASH_STREAM("DASH Stream"),
    AUDIO_FILE("Audio File"),
    UNSUPPORTED_OR_DRM("DRM / Unsupported");

    val isDownloadable: Boolean
        get() = this != UNSUPPORTED_OR_DRM
}

enum class StreamProtocol(val badge: String) {
    HTTP("HTTP"),
    HLS("HLS"),
    DASH("DASH")
}

data class ProxyConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 8080,
    val isSocks: Boolean = false
) {
    val isValid: Boolean
        get() = enabled && host.isNotBlank() && port in 1..65535
}

data class DownloadSettings(
    val maxSimultaneousDownloads: Int = 3,
    val connectionsPerDownload: Int = 4,
    val globalSpeedLimitBytesPerSec: Long = 0L,
    val autoRetryCount: Int = 3,
    val wifiOnlyScheduled: Boolean = true,
    val customSubDirectory: String = "SiteHubDownloads",
    val customUserAgent: String = "",
    val autoVerifySha256: Boolean = false,
    val clipboardDetectionEnabled: Boolean = true,
    val browserInterceptionEnabled: Boolean = true,
    val proxyConfig: ProxyConfig = ProxyConfig()
)

data class DownloadRequestSpec(
    val url: String,
    val fileName: String? = null,
    val category: DownloadCategory? = null,
    val mimeType: String? = null,
    val thumbnailUrl: String? = null,
    val connections: Int = 4,
    val speedLimitBytesPerSec: Long = 0L,
    val headers: Map<String, String> = emptyMap(),
    val cookies: String? = null,
    val userAgent: String? = null,
    val expectedSha256: String? = null,
    val scheduledAtMs: Long = 0L,
    val wifiOnly: Boolean = false,
    val protocol: StreamProtocol = StreamProtocol.HTTP,
    val selectedAudioUrl: String? = null,
    val selectedSubtitleUrl: String? = null,
    val selectedQualityLabel: String? = null,
    val totalSegmentsHint: Int = 0
)

data class DownloadChunk(
    val id: Long = 0L,
    val downloadId: Long,
    val chunkIndex: Int,
    val startByte: Long,
    val endByte: Long,
    val downloadedBytes: Long = 0L,
    val completed: Boolean = false
) {
    val totalBytes: Long
        get() = if (endByte >= startByte) (endByte - startByte + 1L) else 0L

    val currentOffset: Long
        get() = startByte + downloadedBytes

    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class DownloadTask(
    val id: Long = 0L,
    val url: String,
    val finalUrl: String = url,
    val fileName: String,
    val filePath: String = "",
    val directoryPath: String = "",
    val mimeType: String? = null,
    val category: DownloadCategory = DownloadCategory.OTHER,
    val protocol: StreamProtocol = StreamProtocol.HTTP,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val avgSpeedBytesPerSec: Long = 0L,
    val peakSpeedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val connectionsConfigured: Int = 4,
    val connectionsActive: Int = 0,
    val supportsRanges: Boolean = false,
    val eTag: String? = null,
    val lastModifiedHeader: String? = null,
    val headersJson: String = "{}",
    val cookies: String? = null,
    val userAgent: String? = null,
    val speedLimitBytesPerSec: Long = 0L,
    val retryCount: Int = 0,
    val maxRetries: Int = 3,
    val scheduledAtMs: Long = 0L,
    val wifiOnly: Boolean = false,
    val thumbnailUrl: String? = null,
    val qualityLabel: String? = null,
    val audioTrackUrl: String? = null,
    val subtitleTrackUrl: String? = null,
    val completedSegments: Int = 0,
    val totalSegments: Int = 0,
    val expectedSha256: String? = null,
    val actualSha256: String? = null,
    val sha256Verified: Boolean? = null,
    val errorMessage: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val completedAtMs: Long = 0L,
    val chunks: List<DownloadChunk> = emptyList()
) {
    val progressPercent: Int?
        get() = when {
            status == DownloadStatus.COMPLETED -> 100
            totalBytes > 0L -> ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            totalSegments > 0 -> ((completedSegments * 100L) / totalSegments).toInt().coerceIn(0, 100)
            else -> null
        }

    val remainingBytes: Long
        get() = if (totalBytes > 0L) (totalBytes - downloadedBytes).coerceAtLeast(0L) else -1L
}

data class MediaTrack(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val url: String,
    val mimeType: String? = null,
    val codecs: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val bandwidthBps: Long = 0L,
    val frameRate: Float = 0f,
    val language: String? = null,
    val isAudioOnly: Boolean = false,
    val audioGroupId: String? = null,
    val subtitleGroupId: String? = null,
    val isDrmProtected: Boolean = false
) {
    val resolutionLabel: String
        get() = if (width > 0 && height > 0) "${width}×${height}" else if (height > 0) "${height}p" else ""
}

data class SubtitleTrack(
    val label: String,
    val language: String? = null,
    val url: String,
    val mimeType: String? = null
)

data class DetectedMedia(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val pageUrl: String = "",
    val title: String = "",
    val fileName: String = "",
    val thumbnailUrl: String? = null,
    val mimeType: String? = null,
    val kind: MediaKind = MediaKind.DIRECT_VIDEO,
    val sizeBytes: Long = -1L,
    val durationMs: Long = -1L,
    val width: Int = 0,
    val height: Int = 0,
    val cookies: String? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val videoTracks: List<MediaTrack> = emptyList(),
    val audioTracks: List<MediaTrack> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val drmReason: String? = null,
    val detectedAtMs: Long = System.currentTimeMillis()
) {
    val isDownloadable: Boolean get() = kind.isDownloadable
}

data class SpeedSample(
    val timestampMs: Long,
    val bytesPerSec: Long
)

data class DownloadAnalyticsSnapshot(
    val activeCount: Int = 0,
    val queuedCount: Int = 0,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val pausedCount: Int = 0,
    val totalSpeedBytesPerSec: Long = 0L,
    val averageSpeedBytesPerSec: Long = 0L,
    val peakSpeedBytesPerSec: Long = 0L,
    val totalDownloadedBytes: Long = 0L,
    val totalRemainingBytes: Long = 0L,
    val estimatedEtaSeconds: Long = -1L,
    val speedHistory: List<SpeedSample> = emptyList()
)

data class RemoteFileMetadata(
    val finalUrl: String,
    val contentLength: Long,
    val supportsRanges: Boolean,
    val contentType: String?,
    val contentDisposition: String?,
    val eTag: String?,
    val lastModified: String?,
    val suggestedFileName: String,
    val statusCode: Int
)

sealed interface DownloadManagerError {
    val userMessage: String

    data class HttpError(val code: Int, override val userMessage: String, val retryAfterSec: Long = 0L) : DownloadManagerError
    data class NetworkError(override val userMessage: String) : DownloadManagerError
    data class StorageError(override val userMessage: String) : DownloadManagerError
    data class DrmProtected(override val userMessage: String) : DownloadManagerError
    data class InvalidPlaylist(override val userMessage: String) : DownloadManagerError
    data class MuxError(override val userMessage: String) : DownloadManagerError
    data class IntegrityMismatch(val expected: String, val actual: String) : DownloadManagerError {
        override val userMessage: String = "SHA-256 verification failed"
    }
    data class Unknown(override val userMessage: String) : DownloadManagerError
}
