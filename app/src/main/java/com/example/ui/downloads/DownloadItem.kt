package com.example.ui.downloads

import android.app.DownloadManager

data class DownloadItem(
    val id: Long,
    val title: String,
    val remoteUri: String,
    val localUri: String?,
    val mimeType: String?,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val status: Int,
    val lastModifiedMs: Long
) {
    val isActive: Boolean
        get() = status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING

    val isCompleted: Boolean
        get() = status == DownloadManager.STATUS_SUCCESSFUL

    val progressPercent: Int?
        get() = if (totalBytes > 0L) {
            ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            null
        }
}
