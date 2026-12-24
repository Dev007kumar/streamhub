package com.example.ui.settings

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.text.format.Formatter
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import com.example.R
import com.example.SiteHubApp
import com.example.util.FaviconDecoder
import com.google.android.material.chip.Chip
import com.example.data.model.Site
import com.example.data.model.SiteSettings
import com.example.databinding.DialogRenameSiteBinding
import com.example.databinding.DialogSiteSettingsBinding
import com.example.databinding.FragmentSiteManagerBinding
import com.example.util.ClipboardUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SiteManagerFragment : Fragment() {

    private var _binding: FragmentSiteManagerBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SiteManagerViewModel by viewModels {
        SiteManagerViewModel.Factory((requireActivity().application as SiteHubApp).siteRepository)
    }

    private lateinit var siteAdapter: ManagedSiteAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private val exportJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val (json, count) = viewModel.buildExportJson()
                withContext(Dispatchers.IO) {
                    requireContext().contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(json.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    } ?: throw IllegalStateException("Unable to open destination file.")
                }
                count
            }.onSuccess { count ->
                showSnackbar(getString(R.string.manager_export_success, count))
            }.onFailure { error ->
                showSnackbar(
                    getString(R.string.manager_export_failed, error.message ?: "Unknown error"),
                    isError = true
                )
            }
        }
    }

    private val importJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            val rawResult = withContext(Dispatchers.IO) {
                runCatching {
                    requireContext().contentResolver.openInputStream(uri)?.use { stream ->
                        stream.bufferedReader(Charsets.UTF_8).readText()
                    } ?: throw IllegalStateException("Unable to read selected file.")
                }
            }
            rawResult.onSuccess { json ->
                viewModel.importFromJson(json)
            }.onFailure { error ->
                showSnackbar(
                    getString(R.string.manager_import_failed, error.message ?: "Read error"),
                    isError = true
                )
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSiteManagerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupRecyclerView()
        setupInputsAndActions()
        setupAppearanceControls()
        setupShieldAndDnsControls()
        observeViewModel()

        arguments?.getString(ARG_PENDING_SHARED_URL)?.let { sharedUrl ->
            arguments?.remove(ARG_PENDING_SHARED_URL)
            binding.etUrl.setText(sharedUrl)
            binding.etUrl.setSelection(sharedUrl.length)
            viewModel.addSite(sharedUrl)
        }
    }

    private fun setupAppearanceControls() {
        val preferences = (requireActivity().application as SiteHubApp).preferences
        var isInitializing = true

        viewLifecycleOwner.lifecycleScope.launch {
            val savedMode = preferences.getThemeModeBlocking()
            val dynamicEnabled = preferences.getDynamicColorsBlocking()
            if (_binding == null) return@launch

            val checkedId = when (savedMode) {
                AppCompatDelegate.MODE_NIGHT_NO -> R.id.btnThemeLight
                AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM -> R.id.btnThemeSystem
                else -> R.id.btnThemeDark
            }
            binding.toggleThemeMode.check(checkedId)
            binding.switchDynamicColors.isChecked = dynamicEnabled
            isInitializing = false
        }

        binding.toggleThemeMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isInitializing) return@addOnButtonCheckedListener
            val targetMode = when (checkedId) {
                R.id.btnThemeLight -> AppCompatDelegate.MODE_NIGHT_NO
                R.id.btnThemeSystem -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                else -> AppCompatDelegate.MODE_NIGHT_YES
            }
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setThemeMode(targetMode)
                AppCompatDelegate.setDefaultNightMode(targetMode)
                activity?.recreate()
            }
        }

        binding.switchDynamicColors.setOnCheckedChangeListener { _, isChecked ->
            if (isInitializing) return@setOnCheckedChangeListener
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setDynamicColorsEnabled(isChecked)
                showSnackbar(getString(R.string.settings_theme_restart_hint))
                activity?.recreate()
            }
        }
    }

    private fun setupRecyclerView() {
        val repository = (requireActivity().application as SiteHubApp).siteRepository
        siteAdapter = ManagedSiteAdapter(
            onStartDrag = { holder -> itemTouchHelper.startDrag(holder) },
            onReloadClick = { site -> viewModel.reloadSiteMetadata(site) },
            onMoreClick = { anchor, site -> showSiteOverflowMenu(anchor, site) },
            onRowClick = { site -> showSiteSettingsDialog(site) },
            onFaviconResolved = { site, resolvedUrl, bytes ->
                lifecycleScope.launch(Dispatchers.IO) {
                    repository.saveFaviconIfMissingOrBroken(site.id, bytes, resolvedUrl)
                }
            }
        )

        binding.rvManagedSites.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = siteAdapter
            itemAnimator?.changeDuration = 120L
        }

        val touchCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                return siteAdapter.moveItem(
                    viewHolder.bindingAdapterPosition,
                    target.bindingAdapterPosition
                )
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    siteAdapter.isDragging = true
                    (viewHolder as? ManagedSiteAdapter.ManagedSiteViewHolder)?.setDragActive(true)
                }
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                (viewHolder as? ManagedSiteAdapter.ManagedSiteViewHolder)?.setDragActive(false)
                if (siteAdapter.isDragging) {
                    siteAdapter.isDragging = false
                    viewModel.persistOrder(siteAdapter.currentOrderedIds())
                }
            }
        }

        itemTouchHelper = ItemTouchHelper(touchCallback)
        itemTouchHelper.attachToRecyclerView(binding.rvManagedSites)
    }

    private fun setupInputsAndActions() {
        binding.etUrl.doAfterTextChanged {
            viewModel.clearUrlError()
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitUrl()
                true
            } else {
                false
            }
        }

        binding.btnPaste.setOnClickListener {
            val clipboardText = ClipboardUtils.readPlainText(requireContext())
            if (clipboardText.isNullOrBlank()) {
                showSnackbar(getString(R.string.manager_clipboard_empty))
            } else {
                binding.etUrl.setText(clipboardText)
                binding.etUrl.setSelection(clipboardText.length)
                viewModel.clearUrlError()
            }
        }

        binding.btnAddSite.setOnClickListener { submitUrl() }

        binding.btnExportJson.setOnClickListener {
            exportJsonLauncher.launch("sitehub_sites.json")
        }

        binding.btnImportJson.setOnClickListener {
            importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }

        val openPlayer = View.OnClickListener {
            startActivity(com.example.player.NativePlayerActivity.createIntent(requireContext()))
        }
        binding.cardOpenMediaPlayer.setOnClickListener(openPlayer)
        binding.btnOpenNativePlayer.setOnClickListener(openPlayer)

        // Search & bulk refresh bar
        binding.filterBar.etSearchSites.doAfterTextChanged { text ->
            viewModel.updateSearchQuery(text?.toString().orEmpty())
        }
        binding.filterBar.btnRefreshAll.setOnClickListener {
            viewModel.reloadAllSitesMetadata()
        }

        // Storage, Privacy & Downloads card
        binding.storageCard.btnClearFaviconCache.setOnClickListener {
            FaviconDecoder.clearAllCache()
            updateCacheSizeLabel()
            showSnackbar(getString(R.string.storage_cache_cleared))
        }
        binding.storageCard.btnClearWebViewData.setOnClickListener {
            showClearWebViewDataConfirmation()
        }
        binding.storageCard.btnOpenDownloads.setOnClickListener {
            startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(requireContext()))
        }
        updateCacheSizeLabel()
    }

    private fun setupShieldAndDnsControls() {
        val app = requireActivity().application as SiteHubApp
        val preferences = app.preferences
        val dohResolver = app.cloudflareDohResolver
        val dohProxy = app.cloudflareDohProxy
        val filterRepo = app.filterListRepository
        var initializingControls = true

        binding.storageCard.tvShieldStats.text = getString(
            R.string.shield_filters_stats,
            com.example.webview.AdTrackerBlocker.totalRuleCount().toString(),
            com.example.webview.AdTrackerBlocker.blockedCount().toString()
        )

        fun renderDohStatus(stats: com.example.data.network.CloudflareDohResolver.DnsStats) {
            if (_binding == null) return
            val stateColorRes = when (stats.connectionState) {
                com.example.data.network.CloudflareDohResolver.ConnectionState.CONNECTED -> R.color.brand_cyan
                com.example.data.network.CloudflareDohResolver.ConnectionState.RECONNECTING -> R.color.badge_default_amber
                com.example.data.network.CloudflareDohResolver.ConnectionState.FAILED -> R.color.status_error
                com.example.data.network.CloudflareDohResolver.ConnectionState.DISABLED -> R.color.text_muted
            }
            val stateLabel = when (stats.connectionState) {
                com.example.data.network.CloudflareDohResolver.ConnectionState.CONNECTED -> getString(R.string.dns_status_connected)
                com.example.data.network.CloudflareDohResolver.ConnectionState.RECONNECTING -> getString(R.string.dns_status_reconnecting)
                com.example.data.network.CloudflareDohResolver.ConnectionState.FAILED -> getString(R.string.dns_status_failed)
                com.example.data.network.CloudflareDohResolver.ConnectionState.DISABLED -> getString(R.string.dns_status_disabled)
            }
            val suffix = when {
                !stats.activeProvider.isEncryptedDoh -> ""
                stats.usingFallbackResolver -> " • ${getString(R.string.dns_fallback_warning)}"
                !dohProxy.isProxyOverrideSupported() -> " • ${getString(R.string.shield_dns_fallback)}"
                else -> " • ${stats.protocolLabel}"
            }
            binding.storageCard.tvDohStatus.text = "${stats.activeProvider.displayName} • $stateLabel$suffix"
            binding.storageCard.tvDohStatus.setTextColor(
                androidx.core.content.ContextCompat.getColor(requireContext(), stateColorRes)
            )
            binding.storageCard.tvDnsTelemetry.text = getString(
                R.string.dns_metrics_fmt,
                stats.activeProvider.displayName,
                stats.protocolLabel,
                stats.lastLatencyMs,
                stats.failedQueries,
                stats.blockedDomains
            )
            binding.storageCard.tvDnsLastSuccess.text = if (stats.lastSuccessMs > 0L) {
                getString(
                    R.string.dns_last_ok_fmt,
                    android.text.format.DateUtils.getRelativeTimeSpanString(stats.lastSuccessMs)
                )
            } else {
                getString(R.string.dns_last_ok_never)
            }
            val reason = stats.lastBlockedReason ?: stats.lastError
            binding.storageCard.tvDnsLastBlockedReason.isVisible = !reason.isNullOrBlank()
            binding.storageCard.tvDnsLastBlockedReason.text = reason.orEmpty()
        }

        fun chipIdFor(p: com.example.data.network.DohProvider): Int = when (p) {
            com.example.data.network.DohProvider.CLOUDFLARE -> R.id.chipDnsCloudflare
            com.example.data.network.DohProvider.ADGUARD -> R.id.chipDnsAdguard
            com.example.data.network.DohProvider.GOOGLE -> R.id.chipDnsGoogle
            com.example.data.network.DohProvider.QUAD9 -> R.id.chipDnsQuad9
            com.example.data.network.DohProvider.CUSTOM -> R.id.chipDnsCustom
            com.example.data.network.DohProvider.SYSTEM -> R.id.chipDnsSystem
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val savedProvider = com.example.data.network.DohProvider.fromId(
                preferences.getDohProviderIdBlocking()
            )
            val savedCustomUrl = preferences.getCustomDohUrlBlocking()
            val savedDnsFiltering = preferences.getDnsFilteringEnabledBlocking()
            val autoRetry = preferences.getAutoRetryOnReconnectBlocking()
            val dataSaver = preferences.getDataSaverOnMeteredBlocking()
            if (_binding == null) return@launch

            binding.storageCard.switchDnsProtection.isChecked = savedProvider.isEncryptedDoh
            binding.storageCard.switchDnsFiltering.isChecked = savedDnsFiltering
            binding.storageCard.etCustomDohUrl.setText(savedCustomUrl)
            binding.storageCard.layoutCustomDoh.isVisible = savedProvider == com.example.data.network.DohProvider.CUSTOM
            binding.storageCard.chipGroupDnsProvider.check(chipIdFor(savedProvider))
            binding.storageCard.switchAutoRetry.isChecked = autoRetry
            binding.storageCard.switchDataSaver.isChecked = dataSaver
            renderDohStatus(dohResolver.statsFlow.value)
            initializingControls = false
        }

        fun applyProvider(provider: com.example.data.network.DohProvider, customUrl: String? = null) {
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setDohProviderId(provider.id)
                dohResolver.selectProvider(provider, customUrl = customUrl)
                dohProxy.applyToWebView(provider.isEncryptedDoh) {
                    view?.post { renderDohStatus(dohResolver.statsFlow.value) }
                }
                showSnackbar(getString(R.string.network_provider_switched, provider.displayName))
            }
        }

        binding.storageCard.switchDnsProtection.setOnCheckedChangeListener { _, isChecked ->
            if (initializingControls) return@setOnCheckedChangeListener
            val target = if (isChecked) {
                com.example.data.network.DohProvider.CLOUDFLARE
            } else {
                com.example.data.network.DohProvider.SYSTEM
            }
            initializingControls = true
            binding.storageCard.chipGroupDnsProvider.check(chipIdFor(target))
            binding.storageCard.layoutCustomDoh.isVisible = false
            initializingControls = false
            applyProvider(target)
        }

        binding.storageCard.chipGroupDnsProvider.setOnCheckedStateChangeListener { _, checkedIds ->
            if (initializingControls) return@setOnCheckedStateChangeListener
            val selectedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val provider = when (selectedId) {
                R.id.chipDnsAdguard -> com.example.data.network.DohProvider.ADGUARD
                R.id.chipDnsGoogle -> com.example.data.network.DohProvider.GOOGLE
                R.id.chipDnsQuad9 -> com.example.data.network.DohProvider.QUAD9
                R.id.chipDnsCustom -> com.example.data.network.DohProvider.CUSTOM
                R.id.chipDnsSystem -> com.example.data.network.DohProvider.SYSTEM
                else -> com.example.data.network.DohProvider.CLOUDFLARE
            }
            binding.storageCard.layoutCustomDoh.isVisible = provider == com.example.data.network.DohProvider.CUSTOM
            initializingControls = true
            binding.storageCard.switchDnsProtection.isChecked = provider.isEncryptedDoh
            initializingControls = false
            applyProvider(provider, customUrl = binding.storageCard.etCustomDohUrl.text?.toString())
        }

        binding.storageCard.btnSaveCustomDoh.setOnClickListener {
            val raw = binding.storageCard.etCustomDohUrl.text?.toString().orEmpty()
            val validated = com.example.data.network.DohProvider.validateCustomDohUrl(raw)
            if (validated == null) {
                showSnackbar(getString(R.string.dns_custom_invalid), isError = true)
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setCustomDohUrl(validated)
                applyProvider(com.example.data.network.DohProvider.CUSTOM, customUrl = validated)
                showSnackbar(getString(R.string.dns_custom_saved))
            }
        }

        binding.storageCard.switchDnsFiltering.setOnCheckedChangeListener { _, isChecked ->
            if (initializingControls) return@setOnCheckedChangeListener
            dohProxy.blockAdsAtDnsLayer = isChecked
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setDnsFilteringEnabled(isChecked)
            }
        }

        binding.storageCard.btnRestoreDefaultDns.setOnClickListener {
            initializingControls = true
            binding.storageCard.chipGroupDnsProvider.check(R.id.chipDnsCloudflare)
            binding.storageCard.switchDnsProtection.isChecked = true
            binding.storageCard.switchDnsFiltering.isChecked = true
            binding.storageCard.layoutCustomDoh.isVisible = false
            initializingControls = false
            dohProxy.blockAdsAtDnsLayer = true
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setCustomDohUrl("")
                preferences.setDnsFilteringEnabled(true)
                applyProvider(com.example.data.network.DohProvider.CLOUDFLARE, customUrl = "")
                showSnackbar(getString(R.string.dns_restored_default))
            }
        }

        binding.storageCard.btnTestDns.setOnClickListener {
            binding.storageCard.btnTestDns.isEnabled = false
            binding.storageCard.btnTestDns.alpha = 0f
            binding.storageCard.progressTestDns.isVisible = true
            viewLifecycleOwner.lifecycleScope.launch {
                val diag = dohResolver.runSelfTest()
                if (_binding != null) {
                    binding.storageCard.btnTestDns.isEnabled = true
                    binding.storageCard.btnTestDns.alpha = 1f
                    binding.storageCard.progressTestDns.isVisible = false
                    renderDohStatus(dohResolver.statsFlow.value)
                    showSnackbar(diag.message, isError = !diag.success)
                }
            }
        }

        binding.storageCard.btnFlushDns.setOnClickListener {
            app.flushNetworkCaches()
            showSnackbar(getString(R.string.network_dns_flushed))
        }

        binding.storageCard.switchAutoRetry.setOnCheckedChangeListener { _, isChecked ->
            if (initializingControls) return@setOnCheckedChangeListener
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setAutoRetryOnReconnect(isChecked)
            }
        }

        binding.storageCard.switchDataSaver.setOnCheckedChangeListener { _, isChecked ->
            if (initializingControls) return@setOnCheckedChangeListener
            viewLifecycleOwner.lifecycleScope.launch {
                preferences.setDataSaverOnMetered(isChecked)
            }
        }

        binding.storageCard.btnUpdateFilters.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val result = filterRepo.updateFilterLists()
                result.onSuccess { total ->
                    showSnackbar(getString(R.string.shield_filters_updated, total.toString()))
                }.onFailure {
                    showSnackbar(getString(R.string.shield_filters_failed), isError = true)
                }
            }
        }

        binding.storageCard.btnSystemPrivateDns.setOnClickListener {
            val host = dohResolver.provider.privateDnsHostname.ifBlank {
                com.example.data.network.DohProvider.CLOUDFLARE.privateDnsHostname
            }
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Private DNS", host))
            showSnackbar(getString(R.string.shield_private_dns_copied, host))
            val intent = android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)
            runCatching { startActivity(intent) }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.networkMonitor.status.collect { net ->
                        if (_binding == null) return@collect
                        binding.storageCard.tvNetworkStatus.text = net.shortLabel()
                        val colorRes = if (net.isOnline) R.color.brand_cyan else R.color.status_error
                        binding.storageCard.tvNetworkStatus.setTextColor(
                            androidx.core.content.ContextCompat.getColor(requireContext(), colorRes)
                        )
                    }
                }
                launch {
                    dohResolver.statsFlow.collect { stats ->
                        if (_binding == null) return@collect
                        renderDohStatus(stats)
                    }
                }
                launch {
                    filterRepo.status.collect { status ->
                        if (_binding == null) return@collect
                        val rules = status.ruleCount.takeIf { it > 0 }
                            ?: com.example.webview.AdTrackerBlocker.totalRuleCount()
                        val blocked = com.example.webview.AdTrackerBlocker.blockedCount()
                        binding.storageCard.tvShieldStats.text = getString(
                            R.string.shield_filters_stats,
                            rules.toString(),
                            blocked.toString()
                        )
                        binding.storageCard.btnUpdateFilters.isEnabled = !status.isUpdating
                        binding.storageCard.btnUpdateFilters.alpha = if (status.isUpdating) 0f else 1f
                        binding.storageCard.progressUpdateFilters.isVisible = status.isUpdating
                    }
                }
                launch {
                    com.example.webview.AdTrackerBlocker.blockedCountFlow.collect { blocked ->
                        if (_binding == null) return@collect
                        val rules = com.example.webview.AdTrackerBlocker.totalRuleCount()
                        binding.storageCard.tvShieldStats.text = getString(
                            R.string.shield_filters_stats,
                            rules.toString(),
                            blocked.toString()
                        )
                    }
                }
            }
        }
    }

    private fun updateCacheSizeLabel() {
        if (_binding == null) return
        val app = requireActivity().application as SiteHubApp
        val bytes = app.faviconCache.diskSizeBytes()
        binding.storageCard.tvFaviconCacheSize.text = if (bytes <= 0L) {
            getString(R.string.storage_cache_size_zero)
        } else {
            getString(
                R.string.storage_cache_size,
                Formatter.formatShortFileSize(requireContext(), bytes)
            )
        }
    }

    private fun showClearWebViewDataConfirmation() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.storage_clear_cookies_title)
            .setMessage(R.string.storage_clear_cookies_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.storage_clear_cookies_confirm) { _, _ ->
                runCatching {
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.removeAllCookies(null)
                    cookieManager.flush()
                    WebStorage.getInstance().deleteAllData()
                    WebView(requireContext()).apply {
                        clearCache(true)
                        destroy()
                    }
                }
                FaviconDecoder.clearAllCache()
                updateCacheSizeLabel()
                showSnackbar(getString(R.string.storage_cookies_cleared))
            }
            .show()
    }

    private var renderedCategoriesKey: String = ""

    private fun renderCategoryChips(categories: List<String>, selectedCategory: String) {
        val key = "${categories.joinToString("|")}|$selectedCategory"
        if (key == renderedCategoriesKey) return
        renderedCategoriesKey = key

        val group = binding.filterBar.chipGroupCategories
        group.setOnCheckedStateChangeListener(null)
        group.removeAllViews()

        val allChips = listOf("" to getString(R.string.manager_filter_all)) +
            categories.map { it to it }

        allChips.forEach { (value, label) ->
            val chip = Chip(requireContext()).apply {
                id = View.generateViewId()
                text = label
                isCheckable = true
                isChecked = value.equals(selectedCategory, ignoreCase = true)
                tag = value
            }
            group.addView(chip)
        }

        group.setOnCheckedStateChangeListener { chipGroup, checkedIds ->
            val checkedId = checkedIds.firstOrNull()
            val selected = if (checkedId != null) {
                chipGroup.findViewById<Chip>(checkedId)?.tag as? String ?: ""
            } else {
                ""
            }
            viewModel.selectCategory(selected)
        }
    }

    private fun submitUrl() {
        val raw = binding.etUrl.text?.toString().orEmpty()
        hideKeyboard()
        viewModel.addSite(raw)
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        binding.tilUrl.error = state.urlError
                        binding.btnAddSite.isEnabled = !state.isAdding
                        binding.btnAddSite.text = if (state.isAdding) "" else getString(R.string.manager_add)
                        binding.btnAddSite.icon = if (state.isAdding) {
                            null
                        } else {
                            androidx.core.content.ContextCompat.getDrawable(requireContext(), R.drawable.ic_add)
                        }
                        binding.progressAddSite.isVisible = state.isAdding
                        binding.btnExportJson.isEnabled = !state.isTransferringJson && state.sites.isNotEmpty()
                        binding.btnImportJson.isEnabled = !state.isTransferringJson

                        val filtered = state.filteredSites
                        val isEmpty = filtered.isEmpty()
                        binding.layoutManagerEmpty.isVisible = isEmpty
                        binding.rvManagedSites.isVisible = !isEmpty
                        binding.filterBar.btnRefreshAll.isEnabled = !state.isRefreshingAll && state.sites.isNotEmpty()
                        binding.filterBar.btnRefreshAll.alpha = if (state.isRefreshingAll) 0f else 1f
                        binding.filterBar.progressRefreshAll.isVisible = state.isRefreshingAll
                        binding.tvSavedSectionTitle.text = if (state.sites.isEmpty()) {
                            getString(R.string.manager_saved_sites_section)
                        } else if (state.isFiltered) {
                            "${getString(R.string.manager_saved_sites_section)} (${filtered.size}/${state.sites.size})"
                        } else {
                            "${getString(R.string.manager_saved_sites_section)} (${state.sites.size})"
                        }

                        renderCategoryChips(state.availableCategories, state.selectedCategory)
                        siteAdapter.submitSites(
                            newSites = filtered,
                            newReloadingIds = state.reloadingSiteIds,
                            allowDrag = !state.isFiltered
                        )
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is SiteManagerEvent.ClearUrlInput -> binding.etUrl.text?.clear()
                            is SiteManagerEvent.CacheChanged -> updateCacheSizeLabel()
                            is SiteManagerEvent.ShowMessage -> showSnackbar(event.message, event.isError)
                        }
                    }
                }
            }
        }
    }

    private fun showSiteOverflowMenu(anchor: View, site: Site) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menuInflater.inflate(R.menu.site_item_menu, popup.menu)
        popup.menu.findItem(R.id.menu_set_default)?.apply {
            isEnabled = !site.isDefault
            title = getString(
                if (site.isDefault) R.string.action_already_default else R.string.action_set_default
            )
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_set_default -> {
                    viewModel.setDefaultSite(site)
                    true
                }
                R.id.menu_reload -> {
                    viewModel.reloadSiteMetadata(site)
                    true
                }
                R.id.menu_rename -> {
                    showRenameDialog(site)
                    true
                }
                R.id.menu_settings -> {
                    showSiteSettingsDialog(site)
                    true
                }
                R.id.menu_delete -> {
                    showDeleteConfirmation(site)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showRenameDialog(site: Site) {
        val dialogBinding = DialogRenameSiteBinding.inflate(layoutInflater)
        dialogBinding.etRename.setText(site.name)
        dialogBinding.etRename.setSelection(site.name.length)
        dialogBinding.etEditUrl.setText(site.url)
        dialogBinding.etEditCategory.setText(site.category)

        val applyPreset: (String) -> Unit = { preset ->
            dialogBinding.etEditCategory.setText(preset)
            dialogBinding.etEditCategory.setSelection(preset.length)
        }
        dialogBinding.chipPresetVideo.setOnClickListener { applyPreset(getString(R.string.category_video)) }
        dialogBinding.chipPresetMusic.setOnClickListener { applyPreset(getString(R.string.category_music)) }
        dialogBinding.chipPresetNews.setOnClickListener { applyPreset(getString(R.string.category_news)) }
        dialogBinding.chipPresetTools.setOnClickListener { applyPreset(getString(R.string.category_tools)) }

        dialogBinding.etRename.doAfterTextChanged { dialogBinding.tilRename.error = null }
        dialogBinding.etEditUrl.doAfterTextChanged { dialogBinding.tilEditUrl.error = null }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_edit_site_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()

        dialog.setOnShowListener {
            val saveButton = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            saveButton.setOnClickListener {
                val newName = dialogBinding.etRename.text?.toString().orEmpty().trim()
                val newUrl = dialogBinding.etEditUrl.text?.toString().orEmpty().trim()
                val newCategory = dialogBinding.etEditCategory.text?.toString().orEmpty().trim()
                if (newName.isEmpty()) {
                    dialogBinding.tilRename.error = getString(R.string.dialog_rename_empty_error)
                    return@setOnClickListener
                }
                saveButton.isEnabled = false
                viewModel.editSiteDetails(
                    site = site,
                    newName = newName,
                    newUrl = newUrl,
                    newCategory = newCategory,
                    onError = { message ->
                        saveButton.isEnabled = true
                        dialogBinding.tilEditUrl.error = message
                    },
                    onSuccess = {
                        dialog.dismiss()
                    }
                )
            }
        }
        dialog.show()
    }

    private fun showSiteSettingsDialog(site: Site) {
        val dialogBinding = DialogSiteSettingsBinding.inflate(layoutInflater)
        dialogBinding.switchDesktopMode.isChecked = site.settings.desktopMode
        dialogBinding.switchBlockPopups.isChecked = site.settings.blockPopups
        dialogBinding.switchKeepScreenOn.isChecked = site.settings.keepScreenOn
        dialogBinding.switchUseNativePlayer.isChecked = site.settings.useNativePlayer
        dialogBinding.switchBlockAds.isChecked = site.settings.blockAds

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("${site.name} · ${getString(R.string.settings_sheet_title)}")
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val updated = SiteSettings(
                    desktopMode = dialogBinding.switchDesktopMode.isChecked,
                    blockPopups = dialogBinding.switchBlockPopups.isChecked,
                    keepScreenOn = dialogBinding.switchKeepScreenOn.isChecked,
                    useNativePlayer = dialogBinding.switchUseNativePlayer.isChecked,
                    blockAds = dialogBinding.switchBlockAds.isChecked
                )
                viewModel.updateSiteSettings(site, updated)
            }
            .show()
    }

    private fun showDeleteConfirmation(site: Site) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_delete_title)
            .setMessage(getString(R.string.dialog_delete_message, site.name, site.url))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.dialog_delete_confirm) { _, _ ->
                viewModel.deleteSite(site)
            }
            .show()
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etUrl.windowToken, 0)
    }

    private fun showSnackbar(message: String, isError: Boolean = false) {
        val snackbar = Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
        if (isError) {
            snackbar.setBackgroundTint(
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.status_error_bg)
            )
            snackbar.setTextColor(
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.status_error)
            )
        }
        snackbar.show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val ARG_PENDING_SHARED_URL = "pending_shared_url"
    }
}
