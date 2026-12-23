package com.example.downloader.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.downloader.model.DownloadCategory
import com.example.downloader.model.DownloadChunk
import com.example.downloader.model.DownloadStatus
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.StreamProtocol

@Entity(
    tableName = "downloads",
    indices = [
        Index(value = ["status"]),
        Index(value = ["category"]),
        Index(value = ["created_at_ms"])
    ]
)
data class DownloadEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val url: String,
    @ColumnInfo(name = "final_url") val finalUrl: String = url,
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "file_path") val filePath: String = "",
    @ColumnInfo(name = "directory_path") val directoryPath: String = "",
    @ColumnInfo(name = "mime_type") val mimeType: String? = null,
    val category: String = DownloadCategory.OTHER.name,
    val protocol: String = StreamProtocol.HTTP.name,
    val status: String = DownloadStatus.QUEUED.name,
    @ColumnInfo(name = "total_bytes") val totalBytes: Long = -1L,
    @ColumnInfo(name = "downloaded_bytes") val downloadedBytes: Long = 0L,
    @ColumnInfo(name = "avg_speed_bps") val avgSpeedBytesPerSec: Long = 0L,
    @ColumnInfo(name = "peak_speed_bps") val peakSpeedBytesPerSec: Long = 0L,
    @ColumnInfo(name = "connections_configured") val connectionsConfigured: Int = 4,
    @ColumnInfo(name = "supports_ranges") val supportsRanges: Boolean = false,
    @ColumnInfo(name = "e_tag") val eTag: String? = null,
    @ColumnInfo(name = "last_modified_header") val lastModifiedHeader: String? = null,
    @ColumnInfo(name = "headers_json") val headersJson: String = "{}",
    val cookies: String? = null,
    @ColumnInfo(name = "user_agent") val userAgent: String? = null,
    @ColumnInfo(name = "speed_limit_bps") val speedLimitBytesPerSec: Long = 0L,
    @ColumnInfo(name = "retry_count") val retryCount: Int = 0,
    @ColumnInfo(name = "max_retries") val maxRetries: Int = 3,
    @ColumnInfo(name = "scheduled_at_ms") val scheduledAtMs: Long = 0L,
    @ColumnInfo(name = "wifi_only") val wifiOnly: Boolean = false,
    @ColumnInfo(name = "thumbnail_url") val thumbnailUrl: String? = null,
    @ColumnInfo(name = "quality_label") val qualityLabel: String? = null,
    @ColumnInfo(name = "audio_track_url") val audioTrackUrl: String? = null,
    @ColumnInfo(name = "subtitle_track_url") val subtitleTrackUrl: String? = null,
    @ColumnInfo(name = "completed_segments") val completedSegments: Int = 0,
    @ColumnInfo(name = "total_segments") val totalSegments: Int = 0,
    @ColumnInfo(name = "expected_sha256") val expectedSha256: String? = null,
    @ColumnInfo(name = "actual_sha256") val actualSha256: String? = null,
    @ColumnInfo(name = "sha256_verified") val sha256Verified: Boolean? = null,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "completed_at_ms") val completedAtMs: Long = 0L
) {
    fun toModel(
        chunks: List<DownloadChunk> = emptyList(),
        liveSpeedBps: Long = 0L,
        liveEtaSeconds: Long = -1L,
        liveConnectionsActive: Int = 0
    ): DownloadTask = DownloadTask(
        id = id,
        url = url,
        finalUrl = finalUrl,
        fileName = fileName,
        filePath = filePath,
        directoryPath = directoryPath,
        mimeType = mimeType,
        category = DownloadCategory.fromName(category),
        protocol = runCatching { StreamProtocol.valueOf(protocol) }.getOrDefault(StreamProtocol.HTTP),
        status = runCatching { DownloadStatus.valueOf(status) }.getOrDefault(DownloadStatus.QUEUED),
        totalBytes = totalBytes,
        downloadedBytes = downloadedBytes,
        speedBytesPerSec = liveSpeedBps,
        avgSpeedBytesPerSec = avgSpeedBytesPerSec,
        peakSpeedBytesPerSec = peakSpeedBytesPerSec,
        etaSeconds = liveEtaSeconds,
        connectionsConfigured = connectionsConfigured,
        connectionsActive = liveConnectionsActive,
        supportsRanges = supportsRanges,
        eTag = eTag,
        lastModifiedHeader = lastModifiedHeader,
        headersJson = headersJson,
        cookies = cookies,
        userAgent = userAgent,
        speedLimitBytesPerSec = speedLimitBytesPerSec,
        retryCount = retryCount,
        maxRetries = maxRetries,
        scheduledAtMs = scheduledAtMs,
        wifiOnly = wifiOnly,
        thumbnailUrl = thumbnailUrl,
        qualityLabel = qualityLabel,
        audioTrackUrl = audioTrackUrl,
        subtitleTrackUrl = subtitleTrackUrl,
        completedSegments = completedSegments,
        totalSegments = totalSegments,
        expectedSha256 = expectedSha256,
        actualSha256 = actualSha256,
        sha256Verified = sha256Verified,
        errorMessage = errorMessage,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        completedAtMs = completedAtMs,
        chunks = chunks
    )
}

@Entity(
    tableName = "download_chunks",
    foreignKeys = [
        ForeignKey(
            entity = DownloadEntity::class,
            parentColumns = ["id"],
            childColumns = ["download_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["download_id"]),
        Index(value = ["download_id", "chunk_index"], unique = true)
    ]
)
data class DownloadChunkEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "download_id") val downloadId: Long,
    @ColumnInfo(name = "chunk_index") val chunkIndex: Int,
    @ColumnInfo(name = "start_byte") val startByte: Long,
    @ColumnInfo(name = "end_byte") val endByte: Long,
    @ColumnInfo(name = "downloaded_bytes") val downloadedBytes: Long = 0L,
    val completed: Boolean = false
) {
    fun toModel(): DownloadChunk = DownloadChunk(
        id = id,
        downloadId = downloadId,
        chunkIndex = chunkIndex,
        startByte = startByte,
        endByte = endByte,
        downloadedBytes = downloadedBytes,
        completed = completed
    )
}
