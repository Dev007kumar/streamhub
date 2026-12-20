package com.example.ui.hub

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.SiteHubApp
import com.example.data.model.Site
import com.example.databinding.FragmentHubBinding
import com.example.util.FaviconDecoder
import com.example.util.UrlUtils
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class HubFragment : Fragment() {

    private var _binding: FragmentHubBinding? = null
    private val binding get() = _binding!!

    private val viewModel: HubViewModel by viewModels {
        HubViewModel.Factory((requireActivity().application as SiteHubApp).siteRepository)
    }

    private lateinit var siteAdapter: HubSiteAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHubBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val repository = (requireActivity().application as SiteHubApp).siteRepository
        siteAdapter = HubSiteAdapter(
            onSiteClick = { site -> onSiteClicked(site) },
            onFaviconResolved = { site, resolvedUrl, bytes ->
                lifecycleScope.launch(Dispatchers.IO) {
                    repository.saveFaviconIfMissingOrBroken(site.id, bytes, resolvedUrl)
                }
            }
        )
        binding.rvHubSites.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = siteAdapter
        }

        binding.swipeRefreshHub.apply {
            setColorSchemeResources(R.color.brand_cyan, R.color.brand_indigo)
            setProgressBackgroundColorSchemeResource(R.color.surface_elevated)
            setOnRefreshListener { viewModel.refreshAllMetadata() }
        }

        binding.btnHeaderManage.setOnClickListener { openSiteManager() }
        binding.btnEmptyOpenManager.setOnClickListener { openSiteManager() }

        observeState()
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.sites.collect { sites ->
                        renderSites(sites)
                    }
                }
                launch {
                    viewModel.defaultSite.collect { defaultSite ->
                        renderDefaultSite(defaultSite)
                    }
                }
                launch {
                    viewModel.isRefreshing.collect { refreshing ->
                        binding.swipeRefreshHub.isRefreshing = refreshing
                    }
                }
                launch {
                    viewModel.messages.collect { message ->
                        Snackbar.make(binding.root, message, Snackbar.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun renderSites(sites: List<Site>) {
        val isEmpty = sites.isEmpty()
        binding.cardHubEmpty.isVisible = isEmpty
        binding.tvAllSitesHeader.isVisible = !isEmpty
        binding.rvHubSites.isVisible = !isEmpty
        binding.tvHubCount.text = when (sites.size) {
            0 -> getString(R.string.hub_greeting_subtitle)
            1 -> getString(R.string.hub_site_count_singular)
            else -> getString(R.string.hub_sites_count, sites.size)
        }
        siteAdapter.submitList(sites)
    }

    private fun renderDefaultSite(defaultSite: Site?) {
        binding.sectionDefaultSite.isVisible = defaultSite != null
        if (defaultSite != null) {
            binding.tvDefaultName.text = defaultSite.name
            binding.tvDefaultHost.text = UrlUtils.displayHost(defaultSite.url)
            val repository = (requireActivity().application as SiteHubApp).siteRepository
            FaviconDecoder.bindFaviconOrInitial(
                imageView = binding.ivDefaultFavicon,
                fallbackBadge = binding.tvDefaultInitial,
                bytes = defaultSite.faviconBytes,
                siteName = defaultSite.name,
                url = defaultSite.url,
                faviconUrl = defaultSite.faviconUrl,
                onFaviconResolved = { resolvedUrl, bytes ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        repository.saveFaviconIfMissingOrBroken(defaultSite.id, bytes, resolvedUrl)
                    }
                }
            )
            binding.cardDefaultSite.setOnClickListener { onSiteClicked(defaultSite) }
        }
    }

    private fun onSiteClicked(site: Site) {
        Snackbar.make(
            binding.root,
            getString(R.string.hub_launch_part2_hint, site.name),
            Snackbar.LENGTH_SHORT
        ).show()
    }

    private fun openSiteManager() {
        findNavController().navigate(R.id.action_hub_to_site_manager)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
