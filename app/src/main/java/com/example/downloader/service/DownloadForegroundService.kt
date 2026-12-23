package com.example.downloader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.R
import com.example.SiteHubApp
import com.example.downloader.util.DownloadFormatters
import com.example.ui.downloads.DownloadsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Foreground download service (`foregroundServiceType="dataSync"`) keeping active multi-connection
 * and HLS/DASH downloads running reliably when SiteHub is backgrounded.
 */
class DownloadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                serviceScope.launch {
                    (application as SiteHubApp).downloadManager.pauseAll()
                    stopForegroundAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }
        }

        val initial = buildNotification(
            title = getString(R.string.dl_notif_preparing),
            content = getString(R.string.dl_notif_starting),
            progress = -1
        )
        startForegroundCompat(initial)
        startMonitoring()
        return START_STICKY
    }

    private fun startMonitoring() {
        if (monitorJob?.isActive == true) return
        val manager = (application as SiteHubApp).downloadManager
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        monitorJob = serviceScope.launch {
            while (true) {
                val tasks = manager.tasksFlow.first()
                val active = tasks.filter { it.status.isActive }
                if (active.isEmpty()) {
                    stopForegroundAndSelf()
                    break
                }
                val totalSpeed = active.sumOf { it.speedBytesPerSec }
                val totalBytes = active.sumOf { it.totalBytes.coerceAtLeast(0L) }
                val downloaded = active.sumOf { it.downloadedBytes }
                val progress = if (totalBytes > 0L) {
                    ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                } else {
                    -1
                }
                val title = if (active.size == 1) {
                    active.first().fileName
                } else {
                    getString(R.string.dl_notif_active_multi, active.size)
                }
                val content = buildString {
                    append(DownloadFormatters.formatSpeed(totalSpeed))
                    if (progress >= 0) append(" • $progress%")
                    append(" • ")
                    append(DownloadFormatters.formatBytes(downloaded))
                    if (totalBytes > 0L) {
                        append(" / ")
                        append(DownloadFormatters.formatBytes(totalBytes))
                    }
                }
                nm.notify(NOTIFICATION_ID, buildNotification(title, content, progress))
                delay(1000L)
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundAndSelf() {
        monitorJob?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(title: String, content: String, progress: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            DownloadsActivity.createIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadForegroundService::class.java).setAction(ACTION_PAUSE_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setProgress(100, progress.coerceAtLeast(0), progress < 0)
            .addAction(R.drawable.ic_pause, getString(R.string.dl_action_pause_all), pauseIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.dl_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.dl_notif_channel_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "sitehub_downloads_channel"
        private const val NOTIFICATION_ID = 4201
        private const val ACTION_PAUSE_ALL = "com.example.downloader.ACTION_PAUSE_ALL"
        private const val ACTION_STOP = "com.example.downloader.ACTION_STOP"

        fun start(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
