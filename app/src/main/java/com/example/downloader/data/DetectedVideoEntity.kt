package com.example.downloader.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "detected_videos",
    indices = [
        Index(value = ["group_key"], unique = true),
        Index(value = ["page_url"]),
        Index(value = ["detected_at_ms"])
    ]
)
data class DetectedVideoEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "group_key") val groupKey: String,
    @ColumnInfo(name = "page_url") val pageUrl: String,
    val title: String,
    @ColumnInfo(name = "thumbnail_url") val thumbnailUrl: String? = null,
    @ColumnInfo(name = "duration_ms") val durationMs: Long = -1L,
    val availability: String,
    @ColumnInfo(name = "drm_reason") val drmReason: String? = null,
    @ColumnInfo(name = "variants_json") val variantsJson: String = "[]",
    @ColumnInfo(name = "source_kind") val sourceKind: String = "DOM",
    @ColumnInfo(name = "detected_at_ms") val detectedAtMs: Long = System.currentTimeMillis()
)
