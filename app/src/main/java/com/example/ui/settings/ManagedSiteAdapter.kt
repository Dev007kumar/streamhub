package com.example.ui.settings

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.Site
import com.example.databinding.ItemManagedSiteBinding
import com.example.util.FaviconDecoder
import com.example.util.UrlUtils
import java.util.Collections

class ManagedSiteAdapter(
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
    private val onReloadClick: (Site) -> Unit,
    private val onMoreClick: (View, Site) -> Unit,
    private val onRowClick: (Site) -> Unit,
    private val onFaviconBytesResolved: ((Site, ByteArray) -> Unit)? = null,
    private val onFaviconResolved: ((Site, String?, ByteArray) -> Unit)? = null
) : RecyclerView.Adapter<ManagedSiteAdapter.ManagedSiteViewHolder>() {

    private val items = mutableListOf<Site>()
    private var reloadingIds: Set<Long> = emptySet()
    private var dragEnabled: Boolean = true
    var isDragging: Boolean = false

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].id

    override fun getItemCount(): Int = items.size

    fun currentOrderedIds(): List<Long> = items.map { it.id }

    fun submitSites(newSites: List<Site>, newReloadingIds: Set<Long>, allowDrag: Boolean = true) {
        if (isDragging) {
            reloadingIds = newReloadingIds
            return
        }
        val oldReloading = reloadingIds
        val oldAllowDrag = dragEnabled
        reloadingIds = newReloadingIds
        dragEnabled = allowDrag

        val diffResult = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = items.size
            override fun getNewListSize(): Int = newSites.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                items[oldItemPosition].id == newSites[newItemPosition].id

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val oldItem = items[oldItemPosition]
                val newItem = newSites[newItemPosition]
                return oldItem == newItem &&
                    oldAllowDrag == allowDrag &&
                    oldReloading.contains(oldItem.id) == newReloadingIds.contains(newItem.id)
            }
        })

        items.clear()
        items.addAll(newSites)
        diffResult.dispatchUpdatesTo(this)
    }

    fun moveItem(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in items.indices || toPosition !in items.indices || fromPosition == toPosition) {
            return false
        }
        Collections.swap(items, fromPosition, toPosition)
        notifyItemMoved(fromPosition, toPosition)
        return true
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ManagedSiteViewHolder {
        val binding = ItemManagedSiteBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ManagedSiteViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ManagedSiteViewHolder, position: Int) {
        val site = items[position]
        holder.bind(site, isReloading = reloadingIds.contains(site.id))
    }

    inner class ManagedSiteViewHolder(
        private val binding: ItemManagedSiteBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        @SuppressLint("ClickableViewAccessibility")
        fun bind(site: Site, isReloading: Boolean) {
            val ctx = binding.root.context
            binding.tvSiteName.text = site.name
            binding.tvSiteUrl.text = UrlUtils.displayHost(site.url)
            binding.ivDefaultStar.isVisible = site.isDefault
            binding.pillDefault.isVisible = site.isDefault
            val trimmedCat = site.category.trim()
            binding.pillCategory.isVisible = trimmedCat.isNotEmpty()
            binding.pillCategory.text = trimmedCat
            binding.pillDesktop.isVisible = site.settings.desktopMode
            binding.pillKeepAwake.isVisible = site.settings.keepScreenOn
            binding.pillAdBlock.isVisible = site.settings.blockAds
            binding.rowPills.isVisible =
                site.isDefault ||
                    trimmedCat.isNotEmpty() ||
                    site.settings.desktopMode ||
                    site.settings.keepScreenOn ||
                    site.settings.blockAds

            binding.ivSiteFavicon.contentDescription =
                ctx.getString(R.string.cd_site_favicon, site.name)
            binding.btnDragHandle.contentDescription =
                ctx.getString(R.string.action_drag_handle, site.name)
            binding.btnReloadSite.contentDescription =
                ctx.getString(R.string.action_reload_site, site.name)
            binding.btnMoreOptions.contentDescription =
                ctx.getString(R.string.action_more_options, site.name)

            FaviconDecoder.bindFaviconOrInitial(
                imageView = binding.ivSiteFavicon,
                fallbackBadge = binding.tvSiteInitial,
                bytes = site.faviconBytes,
                siteName = site.name,
                url = site.url,
                faviconUrl = site.faviconUrl,
                onBytesResolved = onFaviconBytesResolved?.let { callback ->
                    { resolvedBytes -> callback(site, resolvedBytes) }
                },
                onFaviconResolved = onFaviconResolved?.let { callback ->
                    { resolvedUrl, resolvedBytes -> callback(site, resolvedUrl, resolvedBytes) }
                }
            )

            binding.btnReloadSite.isVisible = !isReloading
            binding.progressReloadSite.isVisible = isReloading

            binding.btnReloadSite.setOnClickListener { onReloadClick(site) }
            binding.btnMoreOptions.setOnClickListener { anchor -> onMoreClick(anchor, site) }
            binding.cardManagedSite.setOnClickListener { onRowClick(site) }

            binding.btnDragHandle.isEnabled = dragEnabled
            binding.btnDragHandle.alpha = if (dragEnabled) 1f else 0.3f
            binding.btnDragHandle.setOnTouchListener { _, event ->
                if (dragEnabled && event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(this)
                }
                false
            }
        }

        fun setDragActive(active: Boolean) {
            val ctx = binding.root.context
            if (active) {
                binding.cardManagedSite.strokeColor = ContextCompat.getColor(ctx, R.color.brand_cyan)
                binding.cardManagedSite.cardElevation = 12f
                binding.cardManagedSite.alpha = 0.96f
            } else {
                binding.cardManagedSite.strokeColor = ContextCompat.getColor(ctx, R.color.stroke_subtle)
                binding.cardManagedSite.cardElevation = 0f
                binding.cardManagedSite.alpha = 1f
            }
        }
    }
}
