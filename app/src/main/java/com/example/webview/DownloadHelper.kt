package com.example.webview

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil

object DownloadHelper {

    sealed interface DownloadResult {
        data class Started(val fileName: String) : DownloadResult
        data class Failed(val reason: String) : DownloadResult
    }

    fun enqueueDownload(
        context: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ): DownloadResult {
        return try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme != "http" && scheme != "https") {
                return DownloadResult.Failed("Unsupported download link format.")
            }

            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                .ifBlank { "sitehub_download" }

            val request = DownloadManager.Request(uri).apply {
                setTitle(fileName)
                setDescription("Downloading via SiteHub")
                if (!mimeType.isNullOrBlank()) {
                    setMimeType(mimeType)
                }
                CookieManager.getInstance().getCookie(url)?.let { cookie ->
                    if (cookie.isNotBlank()) addRequestHeader("Cookie", cookie)
                }
                if (!userAgent.isNullOrBlank()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }

            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                ?: return DownloadResult.Failed("DownloadManager is unavailable on this device.")
            dm.enqueue(request)
            DownloadResult.Started(fileName)
        } catch (e: Exception) {
            DownloadResult.Failed(e.message ?: "Unable to start download.")
        }
    }
}
