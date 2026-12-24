package com.example.ui.downloads

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.ItemPluginDiagnosticBinding
import com.example.downloader.plugins.PluginDiagnostics
import com.example.downloader.plugins.PluginHealthStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PluginDiagnosticsAdapter(
    private val onToggleEnabled: (PluginDiagnostics, Boolean) -> Unit
) : ListAdapter<PluginDiagnostics, PluginDiagnosticsAdapter.ViewHolder>(DiffCallback) {

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemPluginDiagnosticBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemPluginDiagnosticBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: PluginDiagnostics) {
            val ctx = binding.root.context
            binding.tvPluginName.text = item.name
            binding.tvPluginVersion.text = "v${item.version}"
            binding.tvPluginCategory.text = item.category.label.uppercase(Locale.US)
            binding.tvRemotePackBadge.isVisible = item.isRemoteRulePack

            val colorRes = when (item.status) {
                PluginHealthStatus.MATCHED -> R.color.status_success
                PluginHealthStatus.EXTRACTING -> R.color.brand_cyan
                PluginHealthStatus.ERROR -> R.color.status_error
                PluginHealthStatus.DISABLED -> R.color.text_muted
                PluginHealthStatus.READY -> R.color.text_secondary
            }
            binding.tvPluginStatus.text = item.status.label.uppercase(Locale.US)
            binding.tvPluginStatus.setTextColor(ContextCompat.getColor(ctx, colorRes))

            binding.tvPluginSites.text = item.supportedWebsites
            val lastOk = if (item.lastSuccessAtMs > 0L) {
                "Last OK ${timeFormat.format(Date(item.lastSuccessAtMs))}"
            } else {
                "Last OK: never"
            }
            binding.tvPluginStats.text = ctx.getString(
                R.string.plg_stats_fmt,
                item.matchCount,
                item.extractedCount,
                item.errorCount,
                lastOk
            )

            binding.tvPluginError.isVisible = !item.lastError.isNullOrBlank()
            binding.tvPluginError.text = item.lastError.orEmpty()
            binding.tvPluginError.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (item.status == PluginHealthStatus.ERROR) R.color.status_error else R.color.badge_default_amber
                )
            )

            binding.switchPluginEnabled.setOnCheckedChangeListener(null)
            binding.switchPluginEnabled.isChecked = item.enabled
            binding.switchPluginEnabled.setOnCheckedChangeListener { _, checked ->
                onToggleEnabled(item, checked)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<PluginDiagnostics>() {
        override fun areItemsTheSame(oldItem: PluginDiagnostics, newItem: PluginDiagnostics): Boolean =
            oldItem.pluginId == newItem.pluginId

        override fun areContentsTheSame(oldItem: PluginDiagnostics, newItem: PluginDiagnostics): Boolean =
            oldItem == newItem
    }
}
