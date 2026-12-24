package com.example.downloader.engine

import android.content.Context
import com.example.data.network.NetworkMonitor
import com.example.downloader.analytics.DownloadAnalytics
import com.example.downloader.data.DownloadChunkEntity
import com.example.downloader.data.DownloadDao
import com.example.downloader.data.DownloadEntity
import com.example.downloader.data.DownloadPreferences
import com.example.downloader.detector.VideoDetectionEngine
import com.example.downloader.plugins.MediaPluginRegistry
import com.example.downloader.plugins.PluginUpdateManager
import com.example.downloader.model.DownloadAnalyticsSnapshot
import com.example.downloader.model.DownloadCategory
import com.example.downloader.model.DownloadChunk
import com.example.downloader.model.DownloadManagerError
import com.example.downloader.model.DownloadRequestSpec
import com.example.downloader.model.DownloadSettings
import com.example.downloader.model.DownloadStatus
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.StreamProtocol
import com.example.downloader.mux.AndroidMediaRemuxer
import com.example.downloader.network.DownloadEngineException
import com.example.downloader.network.HttpDownloadEngine
import com.example.downloader.service.DownloadForegroundService
import com.example.downloader.storage.DownloadStorageManager
import com.example.downloader.streaming.StreamDownloadEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Facade & Queue Manager orchestrating SiteHub's modular download engine:
 * - Room persistence (`DownloadDao`) for queue, chunk offsets, metadata, and history.
 * - Multi-connection HTTP downloads (`MultiConnectionEngine`) + HLS/DASH (`StreamDownloadEngine`).
 * - Real-time speed analytics & token-bucket global/per-task rate limiting.
 * - Crash/restart recovery, duplicate detection, SHA-256 verification, and scheduled Wi-Fi queue.
 */
class SiteHubDownloadManager(
    private val context: Context,
    okHttpClient: OkHttpClient,
    private val dao: DownloadDao,
    val preferences: DownloadPreferences,
    private val networkMonitor: NetworkMonitor
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val storageManager = DownloadStorageManager(context)
    val httpEngine = HttpDownloadEngine(okHttpClient)
    val mediaRemuxer = AndroidMediaRemuxer()
    val pluginRegistry = MediaPluginRegistry(httpEngine)
    val pluginUpdater = PluginUpdateManager(context, pluginRegistry, httpEngine)
    val videoDetector = VideoDetectionEngine(httpEngine)
    val analytics = DownloadAnalytics()

    private val globalSpeedLimiter = SpeedLimiter(0L)
    private val multiEngine = MultiConnectionEngine(httpEngine, storageManager, globalSpeedLimiter)
    private val streamEngine = StreamDownloadEngine(httpEngine, storageManager, mediaRemuxer, globalSpeedLimiter)

    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val liveState = ConcurrentHashMap<Long, LiveTaskMetrics>()
    private val queueMutex = Mutex()
    private val liveTick = MutableStateFlow(0L)

    private val _analyticsFlow = MutableStateFlow(DownloadAnalyticsSnapshot())
    val analyticsFlow: StateFlow<DownloadAnalyticsSnapshot> = _analyticsFlow.asStateFlow()

    private val _duplicateEvents = MutableStateFlow<DuplicateNotice?>(null)
    val duplicateEvents: StateFlow<DuplicateNotice?> = _duplicateEvents.asStateFlow()

    data class LiveTaskMetrics(
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = -1L,
        val speedBps: Long = 0L,
        val avgSpeedBps: Long = 0L,
        val peakSpeedBps: Long = 0L,
        val etaSec: Long = -1L,
        val activeConnections: Int = 0,
        val completedSegments: Int = 0,
        val totalSegments: Int = 0
    )

    data class DuplicateNotice(val existingId: Long, val fileName: String, val url: String)

    val settingsFlow: Flow<DownloadSettings> = preferences.settingsFlow

    val tasksFlow: Flow<List<DownloadTask>> = combine(
        dao.observeAll(),
        dao.observeAllChunks(),
        liveTick
    ) { entities, chunkEntities, _ ->
        val chunksById = chunkEntities.groupBy { it.downloadId }
        val tasks = entities.map { entity ->
            val live = liveState[entity.id]
            val chunks = chunksById[entity.id]?.map { it.toModel() }.orEmpty()
            val downloaded = if (entity.status == DownloadStatus.COMPLETED.name) {
                entity.downloadedBytes
            } else {
                live?.downloadedBytes?.takeIf { it >= entity.downloadedBytes } ?: entity.downloadedBytes
            }
            val total = if (live != null && live.totalBytes > 0L) live.totalBytes else entity.totalBytes
            val speed = if (live != null && isStatusActiveName(entity.status)) live.speedBps else 0L
            val eta = if (speed > 0L && total > 0L) {
                DownloadAnalytics.computeEtaSeconds((total - downloaded).coerceAtLeast(0L), speed)
            } else {
                -1L
            }
            entity.toModel(
                chunks = chunks,
                liveSpeedBps = speed,
                liveEtaSeconds = eta,
                liveConnectionsActive = live?.activeConnections ?: 0
            ).copy(
                downloadedBytes = downloaded,
                totalBytes = total,
                avgSpeedBytesPerSec = live?.avgSpeedBps?.takeIf { it > 0L } ?: entity.avgSpeedBytesPerSec,
                peakSpeedBytesPerSec = maxOf(live?.peakSpeedBps ?: 0L, entity.peakSpeedBytesPerSec),
                completedSegments = live?.completedSegments?.takeIf { it > 0 } ?: entity.completedSegments,
                totalSegments = live?.totalSegments?.takeIf { it > 0 } ?: entity.totalSegments
            )
        }
        _analyticsFlow.value = analytics.sampleGlobal(tasks)
        tasks
    }

    init {
        videoDetector.attachDao(dao)
        videoDetector.attachPluginRegistry(pluginRegistry)
        scope.launch {
            runCatching { pluginUpdater.loadInstalledRulePack() }
        }
        scope.launch {
            preferences.settingsFlow.collect { settings ->
                globalSpeedLimiter.bytesPerSecondLimit = settings.globalSpeedLimitBytesPerSec
            }
        }
        scope.launch {
            recoverAfterRestart()
        }
        scope.launch {
            // Periodic scheduler & analytics refresh ticker
            while (true) {
                delay(500L)
                if (activeJobs.isNotEmpty()) {
                    liveTick.value = System.currentTimeMillis()
                }
                if (System.currentTimeMillis() % 4000L < 550L) {
                    scheduleNextFromQueue()
                }
            }
        }
        scope.launch {
            networkMonitor.reconnectedEvents.collect {
                scheduleNextFromQueue()
            }
        }
    }

    private suspend fun recoverAfterRestart() {
        val interrupted = dao.getInterruptedActive()
        interrupted.forEach { entity ->
            dao.updateStatus(entity.id, DownloadStatus.PAUSED.name, "Paused after app restart — tap Resume")
        }
        scheduleNextFromQueue()
    }

    suspend fun enqueue(spec: DownloadRequestSpec, allowDuplicate: Boolean = false): Long = withContext(Dispatchers.IO) {
        val cleanUrl = spec.url.trim()
        if (!allowDuplicate) {
            val existing = dao.findByUrl(cleanUrl)
            if (existing != null) {
                _duplicateEvents.value = DuplicateNotice(existing.id, existing.fileName, cleanUrl)
                return@withContext existing.id
            }
        }

        val settings = preferences.getSettings()
        val protocol = when {
            spec.protocol != StreamProtocol.HTTP -> spec.protocol
            cleanUrl.substringBefore('?').endsWith(".m3u8", true) -> StreamProtocol.HLS
            cleanUrl.substringBefore('?').endsWith(".mpd", true) -> StreamProtocol.DASH
            else -> StreamProtocol.HTTP
        }
        val baseName = spec.fileName?.takeIf { it.isNotBlank() }
            ?: HttpDownloadEngine.resolveFileName(cleanUrl, null, spec.mimeType)
        val fileName = if (protocol != StreamProtocol.HTTP && !baseName.contains('.')) {
            "$baseName.mp4"
        } else {
            DownloadStorageManager.sanitizeFileName(baseName)
        }
        val category = spec.category ?: if (protocol != StreamProtocol.HTTP) {
            DownloadCategory.VIDEO
        } else {
            DownloadCategory.inferFromFile(fileName, spec.mimeType)
        }
        val dir = storageManager.resolveDownloadDir(settings.customSubDirectory)
        val initialStatus = if (spec.scheduledAtMs > System.currentTimeMillis() || spec.wifiOnly && networkMonitor.status.value.isMetered) {
            DownloadStatus.SCHEDULED
        } else {
            DownloadStatus.QUEUED
        }

        val entity = DownloadEntity(
            url = cleanUrl,
            finalUrl = cleanUrl,
            fileName = fileName,
            directoryPath = dir.absolutePath,
            mimeType = spec.mimeType,
            category = category.name,
            protocol = protocol.name,
            status = initialStatus.name,
            connectionsConfigured = spec.connections.coerceIn(1, 16),
            headersJson = HttpDownloadEngine.encodeHeadersJson(spec.headers),
            cookies = spec.cookies?.takeIf { it.isNotBlank() },
            userAgent = spec.userAgent?.takeIf { it.isNotBlank() } ?: settings.customUserAgent.takeIf { it.isNotBlank() },
            speedLimitBytesPerSec = spec.speedLimitBytesPerSec.coerceAtLeast(0L),
            maxRetries = settings.autoRetryCount,
            scheduledAtMs = spec.scheduledAtMs,
            wifiOnly = spec.wifiOnly,
            thumbnailUrl = spec.thumbnailUrl,
            qualityLabel = spec.selectedQualityLabel,
            audioTrackUrl = spec.selectedAudioUrl,
            subtitleTrackUrl = spec.selectedSubtitleUrl,
            totalSegments = spec.totalSegmentsHint,
            expectedSha256 = spec.expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        )

        val id = dao.insert(entity)
        liveTick.value = System.currentTimeMillis()
        scheduleNextFromQueue()
        id
    }

    fun consumeDuplicateNotice() {
        _duplicateEvents.value = null
    }

    fun pause(downloadId: Long) {
        scope.launch {
            activeJobs.remove(downloadId)?.cancel()
            analytics.onTaskStopped(downloadId)
            liveState.remove(downloadId)
            val entity = dao.getById(downloadId) ?: return@launch
            if (entity.status != DownloadStatus.COMPLETED.name) {
                dao.updateStatus(downloadId, DownloadStatus.PAUSED.name, null)
            }
            liveTick.value = System.currentTimeMillis()
            scheduleNextFromQueue()
        }
    }

    fun resume(downloadId: Long) {
        scope.launch {
            val entity = dao.getById(downloadId) ?: return@launch
            if (entity.status == DownloadStatus.COMPLETED.name) return@launch
            dao.updateStatus(downloadId, DownloadStatus.QUEUED.name, null)
            liveTick.value = System.currentTimeMillis()
            scheduleNextFromQueue()
        }
    }

    fun retry(downloadId: Long) {
        scope.launch {
            val entity = dao.getById(downloadId) ?: return@launch
            dao.updateStatus(downloadId, DownloadStatus.QUEUED.name, null)
            liveTick.value = System.currentTimeMillis()
            scheduleNextFromQueue()
        }
    }

    fun cancel(downloadId: Long) {
        scope.launch {
            activeJobs.remove(downloadId)?.cancel()
            analytics.onTaskStopped(downloadId)
            liveState.remove(downloadId)
            storageManager.cleanTempWorkspace(downloadId)
            dao.deleteChunksForDownload(downloadId)
            dao.updateStatus(downloadId, DownloadStatus.CANCELED.name, "Canceled by user")
            liveTick.value = System.currentTimeMillis()
            scheduleNextFromQueue()
        }
    }

    fun delete(downloadId: Long, deleteFileOnDisk: Boolean = true) {
        scope.launch {
            activeJobs.remove(downloadId)?.cancel()
            analytics.onTaskStopped(downloadId)
            liveState.remove(downloadId)
            val entity = dao.getById(downloadId)
            if (deleteFileOnDisk && entity != null) {
                storageManager.deleteFileSafely(entity.filePath)
            }
            storageManager.cleanTempWorkspace(downloadId)
            dao.deleteById(downloadId)
            liveTick.value = System.currentTimeMillis()
        }
    }

    fun pauseAll() {
        scope.launch {
            activeJobs.keys.toList().forEach { id ->
                activeJobs.remove(id)?.cancel()
                analytics.onTaskStopped(id)
                liveState.remove(id)
                dao.updateStatus(id, DownloadStatus.PAUSED.name, null)
            }
            liveTick.value = System.currentTimeMillis()
        }
    }

    fun resumeAll() {
        scope.launch {
            dao.getAll()
                .filter { it.status == DownloadStatus.PAUSED.name || it.status == DownloadStatus.FAILED.name }
                .forEach { entity ->
                    dao.updateStatus(entity.id, DownloadStatus.QUEUED.name, null)
                }
            liveTick.value = System.currentTimeMillis()
            scheduleNextFromQueue()
        }
    }

    fun clearHistory() {
        scope.launch {
            dao.clearHistory()
            liveTick.value = System.currentTimeMillis()
        }
    }

    suspend fun verifySha256(downloadId: Long): Result<Pair<String, Boolean?>> = withContext(Dispatchers.IO) {
        val entity = dao.getById(downloadId) ?: return@withContext Result.failure(IllegalStateException("Download not found"))
        val file = File(entity.filePath)
        if (!file.exists()) return@withContext Result.failure(IllegalStateException("File missing on disk"))
        val actual = storageManager.computeSha256(file)
        val expected = entity.expectedSha256?.trim()?.lowercase()
        val verified = if (!expected.isNullOrBlank()) actual.equals(expected, ignoreCase = true) else null
        dao.updateIntegrity(downloadId, actual, verified)
        liveTick.value = System.currentTimeMillis()
        Result.success(actual to verified)
    }

    private suspend fun scheduleNextFromQueue() = queueMutex.withLock {
        val settings = preferences.getSettings()
        val maxActive = settings.maxSimultaneousDownloads.coerceIn(1, 6)
        val now = System.currentTimeMillis()
        val netStatus = networkMonitor.status.value

        if (activeJobs.size >= maxActive) return@withLock
        val pending = dao.getPendingQueue()
        for (entity in pending) {
            if (activeJobs.size >= maxActive) break
            if (activeJobs.containsKey(entity.id)) continue
            if (entity.scheduledAtMs > now) continue
            if ((entity.wifiOnly || (entity.status == DownloadStatus.SCHEDULED.name && settings.wifiOnlyScheduled)) && netStatus.isMetered) {
                continue
            }
            launchWorker(entity.id, settings)
        }
    }

    private fun launchWorker(downloadId: Long, settings: DownloadSettings) {
        val job = scope.launch {
            try {
                executeDownload(downloadId, settings)
            } catch (_: CancellationException) {
                // Status updated by caller (pause/cancel)
            } catch (t: Throwable) {
                val mapped = HttpDownloadEngine.mapThrowable(t)
                dao.updateStatus(downloadId, DownloadStatus.FAILED.name, mapped.userMessage)
            } finally {
                activeJobs.remove(downloadId)
                analytics.onTaskStopped(downloadId)
                liveState.remove(downloadId)
                liveTick.value = System.currentTimeMillis()
                scheduleNextFromQueue()
            }
        }
        activeJobs[downloadId] = job
        DownloadForegroundService.start(context)
    }

    private suspend fun executeDownload(downloadId: Long, settings: DownloadSettings) {
        val entity = dao.getById(downloadId) ?: return
        val headers = HttpDownloadEngine.parseHeadersJson(entity.headersJson)
        val proxyConfig = settings.proxyConfig
        val outputDir = File(entity.directoryPath.ifBlank { storageManager.resolveDownloadDir(settings.customSubDirectory).absolutePath })
        outputDir.mkdirs()

        dao.updateStatus(downloadId, DownloadStatus.PROBING.name, null)
        liveTick.value = System.currentTimeMillis()

        val protocol = runCatching { StreamProtocol.valueOf(entity.protocol) }.getOrDefault(StreamProtocol.HTTP)
        if (protocol == StreamProtocol.HLS || protocol == StreamProtocol.DASH) {
            val taskModel = entity.toModel()
            analytics.onTaskStarted(downloadId, entity.downloadedBytes)
            dao.updateStatus(downloadId, DownloadStatus.DOWNLOADING.name, null)
            val result = streamEngine.downloadStream(
                task = taskModel,
                outputDir = outputDir,
                headers = headers,
                proxyConfig = proxyConfig,
                callback = object : StreamDownloadEngine.StreamProgressCallback {
                    override suspend fun onProgress(
                        downloadedBytes: Long,
                        estimatedTotalBytes: Long,
                        completedSegments: Int,
                        totalSegments: Int,
                        activeConnections: Int
                    ) {
                        val (cur, avg, peak) = analytics.recordBytes(downloadId, downloadedBytes)
                        liveState[downloadId] = LiveTaskMetrics(
                            downloadedBytes = downloadedBytes,
                            totalBytes = estimatedTotalBytes,
                            speedBps = cur,
                            avgSpeedBps = avg,
                            peakSpeedBps = peak,
                            activeConnections = activeConnections,
                            completedSegments = completedSegments,
                            totalSegments = totalSegments
                        )
                        dao.updateProgress(downloadId, downloadedBytes, estimatedTotalBytes, avg, peak, completedSegments, totalSegments)
                        liveTick.value = System.currentTimeMillis()
                    }

                    override suspend fun onMerging() {
                        dao.updateStatus(downloadId, DownloadStatus.MERGING.name, null)
                        liveTick.value = System.currentTimeMillis()
                    }
                }
            )
            finalizeCompleted(entity, result.outputFile, result.finalSizeBytes, settings)
            return
        }

        // Standard HTTP / multi-connection flow
        val probeMeta = httpEngine.probe(entity.url, headers, entity.cookies, entity.userAgent, proxyConfig)
            .getOrElse { throw it }

        // Check remote identity on resume
        val existingChunks = dao.getChunksForDownload(downloadId).map { it.toModel() }
        val fileChanged = HttpDownloadEngine.isRemoteIdentityChanged(
            savedETag = entity.eTag,
            savedLastModified = entity.lastModifiedHeader,
            currentETag = probeMeta.eTag,
            currentLastModified = probeMeta.lastModified
        )
        val effectiveChunks = if (fileChanged) {
            storageManager.cleanTempWorkspace(downloadId)
            dao.deleteChunksForDownload(downloadId)
            emptyList()
        } else {
            existingChunks
        }

        if (probeMeta.contentLength > 0L && !storageManager.hasEnoughSpace(outputDir, probeMeta.contentLength)) {
            throw DownloadEngineException(DownloadManagerError.StorageError("Insufficient storage space on device"))
        }

        val resolvedName = if (entity.fileName.startsWith("download_")) {
            probeMeta.suggestedFileName
        } else {
            DownloadStorageManager.ensureExtension(entity.fileName, probeMeta.contentType)
        }
        val targetFile = if (entity.filePath.isNotBlank() && !fileChanged) {
            File(entity.filePath)
        } else {
            storageManager.allocateUniqueFile(outputDir, resolvedName)
        }
        val category = DownloadCategory.inferFromFile(targetFile.name, probeMeta.contentType ?: entity.mimeType)

        dao.updateMetadata(
            id = downloadId,
            finalUrl = probeMeta.finalUrl,
            fileName = targetFile.name,
            filePath = targetFile.absolutePath,
            directoryPath = outputDir.absolutePath,
            mimeType = probeMeta.contentType ?: entity.mimeType,
            category = category.name,
            totalBytes = probeMeta.contentLength,
            supportsRanges = probeMeta.supportsRanges,
            eTag = probeMeta.eTag,
            lastModifiedHeader = probeMeta.lastModified
        )

        val updatedEntity = dao.getById(downloadId) ?: return
        val startBytes = effectiveChunks.sumOf { it.downloadedBytes }
        analytics.onTaskStarted(downloadId, startBytes)
        dao.updateStatus(downloadId, DownloadStatus.DOWNLOADING.name, null)

        val finalSize = multiEngine.download(
            task = updatedEntity.toModel(chunks = effectiveChunks),
            targetFile = targetFile,
            headers = headers,
            proxyConfig = proxyConfig,
            existingChunks = effectiveChunks,
            callback = object : MultiConnectionEngine.ProgressCallback {
                override suspend fun onChunksInitialized(chunks: List<DownloadChunk>) {
                    dao.deleteChunksForDownload(downloadId)
                    dao.insertChunks(
                        chunks.map {
                            DownloadChunkEntity(
                                downloadId = downloadId,
                                chunkIndex = it.chunkIndex,
                                startByte = it.startByte,
                                endByte = it.endByte,
                                downloadedBytes = it.downloadedBytes,
                                completed = it.completed
                            )
                        }
                    )
                }

                override suspend fun onChunkProgress(chunkIndex: Int, downloadedBytes: Long, completed: Boolean) {
                    dao.updateChunkProgress(downloadId, chunkIndex, downloadedBytes, completed)
                }

                override suspend fun onProgress(downloadedBytes: Long, totalBytes: Long, activeConnections: Int) {
                    val (cur, avg, peak) = analytics.recordBytes(downloadId, downloadedBytes)
                    liveState[downloadId] = LiveTaskMetrics(
                        downloadedBytes = downloadedBytes,
                        totalBytes = totalBytes,
                        speedBps = cur,
                        avgSpeedBps = avg,
                        peakSpeedBps = peak,
                        activeConnections = activeConnections
                    )
                    dao.updateProgress(downloadId, downloadedBytes, totalBytes, avg, peak, 0, 0)
                    liveTick.value = System.currentTimeMillis()
                }

                override suspend fun onMerging() {
                    dao.updateStatus(downloadId, DownloadStatus.MERGING.name, null)
                    liveTick.value = System.currentTimeMillis()
                }
            }
        )

        finalizeCompleted(updatedEntity, targetFile, finalSize, settings)
    }

    private suspend fun finalizeCompleted(
        entity: DownloadEntity,
        file: File,
        finalSize: Long,
        settings: DownloadSettings
    ) {
        var sha: String? = null
        var verified: Boolean? = null
        val expected = entity.expectedSha256?.trim()?.lowercase()
        if (settings.autoVerifySha256 || !expected.isNullOrBlank()) {
            sha = storageManager.computeSha256(file)
            if (!expected.isNullOrBlank()) {
                verified = sha.equals(expected, ignoreCase = true)
            }
        }
        dao.deleteChunksForDownload(entity.id)
        dao.markCompleted(
            id = entity.id,
            finalBytes = finalSize,
            filePath = file.absolutePath,
            fileName = file.name,
            actualSha256 = sha,
            sha256Verified = verified
        )
        if (verified == false) {
            dao.updateStatus(
                entity.id,
                DownloadStatus.FAILED.name,
                "SHA-256 mismatch (expected ${expected?.take(12)}…, got ${sha?.take(12)}…)"
            )
        }
        liveTick.value = System.currentTimeMillis()
    }

    private fun isStatusActiveName(status: String): Boolean =
        status == DownloadStatus.DOWNLOADING.name ||
            status == DownloadStatus.PROBING.name ||
            status == DownloadStatus.MERGING.name
}
