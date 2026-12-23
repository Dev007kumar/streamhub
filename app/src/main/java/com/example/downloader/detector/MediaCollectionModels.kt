package com.example.downloader.detector

import com.example.downloader.model.MediaKind
import com.example.downloader.model.MediaTrack
import com.example.downloader.model.SubtitleTrack
import java.util.UUID

enum class DetectionState(val label: String) {
    ACTIVE("Monitoring"),
    PAUSED("Paused"),
    DISABLED("Disabled")
}

enum class VideoAvailability(val label: String) {
    DOWNLOADABLE("Downloadable"),
    STREAMING("Stream"),
    NEEDS_AUTH("Auth needed"),
    DRM_PROTECTED("DRM protected"),
    UNSUPPORTED("Unsupported"),
    CHECKING("Validating…");

    val canDownload: Boolean
        get() = this == DOWNLOADABLE || this == STREAMING || this == NEEDS_AUTH
}

enum class CollectionSort(val label: String) {
    SIZE_DESC("Largest size"),
    NEWEST("Newest"),
    RESOLUTION("Resolution"),
    DURATION("Duration")
}

enum class FormatFilter(val label: String) {
    ALL("All"),
    MP4("MP4"),
    WEBM("WebM"),
    HLS("HLS"),
    DASH("DASH"),
    AUDIO("Audio")
}

enum class AvailabilityFilter(val label: String) {
    ALL("All"),
    DOWNLOADABLE("Downloadable"),
    RESTRICTED("DRM / Restricted")
}

data class VideoVariant(
    val url: String,
    val normalizedUrl: String,
    val formatLabel: String,
    val mimeType: String? = null,
    val kind: MediaKind = MediaKind.DIRECT_VIDEO,
    val width: Int = 0,
    val height: Int = 0,
    val bandwidthBps: Long = 0L,
    val sizeBytes: Long = -1L,
    val qualityLabel: String = "",
    val referer: String? = null,
    val cookies: String? = null,
    val userAgent: String? = null,
    val isDrmProtected: Boolean = false
) {
    val resolutionText: String
        get() = when {
            width > 0 && height > 0 -> "${width}×${height}"
            height > 0 -> "${height}p"
            else -> "Unknown"
        }

    val qualityBadge: String
        get() = qualityLabel.ifBlank {
            when {
                height > 0 -> "${height}p"
                bandwidthBps > 0L -> "${bandwidthBps / 1000} kbps"
                else -> formatLabel
            }
        }
}

data class VideoFormatGroup(
    val id: String = UUID.randomUUID().toString(),
    val groupKey: String,
    val title: String,
    val pageUrl: String,
    val thumbnailUrl: String? = null,
    val durationMs: Long = -1L,
    val variants: List<VideoVariant> = emptyList(),
    val audioTracks: List<MediaTrack> = emptyList(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val availability: VideoAvailability = VideoAvailability.DOWNLOADABLE,
    val drmReason: String? = null,
    val detectedAtMs: Long = System.currentTimeMillis(),
    val sourceKind: String = "DOM",
    val isSelected: Boolean = false,
    val isDownloading: Boolean = false,
    val isExpanded: Boolean = false
) {
    val primaryVariant: VideoVariant?
        get() = variants.maxWithOrNull(
            compareBy<VideoVariant> { if (it.isDrmProtected) 0 else 1 }
                .thenBy { it.height }
                .thenBy { it.bandwidthBps }
                .thenBy { it.sizeBytes }
        )

    val bestWidth: Int get() = primaryVariant?.width ?: 0
    val bestHeight: Int get() = primaryVariant?.height ?: 0
    val bestSizeBytes: Long
        get() = primaryVariant?.sizeBytes?.takeIf { it > 0L }
            ?: variants.maxOfOrNull { it.sizeBytes }?.takeIf { it > 0L }
            ?: -1L
    val primaryFormat: String get() = primaryVariant?.formatLabel ?: "Unknown"
    val primaryUrl: String get() = primaryVariant?.url.orEmpty()
    val canDownload: Boolean get() = availability.canDownload && primaryVariant != null && !primaryVariant!!.isDrmProtected

    val resolutionDisplay: String
        get() = primaryVariant?.resolutionText ?: "Unknown"

    val formatDisplay: String
        get() = if (variants.size > 1) {
            variants.map { it.formatLabel }.distinct().joinToString(" / ")
        } else {
            primaryFormat
        }
}

data class CollectionStats(
    val totalDetected: Int = 0,
    val downloadableCount: Int = 0,
    val downloadingCount: Int = 0,
    val detectionState: DetectionState = DetectionState.ACTIVE
)
