package com.example.ui.downloads

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemDetectedMediaBinding
import com.example.downloader.detector.VideoAvailability
import com.example.downloader.detector.VideoFormatGroup
import com.example.downloader.detector.VideoVariant
import com.example.downloader.util.DownloadFormatters

class VideoCollectionAdapter(
    private val onToggleSelect: (VideoFormatGroup) -> Unit,
    private val onToggleExpand: (VideoFormatGroup) -> Unit,
    private val onDownloadGroup: (VideoFormatGroup) -> Unit,
    private val onDownloadVariant: (VideoFormatGroup, VideoVariant) -> Unit,
    private val onPreview: (VideoFormatGroup) -> Unit,
    private val onInspectQualities: (VideoFormatGroup) -> Unit,
    private val onCopyUrl: (VideoFormatGroup) -> Unit,
    private val onRemove: (VideoFormatGroup) -> Unit
) : ListAdapter<VideoFormatGroup, VideoCollectionAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemDetectedMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemDetectedMediaBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(group: VideoFormatGroup) {
            val ctx = binding.root.context
            binding.tvVideoTitle.text = group.title.ifBlank { "Unknown video" }

            // Thumbnail with safe placeholder
            VideoThumbnailLoader.load(group.thumbnailUrl, binding.ivVideoThumbnail, binding.ivFallbackIcon)

            // Duration overlay
            if (group.durationMs > 0L) {
                binding.tvDurationOverlay.isVisible = true
                binding.tvDurationOverlay.text = DownloadFormatters.formatDurationMs(group.durationMs)
            } else {
                binding.tvDurationOverlay.isVisible = false
            }

            // Checkbox without re-firing listener
            binding.cbSelectVideo.setOnCheckedChangeListener(null)
            binding.cbSelectVideo.isChecked = group.isSelected
            binding.cbSelectVideo.setOnCheckedChangeListener { _, _ -> onToggleSelect(group) }

            // Accurate metadata — shows Unknown when unavailable
            val res = group.resolutionDisplay
            val fmt = group.formatDisplay
            val size = if (group.bestSizeBytes > 0L) DownloadFormatters.formatBytes(group.bestSizeBytes) else "Unknown size"
            val dur = if (group.durationMs > 0L) DownloadFormatters.formatDurationMs(group.durationMs) else "Unknown duration"
            binding.tvVideoMeta.text = "$res • $fmt • $dur • $size"

            // Status / availability badge
            val (badgeLabel, badgeColorRes) = when {
                group.isDownloading -> "DOWNLOADING" to R.color.brand_cyan
                group.availability == VideoAvailability.DOWNLOADABLE -> "DOWNLOADABLE" to R.color.status_success
                group.availability == VideoAvailability.STREAMING -> "STREAM" to R.color.brand_indigo
                group.availability == VideoAvailability.NEEDS_AUTH -> "AUTH NEEDED" to R.color.badge_default_amber
                group.availability == VideoAvailability.DRM_PROTECTED -> "DRM" to R.color.status_error
                else -> "UNSUPPORTED" to R.color.text_muted
            }
            binding.tvAvailabilityBadge.text = badgeLabel
            binding.tvAvailabilityBadge.setTextColor(ContextCompat.getColor(ctx, badgeColorRes))

            // Grouped quality pill
            val variantCount = group.variants.size
            binding.tvQualityCountBadge.isVisible = variantCount > 1 || group.audioTracks.isNotEmpty()
            binding.tvQualityCountBadge.text = buildString {
                if (variantCount > 1) append("$variantCount qualities")
                if (group.audioTracks.isNotEmpty()) {
                    if (isNotEmpty()) append(" • ")
                    append("${group.audioTracks.size} audio")
                }
            }
            binding.tvQualityCountBadge.setOnClickListener { onToggleExpand(group) }

            // DRM / restriction notice
            binding.tvDrmNotice.isVisible = !group.canDownload || !group.drmReason.isNullOrBlank()
            binding.tvDrmNotice.text = group.drmReason ?: ctx.getString(R.string.dl_detector_drm_notice)

            // Expandable inline variant selector
            binding.layoutExpandedVariants.isVisible = group.isExpanded && group.variants.size > 1
            binding.layoutExpandedVariants.removeAllViews()
            if (group.isExpanded && group.variants.size > 1) {
                group.variants.forEach { variant ->
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(8, 12, 8, 12)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { onDownloadVariant(group, variant) }
                    }
                    val label = TextView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        text = "${variant.resolutionText} • ${variant.formatLabel}" +
                            if (variant.sizeBytes > 0L) " • ${DownloadFormatters.formatBytes(variant.sizeBytes)}" else ""
                        setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                        textSize = 12f
                    }
                    val dlText = TextView(ctx).apply {
                        text = if (variant.isDrmProtected) "DRM" else ctx.getString(R.string.dl_detector_download)
                        setTextColor(
                            ContextCompat.getColor(
                                ctx,
                                if (variant.isDrmProtected) R.color.status_error else R.color.brand_cyan
                            )
                        )
                        textSize = 11.5f
                    }
                    row.addView(label)
                    row.addView(dlText)
                    binding.layoutExpandedVariants.addView(row)
                }
            }

            // Action state
            binding.btnDownloadVideo.isEnabled = group.canDownload
            binding.btnDownloadVideo.alpha = if (group.canDownload) 1f else 0.45f
            binding.btnPreviewVideo.isEnabled = group.canDownload
            binding.btnPreviewVideo.alpha = if (group.canDownload) 1f else 0.45f

            binding.btnDownloadVideo.setOnClickListener { onDownloadGroup(group) }
            binding.btnPreviewVideo.setOnClickListener { onPreview(group) }
            binding.btnQualitiesVideo.setOnClickListener {
                if (group.variants.size > 1) onToggleExpand(group) else onInspectQualities(group)
            }
            binding.btnCopyUrl.setOnClickListener { onCopyUrl(group) }
            binding.btnRemoveVideo.setOnClickListener { onRemove(group) }
            binding.cardVideoGroup.setOnClickListener {
                if (group.variants.size > 1) onToggleExpand(group) else onInspectQualities(group)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<VideoFormatGroup>() {
        override fun areItemsTheSame(oldItem: VideoFormatGroup, newItem: VideoFormatGroup): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: VideoFormatGroup, newItem: VideoFormatGroup): Boolean =
            oldItem == newItem
    }
}
