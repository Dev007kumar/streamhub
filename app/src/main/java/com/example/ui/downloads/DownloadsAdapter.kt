package com.example.ui.downloads

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemDownloadBinding
import com.example.downloader.model.DownloadCategory
import com.example.downloader.model.DownloadStatus
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.StreamProtocol
import com.example.downloader.util.DownloadFormatters

class DownloadsAdapter(
    private val onCardClick: (DownloadTask) -> Unit,
    private val onPauseResumeClick: (DownloadTask) -> Unit,
    private val onSecondaryActionClick: (DownloadTask) -> Unit,
    private val onCancelOrDeleteClick: (DownloadTask) -> Unit
) : ListAdapter<DownloadTask, DownloadsAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemDownloadBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: DownloadTask) {
            val ctx = binding.root.context
            binding.tvFileName.text = item.fileName

            // Protocol & thread badge
            val badge = buildString {
                append(item.protocol.badge)
                if (item.protocol == StreamProtocol.HTTP && item.supportsRanges && item.connectionsConfigured > 1) {
                    val active = if (item.status.isActive && item.connectionsActive > 0) item.connectionsActive else item.connectionsConfigured
                    append(" • ${active}T")
                } else if (!item.qualityLabel.isNullOrBlank()) {
                    append(" • ${item.qualityLabel}")
                }
            }
            binding.tvProtocolBadge.text = badge

            // Category icon
            val iconRes = when (item.category) {
                DownloadCategory.VIDEO -> R.drawable.ic_file_video
                DownloadCategory.AUDIO -> R.drawable.ic_file_audio
                DownloadCategory.DOCUMENTS -> R.drawable.ic_file_doc
                DownloadCategory.ARCHIVES -> R.drawable.ic_file_archive
                else -> R.drawable.ic_download
            }
            val statusColor = ContextCompat.getColor(
                ctx,
                when (item.status) {
                    DownloadStatus.COMPLETED -> R.color.status_success
                    DownloadStatus.FAILED, DownloadStatus.CANCELED -> R.color.status_error
                    DownloadStatus.PAUSED, DownloadStatus.SCHEDULED -> R.color.badge_default_amber
                    else -> R.color.brand_cyan
                }
            )
            binding.ivFileIcon.setImageResource(
                if (item.status == DownloadStatus.COMPLETED && item.sha256Verified == true) {
                    R.drawable.ic_check_circle
                } else {
                    iconRes
                }
            )
            binding.ivFileIcon.imageTintList = ColorStateList.valueOf(statusColor)

            // Metadata line (size / segments)
            val downloadedStr = DownloadFormatters.formatBytes(item.downloadedBytes)
            val totalStr = if (item.totalBytes > 0L) DownloadFormatters.formatBytes(item.totalBytes) else "Unknown size"
            binding.tvDownloadMeta.text = when {
                item.status == DownloadStatus.COMPLETED -> "$totalStr • ${item.category.label}"
                item.totalSegments > 0 -> "$downloadedStr • ${item.completedSegments}/${item.totalSegments} segments"
                else -> "$downloadedStr / $totalStr"
            }

            // Speed & ETA line
            binding.tvDownloadSpeedEta.isVisible = item.status.isActive
            if (item.status.isActive) {
                val speed = DownloadFormatters.formatSpeed(item.speedBytesPerSec)
                val eta = DownloadFormatters.formatEta(item.etaSeconds)
                binding.tvDownloadSpeedEta.text = if (item.etaSeconds > 0L) "$speed • ETA $eta" else speed
            }

            // Progress bar & chunk bar
            val pct = item.progressPercent
            binding.progressDownload.isVisible = item.status != DownloadStatus.COMPLETED
            binding.progressDownload.setIndicatorColor(statusColor)
            if (item.status != DownloadStatus.COMPLETED) {
                if (item.status == DownloadStatus.PROBING || item.status == DownloadStatus.MERGING || pct == null) {
                    binding.progressDownload.isIndeterminate = true
                } else {
                    binding.progressDownload.isIndeterminate = false
                    binding.progressDownload.setProgressCompat(pct, true)
                }
            }
            binding.tvPercent.text = when {
                item.status == DownloadStatus.COMPLETED -> "100%"
                pct != null -> "$pct%"
                else -> "—"
            }

            val showChunks = item.chunks.size > 1 && (item.status.isActive || item.status == DownloadStatus.PAUSED)
            binding.chunkProgress.isVisible = showChunks
            if (showChunks) {
                binding.chunkProgress.submitChunks(item.chunks)
            }

            // Status pill & detail/error
            binding.tvStatusPill.text = item.status.label.uppercase()
            binding.tvStatusPill.setTextColor(statusColor)

            val detailText = when {
                !item.errorMessage.isNullOrBlank() -> item.errorMessage
                item.sha256Verified == true -> ctx.getString(R.string.dl_sha_verified)
                item.status == DownloadStatus.SCHEDULED && item.wifiOnly -> ctx.getString(R.string.dl_waiting_wifi)
                else -> null
            }
            binding.tvStatusDetail.isVisible = !detailText.isNullOrBlank()
            binding.tvStatusDetail.text = detailText.orEmpty()
            binding.tvStatusDetail.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (item.sha256Verified == true && item.errorMessage.isNullOrBlank()) {
                        R.color.status_success
                    } else if (item.status == DownloadStatus.FAILED || item.status == DownloadStatus.CANCELED) {
                        R.color.status_error
                    } else {
                        R.color.text_secondary
                    }
                )
            )

            // Action icons
            when (item.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.PROBING, DownloadStatus.MERGING, DownloadStatus.QUEUED -> {
                    binding.btnPrimaryAction.setImageResource(R.drawable.ic_pause)
                    binding.btnPrimaryAction.contentDescription = ctx.getString(R.string.dl_cd_pause)
                    binding.btnSecondaryAction.setImageResource(R.drawable.ic_close)
                    binding.btnSecondaryAction.contentDescription = ctx.getString(R.string.dl_cd_cancel)
                }
                DownloadStatus.PAUSED, DownloadStatus.SCHEDULED -> {
                    binding.btnPrimaryAction.setImageResource(R.drawable.ic_play)
                    binding.btnPrimaryAction.contentDescription = ctx.getString(R.string.dl_cd_resume)
                    binding.btnSecondaryAction.setImageResource(R.drawable.ic_close)
                    binding.btnSecondaryAction.contentDescription = ctx.getString(R.string.dl_cd_cancel)
                }
                DownloadStatus.FAILED, DownloadStatus.CANCELED -> {
                    binding.btnPrimaryAction.setImageResource(R.drawable.ic_refresh)
                    binding.btnPrimaryAction.contentDescription = ctx.getString(R.string.dl_cd_retry)
                    binding.btnSecondaryAction.setImageResource(R.drawable.ic_folder_open)
                    binding.btnSecondaryAction.contentDescription = ctx.getString(R.string.dl_cd_folder)
                }
                DownloadStatus.COMPLETED -> {
                    binding.btnPrimaryAction.setImageResource(R.drawable.ic_play_circle)
                    binding.btnPrimaryAction.contentDescription = ctx.getString(R.string.dl_cd_open)
                    binding.btnSecondaryAction.setImageResource(R.drawable.ic_folder_open)
                    binding.btnSecondaryAction.contentDescription = ctx.getString(R.string.dl_cd_folder)
                }
            }

            binding.cardDownload.setOnClickListener { onCardClick(item) }
            binding.btnPrimaryAction.setOnClickListener { onPauseResumeClick(item) }
            binding.btnSecondaryAction.setOnClickListener { onSecondaryActionClick(item) }
            binding.btnCancelOrDelete.setOnClickListener { onCancelOrDeleteClick(item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DownloadTask>() {
        override fun areItemsTheSame(oldItem: DownloadTask, newItem: DownloadTask): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: DownloadTask, newItem: DownloadTask): Boolean =
            oldItem == newItem
    }
}
