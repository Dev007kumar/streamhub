package com.example.ui.hub

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.model.Site
import com.example.databinding.ItemHubSiteBinding
import com.example.util.FaviconDecoder
import com.example.util.UrlUtils

class HubSiteAdapter(
    private val onSiteClick: (Site) -> Unit
) : ListAdapter<Site, HubSiteAdapter.HubSiteViewHolder>(SiteDiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HubSiteViewHolder {
        val binding = ItemHubSiteBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return HubSiteViewHolder(binding, onSiteClick)
    }

    override fun onBindViewHolder(holder: HubSiteViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class HubSiteViewHolder(
        private val binding: ItemHubSiteBinding,
        private val onSiteClick: (Site) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(site: Site) {
            binding.tvName.text = site.name
            binding.tvUrl.text = UrlUtils.displayHost(site.url)
            binding.tvDefaultBadge.isVisible = site.isDefault
            binding.ivFavicon.contentDescription =
                binding.root.context.getString(R.string.cd_site_favicon, site.name)

            FaviconDecoder.bindFaviconOrInitial(
                imageView = binding.ivFavicon,
                fallbackBadge = binding.tvInitial,
                bytes = site.faviconBytes,
                siteName = site.name,
                url = site.url
            )

            binding.cardHubSite.setOnClickListener { onSiteClick(site) }
        }
    }

    private object SiteDiffCallback : DiffUtil.ItemCallback<Site>() {
        override fun areItemsTheSame(oldItem: Site, newItem: Site): Boolean = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: Site, newItem: Site): Boolean = oldItem == newItem
    }
}
