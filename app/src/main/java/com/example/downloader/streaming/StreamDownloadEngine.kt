package com.example.downloader.streaming

import android.os.SystemClock
import com.example.downloader.engine.SpeedLimiter
import com.example.downloader.model.DownloadManagerError
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.ProxyConfig
import com.example.downloader.model.StreamProtocol
import com.example.downloader.mux.MediaMuxerProvider
import com.example.downloader.mux.MuxResult
import com.example.downloader.network.DownloadEngineException
import com.example.downloader.network.HttpDownloadEngine
import com.example.downloader.storage.DownloadStorageManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Downloads permitted HLS (.m3u8) and MPEG-DASH (.mpd) media segments concurrently, supports
 * separate video + audio tracks, resumes from already-downloaded segment files, enforces global
 * and per-download speed limits, strictly rejects DRM/encrypted streams, and merges output via
 * [MediaMuxerProvider].
 */
class StreamDownloadEngine(
    private val httpEngine: HttpDownloadEngine,
    private val storageManager: DownloadStorageManager,
    private val muxer: MediaMuxerProvider,
    private val globalSpeedLimiter: SpeedLimiter
) {
    interface StreamProgressCallback {
        suspend fun onProgress(
            downloadedBytes: Long,
            estimatedTotalBytes: Long,
            completedSegments: Int,
            totalSegments: Int,
            activeConnections: Int
        )
        suspend fun onMerging()
    }

    data class StreamOutput(
        val outputFile: File,
        val finalSizeBytes: Long
    )

    suspend fun downloadStream(
        task: DownloadTask,
        outputDir: File,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        callback: StreamProgressCallback
    ): StreamOutput {
        val perTaskLimiter = SpeedLimiter(task.speedLimitBytesPerSec)
        return when (task.protocol) {
            StreamProtocol.HLS -> downloadHls(task, outputDir, headers, proxyConfig, perTaskLimiter, callback)
            StreamProtocol.DASH -> downloadDash(task, outputDir, headers, proxyConfig, perTaskLimiter, callback)
            StreamProtocol.HTTP -> throw DownloadEngineException(
                DownloadManagerError.InvalidPlaylist("Unsupported stream protocol")
            )
        }
    }

    private suspend fun downloadHls(
        task: DownloadTask,
        outputDir: File,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        perTaskLimiter: SpeedLimiter,
        callback: StreamProgressCallback
    ): StreamOutput {
        val rawPlaylist = httpEngine.fetchText(task.finalUrl, headers, task.cookies, task.userAgent, proxyConfig)
            .getOrElse { throw DownloadEngineException(HttpDownloadEngine.mapThrowable(it)) }
        var playlist = runCatching { HlsParser.parse(rawPlaylist, task.finalUrl) }
            .getOrElse { throw DownloadEngineException(DownloadManagerError.InvalidPlaylist(it.message ?: "Invalid M3U8")) }

        if (playlist.isEncryptedOrDrm) {
            throw DownloadEngineException(
                DownloadManagerError.DrmProtected(playlist.drmReason ?: "DRM/encrypted HLS stream is not supported")
            )
        }

        var selectedAudioUrl = task.audioTrackUrl
        if (playlist.isMaster) {
            val chosen = playlist.variants.firstOrNull()
                ?: throw DownloadEngineException(DownloadManagerError.InvalidPlaylist("No playable variants in HLS playlist"))
            if (selectedAudioUrl.isNullOrBlank() && chosen.audioGroupId != null) {
                selectedAudioUrl = playlist.audioTracks.firstOrNull { it.audioGroupId == chosen.audioGroupId }?.url
            }
            val childText = httpEngine.fetchText(chosen.url, headers, task.cookies, task.userAgent, proxyConfig)
                .getOrElse { throw DownloadEngineException(HttpDownloadEngine.mapThrowable(it)) }
            playlist = runCatching { HlsParser.parse(childText, chosen.url) }
                .getOrElse { throw DownloadEngineException(DownloadManagerError.InvalidPlaylist("Invalid HLS variant playlist")) }
            if (playlist.isEncryptedOrDrm) {
                throw DownloadEngineException(
                    DownloadManagerError.DrmProtected(playlist.drmReason ?: "DRM/encrypted HLS stream is not supported")
                )
            }
        }

        if (playlist.segments.isEmpty()) {
            throw DownloadEngineException(DownloadManagerError.InvalidPlaylist("HLS playlist contains no downloadable segments"))
        }

        val audioPlaylist = if (!selectedAudioUrl.isNullOrBlank()) {
            runCatching {
                val txt = httpEngine.fetchText(selectedAudioUrl, headers, task.cookies, task.userAgent, proxyConfig).getOrThrow()
                HlsParser.parse(txt, selectedAudioUrl)
            }.getOrNull()?.takeIf { !it.isEncryptedOrDrm && it.segments.isNotEmpty() }
        } else {
            null
        }

        val totalSegments = playlist.segments.size + (audioPlaylist?.segments?.size ?: 0)
        val completedCount = AtomicInteger(0)
        val totalBytes = AtomicLong(0L)

        // Download video init + segments
        val videoInitFile = playlist.initSegmentUrl?.let { initUrl ->
            downloadSingleSegment(
                task, "vinit", 0, initUrl, null, null, headers, proxyConfig, perTaskLimiter, totalBytes
            )
        }
        val videoFiles = downloadSegmentBatch(
            task = task,
            prefix = "v",
            segments = playlist.segments.map { Triple(it.url, it.byteRangeOffset, it.byteRangeLength) },
            totalSegments = totalSegments,
            completedCount = completedCount,
            totalBytes = totalBytes,
            headers = headers,
            proxyConfig = proxyConfig,
            perTaskLimiter = perTaskLimiter,
            callback = callback
        )

        val audioFiles = if (audioPlaylist != null) {
            val aInit = audioPlaylist.initSegmentUrl?.let { initUrl ->
                downloadSingleSegment(
                    task, "ainit", 0, initUrl, null, null, headers, proxyConfig, perTaskLimiter, totalBytes
                )
            }
            val aSegs = downloadSegmentBatch(
                task = task,
                prefix = "a",
                segments = audioPlaylist.segments.map { Triple(it.url, it.byteRangeOffset, it.byteRangeLength) },
                totalSegments = totalSegments,
                completedCount = completedCount,
                totalBytes = totalBytes,
                headers = headers,
                proxyConfig = proxyConfig,
                perTaskLimiter = perTaskLimiter,
                callback = callback
            )
            aInit to aSegs
        } else {
            null
        }

        callback.onMerging()
        val baseName = task.fileName.substringBeforeLast('.')
        val rawVideoFile = File(storageManager.resolveTempWorkspace(task.id), "video_merged.${if (playlist.isFmp4) "mp4" else "ts"}")
        when (val concatV = muxer.concatSegments(videoInitFile, videoFiles, rawVideoFile)) {
            is MuxResult.Success -> Unit
            is MuxResult.Unsupported -> throw DownloadEngineException(DownloadManagerError.MuxError(concatV.reason))
            is MuxResult.Failed -> throw DownloadEngineException(DownloadManagerError.MuxError(concatV.reason))
        }

        val desiredMp4 = storageManager.allocateUniqueFile(outputDir, "$baseName.mp4")
        val finalFile = if (audioFiles != null) {
            val rawAudioFile = File(
                storageManager.resolveTempWorkspace(task.id),
                "audio_merged.${if (audioPlaylist?.isFmp4 == true) "m4a" else "aac"}"
            )
            muxer.concatSegments(audioFiles.first, audioFiles.second, rawAudioFile)
            when (muxer.muxVideoAndAudio(rawVideoFile, rawAudioFile, desiredMp4)) {
                is MuxResult.Success -> desiredMp4
                else -> {
                    // Preserve playable video file without losing downloaded data
                    val fallback = storageManager.allocateUniqueFile(outputDir, rawVideoFile.name.replace("video_merged", baseName))
                    rawVideoFile.copyTo(fallback, overwrite = true)
                    fallback
                }
            }
        } else if (playlist.isFmp4) {
            rawVideoFile.copyTo(desiredMp4, overwrite = true)
            desiredMp4
        } else {
            when (muxer.remuxToMp4(rawVideoFile, desiredMp4)) {
                is MuxResult.Success -> desiredMp4
                else -> {
                    val tsFile = storageManager.allocateUniqueFile(outputDir, "$baseName.ts")
                    rawVideoFile.copyTo(tsFile, overwrite = true)
                    tsFile
                }
            }
        }

        storageManager.cleanTempWorkspace(task.id)
        val size = finalFile.length()
        callback.onProgress(size, size, totalSegments, totalSegments, 0)
        return StreamOutput(finalFile, size)
    }

    private suspend fun downloadDash(
        task: DownloadTask,
        outputDir: File,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        perTaskLimiter: SpeedLimiter,
        callback: StreamProgressCallback
    ): StreamOutput {
        val rawMpd = httpEngine.fetchText(task.finalUrl, headers, task.cookies, task.userAgent, proxyConfig)
            .getOrElse { throw DownloadEngineException(HttpDownloadEngine.mapThrowable(it)) }
        val manifest = runCatching { DashParser.parse(rawMpd, task.finalUrl) }
            .getOrElse { throw DownloadEngineException(DownloadManagerError.InvalidPlaylist(it.message ?: "Invalid MPD manifest")) }

        if (manifest.isDrmProtected) {
            throw DownloadEngineException(
                DownloadManagerError.DrmProtected(manifest.drmReason ?: "DRM-protected DASH stream is not supported")
            )
        }
        val videoRep = manifest.videoRepresentations.firstOrNull { !it.track.isDrmProtected && it.segmentUrls.isNotEmpty() }
            ?: throw DownloadEngineException(DownloadManagerError.InvalidPlaylist("No downloadable video track in DASH manifest"))
        val audioRep = if (!task.audioTrackUrl.isNullOrBlank()) {
            manifest.audioRepresentations.firstOrNull { it.track.id == task.audioTrackUrl || it.track.url == task.audioTrackUrl }
        } else {
            manifest.audioRepresentations.firstOrNull { !it.track.isDrmProtected && it.segmentUrls.isNotEmpty() }
        }

        val totalSegments = videoRep.segmentUrls.size + (audioRep?.segmentUrls?.size ?: 0)
        val completedCount = AtomicInteger(0)
        val totalBytes = AtomicLong(0L)

        val videoInit = videoRep.initUrl?.let { initUrl ->
            downloadSingleSegment(task, "dvinit", 0, initUrl, null, null, headers, proxyConfig, perTaskLimiter, totalBytes)
        }
        val videoFiles = downloadSegmentBatch(
            task = task,
            prefix = "dv",
            segments = videoRep.segmentUrls.map { Triple(it, null, null) },
            totalSegments = totalSegments,
            completedCount = completedCount,
            totalBytes = totalBytes,
            headers = headers,
            proxyConfig = proxyConfig,
            perTaskLimiter = perTaskLimiter,
            callback = callback
        )

        var audioInit: File? = null
        var audioFiles: List<File> = emptyList()
        if (audioRep != null) {
            audioInit = audioRep.initUrl?.let { initUrl ->
                downloadSingleSegment(task, "dainit", 0, initUrl, null, null, headers, proxyConfig, perTaskLimiter, totalBytes)
            }
            audioFiles = downloadSegmentBatch(
                task = task,
                prefix = "da",
                segments = audioRep.segmentUrls.map { Triple(it, null, null) },
                totalSegments = totalSegments,
                completedCount = completedCount,
                totalBytes = totalBytes,
                headers = headers,
                proxyConfig = proxyConfig,
                perTaskLimiter = perTaskLimiter,
                callback = callback
            )
        }

        callback.onMerging()
        val baseName = task.fileName.substringBeforeLast('.')
        val rawVideo = File(storageManager.resolveTempWorkspace(task.id), "dash_video.mp4")
        muxer.concatSegments(videoInit, videoFiles, rawVideo)

        val finalMp4 = storageManager.allocateUniqueFile(outputDir, "$baseName.mp4")
        val output = if (audioFiles.isNotEmpty()) {
            val rawAudio = File(storageManager.resolveTempWorkspace(task.id), "dash_audio.m4a")
            muxer.concatSegments(audioInit, audioFiles, rawAudio)
            when (muxer.muxVideoAndAudio(rawVideo, rawAudio, finalMp4)) {
                is MuxResult.Success -> finalMp4
                else -> {
                    rawVideo.copyTo(finalMp4, overwrite = true)
                    finalMp4
                }
            }
        } else {
            rawVideo.copyTo(finalMp4, overwrite = true)
            finalMp4
        }

        storageManager.cleanTempWorkspace(task.id)
        val size = output.length()
        callback.onProgress(size, size, totalSegments, totalSegments, 0)
        return StreamOutput(output, size)
    }

    private suspend fun downloadSegmentBatch(
        task: DownloadTask,
        prefix: String,
        segments: List<Triple<String, Long?, Long?>>,
        totalSegments: Int,
        completedCount: AtomicInteger,
        totalBytes: AtomicLong,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        perTaskLimiter: SpeedLimiter,
        callback: StreamProgressCallback
    ): List<File> = coroutineScope {
        val outputFiles = MutableList(segments.size) { idx -> storageManager.segmentFile(task.id, prefix, idx) }
        val nextIndex = AtomicInteger(0)
        val activeWorkers = AtomicInteger(0)
        val emitMutex = Mutex()
        val lastEmitMs = AtomicLong(0L)
        val concurrency = task.connectionsConfigured.coerceIn(1, 8).coerceAtMost(segments.size.coerceAtLeast(1))

        val jobs = (0 until min(concurrency, segments.size)).map {
            async(Dispatchers.IO) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val idx = nextIndex.getAndIncrement()
                    if (idx >= segments.size) break
                    val (segUrl, offset, length) = segments[idx]
                    activeWorkers.incrementAndGet()
                    try {
                        downloadSingleSegment(
                            task, prefix, idx, segUrl, offset, length, headers, proxyConfig, perTaskLimiter, totalBytes
                        )
                        val done = completedCount.incrementAndGet()
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastEmitMs.get() >= 200L || done == totalSegments) {
                            emitMutex.withLock {
                                lastEmitMs.set(now)
                                val bytesSoFar = totalBytes.get()
                                val estTotal = if (done > 0) (bytesSoFar * totalSegments) / done else -1L
                                callback.onProgress(bytesSoFar, estTotal, done, totalSegments, activeWorkers.get())
                            }
                        }
                    } finally {
                        activeWorkers.decrementAndGet()
                    }
                }
            }
        }
        jobs.awaitAll()
        outputFiles
    }

    private suspend fun downloadSingleSegment(
        task: DownloadTask,
        prefix: String,
        index: Int,
        url: String,
        byteRangeOffset: Long?,
        byteRangeLength: Long?,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        perTaskLimiter: SpeedLimiter,
        totalBytes: AtomicLong
    ): File {
        val file = storageManager.segmentFile(task.id, prefix, index)
        if (file.exists() && file.length() > 0L) {
            totalBytes.addAndGet(file.length())
            return file
        }
        val rangeStart = byteRangeOffset
        val rangeEnd = if (byteRangeOffset != null && byteRangeLength != null) byteRangeOffset + byteRangeLength - 1L else null

        var attempt = 0
        val maxAttempts = task.maxRetries.coerceIn(1, 5) + 1
        while (true) {
            currentCoroutineContext().ensureActive()
            var callRef: okhttp3.Call? = null
            try {
                val call = httpEngine.openCall(
                    url = url,
                    headers = headers,
                    cookies = task.cookies,
                    userAgent = task.userAgent,
                    rangeStart = rangeStart,
                    rangeEnd = rangeEnd,
                    proxyConfig = proxyConfig
                )
                callRef = call
                call.execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw DownloadEngineException(HttpDownloadEngine.mapHttpError(resp.code, resp.header("Retry-After")))
                    }
                    val body = resp.body ?: throw DownloadEngineException(
                        DownloadManagerError.NetworkError("Empty segment response (#$index)")
                    )
                    val tmp = File(file.parentFile, "${file.name}.tmp")
                    val buffer = ByteArray(32 * 1024)
                    BufferedOutputStream(FileOutputStream(tmp, false), buffer.size).use { out ->
                        BufferedInputStream(body.byteStream(), buffer.size).use { input ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                globalSpeedLimiter.acquire(read)
                                perTaskLimiter.acquire(read)
                                out.write(buffer, 0, read)
                                totalBytes.addAndGet(read.toLong())
                            }
                            out.flush()
                        }
                    }
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                    return file
                }
            } catch (ce: CancellationException) {
                callRef?.cancel()
                throw ce
            } catch (t: Throwable) {
                attempt++
                val mapped = HttpDownloadEngine.mapThrowable(t)
                if (!HttpDownloadEngine.isRetryable(mapped) || attempt >= maxAttempts) {
                    throw DownloadEngineException(mapped)
                }
                delay(500L * (1L shl (attempt - 1).coerceAtMost(4)))
            }
        }
    }
}
