package com.example.downloader.storage

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Storage Manager for safe download directories, filename sanitization, automatic extension
 * detection, disk-space checks, temp chunk workspaces, SHA-256 verification, MediaStore export,
 * and FileProvider intents.
 */
class DownloadStorageManager(private val context: Context) {

    fun resolveDownloadDir(subDirectory: String): File {
        val safeSub = sanitizeFolderName(subDirectory)
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "downloads")
        return File(base, safeSub).apply { mkdirs() }
    }

    fun resolveTempWorkspace(downloadId: Long): File {
        val dir = File(File(context.cacheDir, "dl_work"), "task_$downloadId")
        dir.mkdirs()
        return dir
    }

    fun cleanTempWorkspace(downloadId: Long) {
        val dir = File(File(context.cacheDir, "dl_work"), "task_$downloadId")
        if (dir.exists()) runCatching { dir.deleteRecursively() }
    }

    fun partialPartFile(downloadId: Long, chunkIndex: Int): File =
        File(resolveTempWorkspace(downloadId), "chunk_$chunkIndex.part")

    fun segmentFile(downloadId: Long, prefix: String, index: Int): File =
        File(resolveTempWorkspace(downloadId), "${prefix}_$index.seg")

    fun getAvailableBytes(dir: File): Long {
        return runCatching {
            val target = if (dir.exists()) dir else context.filesDir
            val stat = StatFs(target.absolutePath)
            stat.availableBlocksLong * stat.blockSizeLong
        }.getOrDefault(Long.MAX_VALUE)
    }

    fun hasEnoughSpace(dir: File, requiredBytes: Long): Boolean {
        if (requiredBytes <= 0L) return true
        val safetyBuffer = 16L * 1024L * 1024L // 16 MB safety margin
        return getAvailableBytes(dir) > (requiredBytes + safetyBuffer)
    }

    fun allocateUniqueFile(directory: File, desiredName: String): File {
        directory.mkdirs()
        val sanitized = sanitizeFileName(desiredName)
        var candidate = File(directory, sanitized)
        if (!candidate.exists()) return candidate

        val base = sanitized.substringBeforeLast('.', sanitized)
        val ext = sanitized.substringAfterLast('.', "").let { if (it.isNotEmpty() && sanitized.contains('.')) ".$it" else "" }
        var counter = 1
        while (candidate.exists() && counter < 9999) {
            candidate = File(directory, "$base ($counter)$ext")
            counter++
        }
        return candidate
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_IO_BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun deleteFileSafely(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val f = File(path)
            if (f.exists()) f.delete()
        }
    }

    fun exportToPublicDownloads(file: File, mimeType: String?): Uri? {
        if (!file.exists()) return null
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: guessMimeType(file.name) ?: "application/octet-stream"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SiteHub")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(file).use { input -> input.copyTo(out, DEFAULT_IO_BUFFER) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            }.getOrNull()
        } else {
            runCatching {
                val targetDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "SiteHub"
                ).apply { mkdirs() }
                val dest = allocateUniqueFile(targetDir, file.name)
                file.copyTo(dest, overwrite = false)
                Uri.fromFile(dest)
            }.getOrNull()
        }
    }

    fun contentUriForFile(file: File): Uri {
        val authority = "${context.packageName}.fileprovider"
        return FileProvider.getUriForFile(context, authority, file)
    }

    fun createOpenFileIntent(file: File, mimeType: String?): Intent {
        val uri = contentUriForFile(file)
        val mime = mimeType?.takeIf { it.isNotBlank() } ?: guessMimeType(file.name) ?: "*/*"
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun createOpenFolderIntent(directory: File): Intent {
        val uri = runCatching { contentUriForFile(directory) }.getOrNull()
        return Intent(Intent.ACTION_VIEW).apply {
            if (uri != null) {
                setDataAndType(uri, "resource/folder")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                setDataAndType(Uri.parse("content://com.android.externalstorage.documents/root/primary"), "*/*")
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    companion object {
        const val DEFAULT_IO_BUFFER = 64 * 1024

        fun sanitizeFolderName(raw: String): String {
            val cleaned = raw.replace(Regex("""[\\/:*?"<>|]+"""), "_").trim().trim('.')
            return cleaned.ifBlank { "SiteHubDownloads" }.take(64)
        }

        fun sanitizeFileName(raw: String): String {
            val decoded = raw.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("""[\\/:*?"<>|\r\n]+"""), "_")
                .trim()
                .trim('.')
            if (decoded.isBlank()) return "download_${System.currentTimeMillis()}"
            return if (decoded.length > 140) {
                val ext = decoded.substringAfterLast('.', "")
                if (ext.isNotEmpty() && ext.length <= 10) {
                    decoded.take(140 - ext.length - 1) + "." + ext
                } else {
                    decoded.take(140)
                }
            } else {
                decoded
            }
        }

        fun ensureExtension(fileName: String, mimeType: String?): String {
            val base = sanitizeFileName(fileName)
            val existingExt = base.substringAfterLast('.', "").lowercase()
            if (base.contains('.') && existingExt.length in 1..6 && existingExt.all { it.isLetterOrDigit() }) {
                return base
            }
            val inferred = extensionForMime(mimeType) ?: return base
            return "$base.$inferred"
        }

        fun extensionForMime(mimeType: String?): String? {
            val clean = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return null
            return when (clean) {
                "video/mp4" -> "mp4"
                "video/webm" -> "webm"
                "video/x-matroska" -> "mkv"
                "video/x-m4v" -> "m4v"
                "video/quicktime" -> "mov"
                "video/mp2t" -> "ts"
                "audio/mpeg" -> "mp3"
                "audio/mp4", "audio/x-m4a" -> "m4a"
                "audio/aac" -> "aac"
                "audio/flac" -> "flac"
                "audio/ogg" -> "ogg"
                "audio/opus" -> "opus"
                "audio/wav" -> "wav"
                "application/x-mpegurl", "application/vnd.apple.mpegurl" -> "m3u8"
                "application/dash+xml" -> "mpd"
                "application/pdf" -> "pdf"
                "application/zip" -> "zip"
                "application/vnd.android.package-archive" -> "apk"
                "text/vtt" -> "vtt"
                "application/x-subrip" -> "srt"
                else -> runCatching {
                    MimeTypeMap.getSingleton().getExtensionFromMimeType(clean)
                }.getOrNull()
            }
        }

        fun guessMimeType(fileName: String): String? {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            if (ext.isEmpty()) return null
            return when (ext) {
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "ts", "m2ts" -> "video/mp2t"
                "mov" -> "video/quicktime"
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "aac" -> "audio/aac"
                "flac" -> "audio/flac"
                "ogg", "opus" -> "audio/ogg"
                "wav" -> "audio/wav"
                "pdf" -> "application/pdf"
                "zip" -> "application/zip"
                "apk" -> "application/vnd.android.package-archive"
                "srt" -> "application/x-subrip"
                "vtt" -> "text/vtt"
                else -> runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull()
            }
        }
    }
}
