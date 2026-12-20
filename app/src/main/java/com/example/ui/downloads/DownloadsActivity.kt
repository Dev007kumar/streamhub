package com.example.ui.downloads

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.databinding.ActivityDownloadsBinding
import com.example.player.MediaFormatHelper
import com.example.player.NativePlayerActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * In-app Downloads manager screen backed by Android's [DownloadManager]. Shows real download
 * status, progress, size, and timestamp, opens completed media directly in [NativePlayerActivity],
 * and allows removing entries with confirmation.
 */
class DownloadsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDownloadsBinding
    private lateinit var adapter: DownloadsAdapter
    private val downloadManager by lazy {
        getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
    }

    private val handler = Handler(Looper.getMainLooper())
    private var isActiveInForeground = false
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isActiveInForeground) return
            loadDownloads(showSpinner = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityDownloadsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyInsets()
        setupViews()
    }

    override fun onResume() {
        super.onResume()
        isActiveInForeground = true
        loadDownloads(showSpinner = false)
    }

    override fun onPause() {
        isActiveInForeground = false
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.downloadsRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right,
                bottom = bars.bottom
            )
            insets
        }
    }

    private fun setupViews() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnRefresh.setOnClickListener { loadDownloads(showSpinner = true) }

        adapter = DownloadsAdapter(
            onItemClick = { item -> openDownload(item) },
            onRemoveClick = { item -> confirmRemoveDownload(item) }
        )
        binding.rvDownloads.apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            adapter = this@DownloadsActivity.adapter
        }

        binding.swipeRefreshDownloads.apply {
            setColorSchemeResources(R.color.brand_cyan, R.color.brand_indigo)
            setProgressBackgroundColorSchemeResource(R.color.surface_elevated)
            setOnRefreshListener { loadDownloads(showSpinner = true) }
        }
    }

    private fun loadDownloads(showSpinner: Boolean) {
        if (showSpinner) {
            binding.swipeRefreshDownloads.isRefreshing = true
        }
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { queryDownloadManager() }
            binding.swipeRefreshDownloads.isRefreshing = false
            val isEmpty = items.isEmpty()
            binding.layoutDownloadsEmpty.isVisible = isEmpty
            binding.rvDownloads.isVisible = !isEmpty
            adapter.submitList(items)

            handler.removeCallbacks(pollRunnable)
            if (isActiveInForeground && items.any { it.isActive }) {
                handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
            }
        }
    }

    private fun queryDownloadManager(): List<DownloadItem> {
        val dm = downloadManager ?: return emptyList()
        val result = mutableListOf<DownloadItem>()
        runCatching {
            dm.query(DownloadManager.Query())?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DownloadManager.COLUMN_ID)
                val titleIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TITLE)
                val uriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_URI)
                val localUriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                val mimeIdx = cursor.getColumnIndex(DownloadManager.COLUMN_MEDIA_TYPE)
                val downloadedIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val modifiedIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP)

                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val remoteUri = if (uriIdx >= 0) cursor.getString(uriIdx).orEmpty() else ""
                    val rawTitle = if (titleIdx >= 0) cursor.getString(titleIdx).orEmpty() else ""
                    val title = rawTitle.ifBlank {
                        remoteUri.substringBefore('?').substringAfterLast('/').ifBlank { "Download #$id" }
                    }
                    result.add(
                        DownloadItem(
                            id = id,
                            title = title,
                            remoteUri = remoteUri,
                            localUri = if (localUriIdx >= 0) cursor.getString(localUriIdx) else null,
                            mimeType = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null,
                            bytesDownloaded = if (downloadedIdx >= 0) cursor.getLong(downloadedIdx) else 0L,
                            totalBytes = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L,
                            status = if (statusIdx >= 0) cursor.getInt(statusIdx) else DownloadManager.STATUS_FAILED,
                            lastModifiedMs = if (modifiedIdx >= 0) cursor.getLong(modifiedIdx) else 0L
                        )
                    )
                }
            }
        }
        return result.sortedByDescending { it.lastModifiedMs }
    }

    private fun openDownload(item: DownloadItem) {
        if (!item.isCompleted) return
        val contentUri: Uri = runCatching { downloadManager?.getUriForDownloadedFile(item.id) }
            .getOrNull()
            ?: item.localUri?.let { Uri.parse(it) }
            ?: run {
                Snackbar.make(binding.root, R.string.downloads_open_error, Snackbar.LENGTH_SHORT).show()
                return
            }

        val mime = item.mimeType?.takeIf { it.isNotBlank() }
            ?: MediaFormatHelper.inferMimeType(item.title)
        val isMedia = mime?.startsWith("video/") == true ||
            mime?.startsWith("audio/") == true ||
            MediaFormatHelper.isSupportedMediaExtension(item.title) ||
            MediaFormatHelper.isSupportedMediaExtension(item.remoteUri)

        if (isMedia) {
            startActivity(
                NativePlayerActivity.createIntent(
                    context = this,
                    mediaUrl = contentUri.toString(),
                    title = item.title
                )
            )
            return
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mime ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val opened = runCatching { startActivity(intent) }.isSuccess
        if (!opened) {
            Snackbar.make(binding.root, R.string.downloads_open_error, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun confirmRemoveDownload(item: DownloadItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.downloads_remove_confirm_title)
            .setMessage(getString(R.string.downloads_remove_confirm_msg, item.title))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                runCatching { downloadManager?.remove(item.id) }
                Snackbar.make(binding.root, R.string.downloads_removed, Snackbar.LENGTH_SHORT).show()
                loadDownloads(showSpinner = false)
            }
            .show()
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2_000L

        fun createIntent(context: Context): Intent = Intent(context, DownloadsActivity::class.java)
    }
}
