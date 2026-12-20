package com.example.ui.downloads

import android.app.DownloadManager
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemDownloadBinding
import com.example.player.MediaFormatHelper

class DownloadsAdapter(
    private val onItemClick: (DownloadItem) -> Unit,
    private val onRemoveClick: (DownloadItem) -> Unit
) : ListAdapter<DownloadItem, DownloadsAdapter.DownloadViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DownloadViewHolder {
        val binding = ItemDownloadBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return DownloadViewHolder(binding, onItemClick, onRemoveClick)
    }

    override fun onBindViewHolder(holder: DownloadViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class DownloadViewHolder(
        private val binding: ItemDownloadBinding,
        private val onItemClick: (DownloadItem) -> Unit,
        private val onRemoveClick: (DownloadItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: DownloadItem) {
            val ctx = binding.root.context
            binding.tvFileName.text = item.title
            binding.btnRemoveDownload.contentDescription =
                ctx.getString(R.string.downloads_cd_remove, item.title)

            val isMedia = isMediaItem(item)
            binding.ivFileIcon.setImageResource(
                if (isMedia) R.drawable.ic_play_circle else R.drawable.ic_download
            )

            val statusLabel = when (item.status) {
                DownloadManager.STATUS_RUNNING -> ctx.getString(R.string.downloads_status_running)
                DownloadManager.STATUS_SUCCESSFUL -> ctx.getString(R.string.downloads_status_completed)
                DownloadManager.STATUS_PAUSED -> ctx.getString(R.string.downloads_status_paused)
                DownloadManager.STATUS_PENDING -> ctx.getString(R.string.downloads_status_pending)
                else -> ctx.getString(R.string.downloads_status_failed)
            }

            val sizeText = when {
                item.totalBytes > 0L && !item.isCompleted -> {
                    "${Formatter.formatShortFileSize(ctx, item.bytesDownloaded)} / ${
                        Formatter.formatShortFileSize(ctx, item.totalBytes)
                    }"
                }
                item.totalBytes > 0L -> Formatter.formatShortFileSize(ctx, item.totalBytes)
                item.bytesDownloaded > 0L -> Formatter.formatShortFileSize(ctx, item.bytesDownloaded)
                else -> ""
            }

            val timeText = if (item.lastModifiedMs > 0L) {
                DateUtils.getRelativeTimeSpanString(
                    item.lastModifiedMs,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS
                ).toString()
            } else {
                ""
            }

            binding.tvDownloadMeta.text = listOf(statusLabel, sizeText, timeText)
                .filter { it.isNotBlank() }
                .joinToString(" · ")

            val showProgress = item.isActive || item.status == DownloadManager.STATUS_PAUSED
            binding.progressDownload.isVisible = showProgress
            if (showProgress) {
                val pct = item.progressPercent
                if (pct != null) {
                    binding.progressDownload.isIndeterminate = false
                    binding.progressDownload.progress = pct
                } else {
                    binding.progressDownload.isIndeterminate = true
                }
            }

            binding.cardDownload.setOnClickListener { onItemClick(item) }
            binding.btnRemoveDownload.setOnClickListener { onRemoveClick(item) }
        }

        private fun isMediaItem(item: DownloadItem): Boolean {
            val mime = item.mimeType?.lowercase().orEmpty()
            return mime.startsWith("video/") ||
                mime.startsWith("audio/") ||
                MediaFormatHelper.isSupportedMediaExtension(item.title) ||
                MediaFormatHelper.isSupportedMediaExtension(item.remoteUri)
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DownloadItem>() {
        override fun areItemsTheSame(oldItem: DownloadItem, newItem: DownloadItem): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: DownloadItem, newItem: DownloadItem): Boolean =
            oldItem == newItem
    }
}
