package com.example.downloader.analytics

import android.os.SystemClock
import com.example.downloader.model.DownloadAnalyticsSnapshot
import com.example.downloader.model.DownloadStatus
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.SpeedSample
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Real-time download speed analytics engine computed strictly from actual downloaded bytes and
 * monotonic elapsed timestamps ([SystemClock.elapsedRealtime]).
 */
class DownloadAnalytics(
    private val maxHistorySamples: Int = 60
) {
    private class TaskSpeedTracker(
        var lastBytes: Long = 0L,
        var lastTimeMs: Long = SystemClock.elapsedRealtime(),
        var startedAtMs: Long = SystemClock.elapsedRealtime(),
        var sessionStartBytes: Long = 0L,
        var emaSpeedBps: Double = 0.0,
        var peakSpeedBps: Long = 0L
    )

    private val trackers = ConcurrentHashMap<Long, TaskSpeedTracker>()
    private val historyLock = Any()
    private val speedHistory = ArrayDeque<SpeedSample>(maxHistorySamples + 2)
    private val peakGlobalSpeed = AtomicLong(0L)
    private var lastGlobalTickMs: Long = 0L

    fun onTaskStarted(taskId: Long, initialBytes: Long) {
        val now = SystemClock.elapsedRealtime()
        trackers[taskId] = TaskSpeedTracker(
            lastBytes = initialBytes,
            lastTimeMs = now,
            startedAtMs = now,
            sessionStartBytes = initialBytes
        )
    }

    fun onTaskStopped(taskId: Long) {
        trackers.remove(taskId)
    }

    fun currentSpeedOf(taskId: Long): Long =
        trackers[taskId]?.emaSpeedBps?.toLong() ?: 0L

    fun averageSpeedOf(taskId: Long, currentTotalBytes: Long): Long {
        val t = trackers[taskId] ?: return 0L
        val elapsedMs = (SystemClock.elapsedRealtime() - t.startedAtMs).coerceAtLeast(1L)
        val delta = (currentTotalBytes - t.sessionStartBytes).coerceAtLeast(0L)
        return (delta * 1000L) / elapsedMs
    }

    fun peakSpeedOf(taskId: Long): Long =
        trackers[taskId]?.peakSpeedBps ?: 0L

    /**
     * Records actual downloaded bytes and returns (currentBps, avgBps, peakBps).
     */
    fun recordBytes(taskId: Long, totalDownloadedBytes: Long): Triple<Long, Long, Long> {
        val now = SystemClock.elapsedRealtime()
        val t = trackers.getOrPut(taskId) {
            TaskSpeedTracker(
                lastBytes = totalDownloadedBytes,
                lastTimeMs = now,
                startedAtMs = now,
                sessionStartBytes = totalDownloadedBytes
            )
        }

        val dtMs = now - t.lastTimeMs
        if (dtMs >= 200L) {
            val dBytes = (totalDownloadedBytes - t.lastBytes).coerceAtLeast(0L)
            val instantBps = (dBytes.toDouble() * 1000.0) / dtMs.toDouble()
            // Exponential moving average gives crisp yet stable real-time speed readings
            t.emaSpeedBps = if (t.emaSpeedBps <= 0.0) {
                instantBps
            } else {
                (t.emaSpeedBps * 0.55) + (instantBps * 0.45)
            }
            val current = t.emaSpeedBps.toLong()
            if (current > t.peakSpeedBps) t.peakSpeedBps = current
            t.lastBytes = totalDownloadedBytes
            t.lastTimeMs = now
        }

        val avg = averageSpeedOf(taskId, totalDownloadedBytes)
        return Triple(t.emaSpeedBps.toLong(), avg, t.peakSpeedBps)
    }

    fun sampleGlobal(tasks: List<DownloadTask>): DownloadAnalyticsSnapshot {
        var active = 0
        var queued = 0
        var completed = 0
        var failed = 0
        var paused = 0
        var totalSpeed = 0L
        var totalDownloaded = 0L
        var totalRemaining = 0L
        var activeAvgSum = 0L

        for (task in tasks) {
            totalDownloaded += task.downloadedBytes.coerceAtLeast(0L)
            when (task.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.PROBING, DownloadStatus.MERGING -> {
                    active++
                    totalSpeed += task.speedBytesPerSec.coerceAtLeast(0L)
                    activeAvgSum += task.avgSpeedBytesPerSec.coerceAtLeast(0L)
                    if (task.totalBytes > 0L) {
                        totalRemaining += (task.totalBytes - task.downloadedBytes).coerceAtLeast(0L)
                    }
                }
                DownloadStatus.QUEUED, DownloadStatus.SCHEDULED -> {
                    queued++
                    if (task.totalBytes > 0L) {
                        totalRemaining += (task.totalBytes - task.downloadedBytes).coerceAtLeast(0L)
                    }
                }
                DownloadStatus.COMPLETED -> completed++
                DownloadStatus.FAILED -> failed++
                DownloadStatus.PAUSED -> {
                    paused++
                    if (task.totalBytes > 0L) {
                        totalRemaining += (task.totalBytes - task.downloadedBytes).coerceAtLeast(0L)
                    }
                }
                DownloadStatus.CANCELED -> Unit
            }
        }

        if (totalSpeed > peakGlobalSpeed.get()) {
            peakGlobalSpeed.set(totalSpeed)
        }

        val now = SystemClock.elapsedRealtime()
        val snapshotHistory: List<SpeedSample>
        synchronized(historyLock) {
            if (now - lastGlobalTickMs >= 400L || speedHistory.isEmpty()) {
                lastGlobalTickMs = now
                speedHistory.addLast(SpeedSample(System.currentTimeMillis(), totalSpeed))
                while (speedHistory.size > maxHistorySamples) {
                    speedHistory.removeFirst()
                }
            }
            snapshotHistory = speedHistory.toList()
        }

        val etaSec = if (totalSpeed > 0L && totalRemaining > 0L) {
            totalRemaining / totalSpeed
        } else {
            -1L
        }

        val avgGlobal = when {
            active > 0 && activeAvgSum > 0L -> activeAvgSum
            snapshotHistory.any { it.bytesPerSec > 0L } -> {
                val nonZero = snapshotHistory.filter { it.bytesPerSec > 0L }
                nonZero.sumOf { it.bytesPerSec } / nonZero.size
            }
            else -> 0L
        }

        return DownloadAnalyticsSnapshot(
            activeCount = active,
            queuedCount = queued,
            completedCount = completed,
            failedCount = failed,
            pausedCount = paused,
            totalSpeedBytesPerSec = totalSpeed,
            averageSpeedBytesPerSec = avgGlobal,
            peakSpeedBytesPerSec = peakGlobalSpeed.get(),
            totalDownloadedBytes = totalDownloaded,
            totalRemainingBytes = totalRemaining,
            estimatedEtaSeconds = etaSec,
            speedHistory = snapshotHistory
        )
    }

    fun resetPeak() {
        peakGlobalSpeed.set(0L)
        synchronized(historyLock) {
            speedHistory.clear()
        }
    }

    companion object {
        fun computeEtaSeconds(remainingBytes: Long, speedBytesPerSec: Long): Long {
            if (remainingBytes <= 0L || speedBytesPerSec <= 0L) return -1L
            return remainingBytes / speedBytesPerSec
        }
    }
}
