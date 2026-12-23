package com.example.downloader.engine

import android.os.SystemClock
import com.example.downloader.model.DownloadChunk
import com.example.downloader.model.DownloadManagerError
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.ProxyConfig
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * High-performance multi-connection HTTP download engine inspired by IDM/JDownloader 2:
 * - Splits range-capable files into strictly non-overlapping byte ranges.
 * - Runs adaptive concurrent chunk workers (throttles down on 429/slowness).
 * - Streams directly to disk with buffered I/O (zero full-file RAM loading).
 * - Supports global + per-download token-bucket rate limiting.
 * - Persists chunk progress for reliable crash/pause/restart resume.
 * - Falls back seamlessly to single-connection streaming when Range is unsupported.
 */
class MultiConnectionEngine(
    private val httpEngine: HttpDownloadEngine,
    private val storageManager: DownloadStorageManager,
    private val globalSpeedLimiter: SpeedLimiter
) {
    interface ProgressCallback {
        suspend fun onChunksInitialized(chunks: List<DownloadChunk>)
        suspend fun onChunkProgress(chunkIndex: Int, downloadedBytes: Long, completed: Boolean)
        suspend fun onProgress(downloadedBytes: Long, totalBytes: Long, activeConnections: Int)
        suspend fun onMerging()
    }

    suspend fun download(
        task: DownloadTask,
        targetFile: File,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        existingChunks: List<DownloadChunk>,
        callback: ProgressCallback
    ): Long = coroutineScope {
        val perTaskLimiter = SpeedLimiter(task.speedLimitBytesPerSec)
        val totalBytes = task.totalBytes
        val canMultiConnect = task.supportsRanges && totalBytes >= MIN_MULTI_CONN_BYTES && task.connectionsConfigured > 1

        if (!canMultiConnect) {
            return@coroutineScope downloadSingleStream(
                task = task,
                targetFile = targetFile,
                headers = headers,
                proxyConfig = proxyConfig,
                perTaskLimiter = perTaskLimiter,
                callback = callback
            )
        }

        val plannedChunks = if (existingChunks.isNotEmpty() && isChunkPlanValid(existingChunks, totalBytes)) {
            reconcileChunksWithDisk(task.id, existingChunks)
        } else {
            val fresh = planChunks(task.id, totalBytes, task.connectionsConfigured)
            callback.onChunksInitialized(fresh)
            fresh
        }

        val totalDownloaded = AtomicLong(plannedChunks.sumOf { it.downloadedBytes })
        val activeWorkers = AtomicInteger(0)
        val lastProgressPushMs = AtomicLong(0L)
        val progressLock = Mutex()
        val throttleSignal = AtomicInteger(0) // Incremented on 429 or severe slowdown

        val pendingChunks = plannedChunks.filter { !it.completed }
        if (pendingChunks.isNotEmpty()) {
            val concurrency = task.connectionsConfigured.coerceIn(1, MAX_CONNECTIONS)
            val semaphoreMutex = Mutex()
            var nextIdx = 0

            val workers = (0 until min(concurrency, pendingChunks.size)).map { workerSlot ->
                async(Dispatchers.IO) {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        // Adaptive throttling: if server returned 429, pause extra worker slots gracefully
                        if (throttleSignal.get() > 0 && workerSlot >= 2) {
                            delay(500L)
                            continue
                        }
                        val chunk = semaphoreMutex.withLock {
                            if (nextIdx >= pendingChunks.size) null else pendingChunks[nextIdx++]
                        } ?: break

                        activeWorkers.incrementAndGet()
                        try {
                            downloadChunkWithRetry(
                                task = task,
                                chunk = chunk,
                                headers = headers,
                                proxyConfig = proxyConfig,
                                perTaskLimiter = perTaskLimiter,
                                totalDownloaded = totalDownloaded,
                                totalBytes = totalBytes,
                                activeWorkers = activeWorkers,
                                lastProgressPushMs = lastProgressPushMs,
                                progressLock = progressLock,
                                throttleSignal = throttleSignal,
                                callback = callback
                            )
                        } finally {
                            activeWorkers.decrementAndGet()
                        }
                    }
                }
            }
            workers.awaitAll()
        }

        // Verify exact byte count across all chunks before assembling
        val verifiedTotal = plannedChunks.sumOf { storageManager.partialPartFile(task.id, it.chunkIndex).length() }
        if (verifiedTotal != totalBytes) {
            throw DownloadEngineException(
                DownloadManagerError.StorageError(
                    "Incomplete chunk data ($verifiedTotal / $totalBytes bytes). Tap Retry to resume."
                )
            )
        }

        callback.onMerging()
        assembleChunks(task.id, plannedChunks, targetFile)
        storageManager.cleanTempWorkspace(task.id)
        callback.onProgress(totalBytes, totalBytes, 0)
        totalBytes
    }

    private suspend fun downloadChunkWithRetry(
        task: DownloadTask,
        chunk: DownloadChunk,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        perTaskLimiter: SpeedLimiter,
        totalDownloaded: AtomicLong,
        totalBytes: Long,
        activeWorkers: AtomicInteger,
        lastProgressPushMs: AtomicLong,
        progressLock: Mutex,
        throttleSignal: AtomicInteger,
        callback: ProgressCallback
    ) {
        val partFile = storageManager.partialPartFile(task.id, chunk.chunkIndex)
        var attempt = 0
        val maxAttempts = task.maxRetries.coerceIn(1, 8) + 1

        while (true) {
            currentCoroutineContext().ensureActive()
            val alreadyWritten = if (partFile.exists()) partFile.length() else 0L
            if (alreadyWritten >= chunk.totalBytes) {
                callback.onChunkProgress(chunk.chunkIndex, chunk.totalBytes, true)
                return
            }

            val reqStart = chunk.startByte + alreadyWritten
            val reqEnd = chunk.endByte
            var callRef: okhttp3.Call? = null

            try {
                val ifRange = task.eTag?.takeIf { it.isNotBlank() } ?: task.lastModifiedHeader
                val call = httpEngine.openCall(
                    url = task.finalUrl,
                    headers = headers,
                    cookies = task.cookies,
                    userAgent = task.userAgent,
                    rangeStart = reqStart,
                    rangeEnd = reqEnd,
                    ifRange = ifRange,
                    proxyConfig = proxyConfig
                )
                callRef = call

                call.execute().use { response ->
                    if (response.code == 429) {
                        throttleSignal.incrementAndGet()
                        val err = HttpDownloadEngine.mapHttpError(429, response.header("Retry-After"))
                        throw DownloadEngineException(err)
                    }
                    if (response.code == 200 && reqStart > 0L) {
                        // Server ignored Range / file changed
                        throw DownloadEngineException(
                            DownloadManagerError.HttpError(
                                416,
                                "Server stopped supporting range requests or file changed"
                            )
                        )
                    }
                    if (response.code != 206 && response.code != 200) {
                        throw DownloadEngineException(
                            HttpDownloadEngine.mapHttpError(response.code, response.header("Retry-After"))
                        )
                    }

                    val body = response.body ?: throw DownloadEngineException(
                        DownloadManagerError.NetworkError("Empty response stream")
                    )

                    val expectedRemaining = reqEnd - reqStart + 1L
                    var writtenThisRun = 0L
                    var lastChunkPersistMs = SystemClock.elapsedRealtime()
                    val buffer = ByteArray(IO_BUFFER_SIZE)

                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.seek(alreadyWritten)
                        BufferedInputStream(body.byteStream(), IO_BUFFER_SIZE).use { input ->
                            while (writtenThisRun < expectedRemaining) {
                                currentCoroutineContext().ensureActive()
                                val toRead = min(buffer.size.toLong(), expectedRemaining - writtenThisRun).toInt()
                                val read = input.read(buffer, 0, toRead)
                                if (read == -1) break

                                globalSpeedLimiter.acquire(read)
                                perTaskLimiter.acquire(read)
                                raf.write(buffer, 0, read)
                                writtenThisRun += read
                                val globalSoFar = totalDownloaded.addAndGet(read.toLong())

                                val now = SystemClock.elapsedRealtime()
                                if (now - lastChunkPersistMs >= CHUNK_DB_PERSIST_INTERVAL_MS) {
                                    lastChunkPersistMs = now
                                    callback.onChunkProgress(
                                        chunk.chunkIndex,
                                        alreadyWritten + writtenThisRun,
                                        false
                                    )
                                }
                                if (now - lastProgressPushMs.get() >= PROGRESS_EMIT_INTERVAL_MS) {
                                    progressLock.withLock {
                                        if (now - lastProgressPushMs.get() >= PROGRESS_EMIT_INTERVAL_MS) {
                                            lastProgressPushMs.set(now)
                                            callback.onProgress(globalSoFar, totalBytes, activeWorkers.get())
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val finalLen = partFile.length()
                    if (finalLen >= chunk.totalBytes) {
                        if (throttleSignal.get() > 0) throttleSignal.decrementAndGet()
                        callback.onChunkProgress(chunk.chunkIndex, chunk.totalBytes, true)
                        return
                    } else {
                        throw DownloadEngineException(
                            DownloadManagerError.NetworkError("Stream ended early on chunk ${chunk.chunkIndex + 1}")
                        )
                    }
                }
            } catch (ce: CancellationException) {
                callRef?.cancel()
                val currentLen = if (partFile.exists()) partFile.length() else 0L
                callback.onChunkProgress(chunk.chunkIndex, currentLen.coerceAtMost(chunk.totalBytes), currentLen >= chunk.totalBytes)
                throw ce
            } catch (t: Throwable) {
                val mapped = HttpDownloadEngine.mapThrowable(t)
                attempt++
                if (!HttpDownloadEngine.isRetryable(mapped) || attempt >= maxAttempts) {
                    throw DownloadEngineException(mapped)
                }
                val retryAfterMs = if (mapped is DownloadManagerError.HttpError && mapped.retryAfterSec > 0L) {
                    mapped.retryAfterSec * 1000L
                } else {
                    BASE_RETRY_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(5))
                }
                delay(retryAfterMs.coerceAtMost(MAX_RETRY_DELAY_MS))
            }
        }
    }

    private suspend fun downloadSingleStream(
        task: DownloadTask,
        targetFile: File,
        headers: Map<String, String>,
        proxyConfig: ProxyConfig,
        perTaskLimiter: SpeedLimiter,
        callback: ProgressCallback
    ): Long {
        val tempFile = File(storageManager.resolveTempWorkspace(task.id), "single.part")
        var attempt = 0
        val maxAttempts = task.maxRetries.coerceIn(1, 8) + 1

        while (true) {
            currentCoroutineContext().ensureActive()
            val resumeOffset = if (task.supportsRanges && tempFile.exists()) tempFile.length() else 0L
            if (!task.supportsRanges && tempFile.exists() && attempt > 0) {
                tempFile.delete()
            }
            var callRef: okhttp3.Call? = null

            try {
                val call = httpEngine.openCall(
                    url = task.finalUrl,
                    headers = headers,
                    cookies = task.cookies,
                    userAgent = task.userAgent,
                    rangeStart = if (resumeOffset > 0L) resumeOffset else null,
                    ifRange = task.eTag ?: task.lastModifiedHeader,
                    proxyConfig = proxyConfig
                )
                callRef = call

                call.execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        throw DownloadEngineException(
                            HttpDownloadEngine.mapHttpError(response.code, response.header("Retry-After"))
                        )
                    }
                    val body = response.body ?: throw DownloadEngineException(
                        DownloadManagerError.NetworkError("Empty response stream")
                    )

                    val isAppending = response.code == 206 && resumeOffset > 0L
                    val expectedTotal = when {
                        task.totalBytes > 0L -> task.totalBytes
                        isAppending -> resumeOffset + body.contentLength().coerceAtLeast(0L)
                        else -> body.contentLength()
                    }
                    var downloaded = if (isAppending) resumeOffset else 0L
                    var lastEmitMs = SystemClock.elapsedRealtime()
                    val buffer = ByteArray(IO_BUFFER_SIZE)

                    BufferedOutputStream(FileOutputStream(tempFile, isAppending), IO_BUFFER_SIZE).use { out ->
                        BufferedInputStream(body.byteStream(), IO_BUFFER_SIZE).use { input ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                globalSpeedLimiter.acquire(read)
                                perTaskLimiter.acquire(read)
                                out.write(buffer, 0, read)
                                downloaded += read
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                    lastEmitMs = now
                                    callback.onProgress(downloaded, expectedTotal, 1)
                                }
                            }
                            out.flush()
                        }
                    }

                    callback.onMerging()
                    targetFile.parentFile?.mkdirs()
                    if (targetFile.exists()) targetFile.delete()
                    if (!tempFile.renameTo(targetFile)) {
                        tempFile.copyTo(targetFile, overwrite = true)
                        tempFile.delete()
                    }
                    storageManager.cleanTempWorkspace(task.id)
                    val finalSize = targetFile.length()
                    callback.onProgress(finalSize, finalSize, 0)
                    return finalSize
                }
            } catch (ce: CancellationException) {
                callRef?.cancel()
                val partial = if (tempFile.exists()) tempFile.length() else 0L
                callback.onProgress(partial, task.totalBytes, 0)
                throw ce
            } catch (t: Throwable) {
                val mapped = HttpDownloadEngine.mapThrowable(t)
                attempt++
                if (!HttpDownloadEngine.isRetryable(mapped) || attempt >= maxAttempts) {
                    throw DownloadEngineException(mapped)
                }
                val delayMs = BASE_RETRY_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(5))
                delay(delayMs.coerceAtMost(MAX_RETRY_DELAY_MS))
            }
        }
    }

    private fun reconcileChunksWithDisk(downloadId: Long, chunks: List<DownloadChunk>): List<DownloadChunk> {
        return chunks.map { chunk ->
            val part = storageManager.partialPartFile(downloadId, chunk.chunkIndex)
            val diskBytes = if (part.exists()) part.length().coerceIn(0L, chunk.totalBytes) else 0L
            chunk.copy(
                downloadedBytes = diskBytes,
                completed = diskBytes >= chunk.totalBytes
            )
        }
    }

    private fun assembleChunks(downloadId: Long, chunks: List<DownloadChunk>, targetFile: File) {
        targetFile.parentFile?.mkdirs()
        val tempOutput = File(targetFile.parentFile, ".${targetFile.name}.assembling")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        try {
            BufferedOutputStream(FileOutputStream(tempOutput, false), IO_BUFFER_SIZE).use { out ->
                chunks.sortedBy { it.chunkIndex }.forEach { chunk ->
                    val part = storageManager.partialPartFile(downloadId, chunk.chunkIndex)
                    BufferedInputStream(FileInputStream(part), IO_BUFFER_SIZE).use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                        }
                    }
                }
                out.flush()
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempOutput.renameTo(targetFile)) {
                tempOutput.copyTo(targetFile, overwrite = true)
                tempOutput.delete()
            }
        } catch (e: Exception) {
            tempOutput.delete()
            throw DownloadEngineException(
                DownloadManagerError.StorageError("Failed to assemble downloaded file: ${e.message}")
            )
        }
    }

    companion object {
        const val MIN_MULTI_CONN_BYTES = 512L * 1024L // 512 KB threshold
        const val MAX_CONNECTIONS = 16
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_EMIT_INTERVAL_MS = 250L
        private const val CHUNK_DB_PERSIST_INTERVAL_MS = 1000L
        private const val BASE_RETRY_DELAY_MS = 600L
        private const val MAX_RETRY_DELAY_MS = 15_000L

        /**
         * Plans strictly contiguous, non-overlapping, inclusive byte ranges `[startByte, endByte]`
         * that cover `0..(totalBytes - 1)` completely with zero gaps or overlaps.
         */
        fun planChunks(downloadId: Long, totalBytes: Long, requestedConnections: Int): List<DownloadChunk> {
            if (totalBytes <= 0L) return emptyList()
            val maxBySize = (totalBytes / (256L * 1024L)).toInt().coerceAtLeast(1)
            val count = requestedConnections.coerceIn(1, MAX_CONNECTIONS).coerceAtMost(maxBySize)
            val baseSize = totalBytes / count
            val remainder = totalBytes % count

            val chunks = ArrayList<DownloadChunk>(count)
            var cursor = 0L
            for (i in 0 until count) {
                val extra = if (i < remainder) 1L else 0L
                val length = baseSize + extra
                val start = cursor
                val end = cursor + length - 1L
                chunks.add(
                    DownloadChunk(
                        downloadId = downloadId,
                        chunkIndex = i,
                        startByte = start,
                        endByte = end,
                        downloadedBytes = 0L,
                        completed = false
                    )
                )
                cursor = end + 1L
            }
            return chunks
        }

        fun isChunkPlanValid(chunks: List<DownloadChunk>, totalBytes: Long): Boolean {
            if (chunks.isEmpty() || totalBytes <= 0L) return false
            val sorted = chunks.sortedBy { it.chunkIndex }
            var expectedStart = 0L
            for (c in sorted) {
                if (c.startByte != expectedStart || c.endByte < c.startByte) return false
                expectedStart = c.endByte + 1L
            }
            return expectedStart == totalBytes
        }
    }
}
