package com.example.ui.downloads

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.PopupMenu
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.SiteHubApp
import com.example.databinding.ActivityDownloadsBinding
import com.example.databinding.DialogAddDownloadBinding
import com.example.downloader.detector.AvailabilityFilter
import com.example.downloader.detector.CollectionSort
import com.example.downloader.detector.DetectionState
import com.example.downloader.detector.FormatFilter
import com.example.downloader.detector.MediaUrlClassifier
import com.example.downloader.detector.VideoFormatGroup
import com.example.downloader.detector.VideoVariant
import com.example.downloader.plugins.PluginDiagnostics
import com.example.downloader.plugins.PluginUpdateStatus
import com.example.downloader.model.DownloadAnalyticsSnapshot
import com.example.downloader.model.DownloadCategory
import com.example.downloader.model.DownloadRequestSpec
import com.example.downloader.model.DownloadStatus
import com.example.downloader.model.DownloadTask
import com.example.downloader.model.MediaKind
import com.example.downloader.model.ProxyConfig
import com.example.downloader.model.StreamProtocol
import com.example.downloader.util.DownloadFormatters
import com.example.player.NativePlayerActivity
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Advanced Download Manager & Video Detector Activity powered by [com.example.downloader.engine.SiteHubDownloadManager].
 * Provides live speed analytics + graph, multi-connection chunk tracking, category filters,
 * search, HLS/DASH quality inspector, clipboard URL detection, and engine settings.
 */
class DownloadsActivity : AppCompatActivity() {

    private enum class Section(val labelRes: Int) {
        ALL(R.string.dl_tab_all),
        ACTIVE(R.string.dl_tab_active),
        QUEUE(R.string.dl_tab_queue),
        COMPLETED(R.string.dl_tab_completed),
        FAILED(R.string.dl_tab_failed),
        DETECTOR(R.string.vd_panel_title),
        PLUGINS(R.string.plg_tab_title),
        SETTINGS(R.string.dl_tab_settings)
    }

    private lateinit var binding: ActivityDownloadsBinding
    private lateinit var downloadsAdapter: DownloadsAdapter
    private lateinit var collectionAdapter: VideoCollectionAdapter
    private lateinit var pluginAdapter: PluginDiagnosticsAdapter

    private val downloadManager by lazy { (application as SiteHubApp).downloadManager }

    private var allTasks: List<DownloadTask> = emptyList()
    private var allGroups: List<VideoFormatGroup> = emptyList()
    private var visibleGroups: List<VideoFormatGroup> = emptyList()
    private var activePageUrl: String = ""
    private var filterCurrentPageOnly: Boolean = false
    private var detectorSearchQuery: String = ""
    private var detectorFormatFilter: FormatFilter = FormatFilter.ALL
    private var detectorAvailFilter: AvailabilityFilter = AvailabilityFilter.ALL
    private var detectorSort: CollectionSort = CollectionSort.SIZE_DESC
    private var detectorState: DetectionState = DetectionState.ACTIVE
    private var isUpdatingSelectAllCheckbox: Boolean = false

    private var currentSection: Section = Section.ALL
    private var currentCategory: DownloadCategory = DownloadCategory.ALL
    private var searchQuery: String = ""
    private var lastClipboardPrompted: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityDownloadsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyInsets()
        setupHeader()
        setupTabsAndCategories()
        setupDetectorHeader()
        setupPluginsHeader()
        setupLists()
        setupSettingsPanel()
        observeEngine()

        if (intent.getBooleanExtra(EXTRA_OPEN_DETECTOR, false)) {
            binding.tabSections.getTabAt(Section.DETECTOR.ordinal)?.select()
        }
        intent.getStringExtra(EXTRA_PREFILL_URL)?.takeIf { it.isNotBlank() }?.let { url ->
            showAddDownloadDialog(prefillUrl = url)
        }
    }

    override fun onResume() {
        super.onResume()
        checkClipboardForDownloadUrl()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.downloadsRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
    }

    private fun setupHeader() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnAddUrl.setOnClickListener { showAddDownloadDialog() }
        binding.fabAddDownload.setOnClickListener { showAddDownloadDialog() }
        binding.btnMoreMenu.setOnClickListener { anchor ->
            PopupMenu(this, anchor).apply {
                menu.add(0, 1, 0, R.string.dl_action_pause_all)
                menu.add(0, 2, 1, R.string.dl_action_resume_all)
                menu.add(0, 3, 2, R.string.dl_action_clear_history)
                menu.add(0, 4, 3, R.string.dl_action_clear_detected)
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> {
                            downloadManager.pauseAll()
                            showSnack(getString(R.string.dl_paused_all))
                        }
                        2 -> {
                            downloadManager.resumeAll()
                            showSnack(getString(R.string.dl_resumed_all))
                        }
                        3 -> {
                            downloadManager.clearHistory()
                            showSnack(getString(R.string.dl_history_cleared))
                        }
                        4 -> {
                            downloadManager.videoDetector.clearAll()
                            showSnack(getString(R.string.dl_detected_cleared))
                        }
                    }
                    true
                }
            }.show()
        }
    }

    private fun setupTabsAndCategories() {
        Section.entries.forEach { section ->
            binding.tabSections.addTab(
                binding.tabSections.newTab().setText(section.labelRes)
            )
        }
        binding.tabSections.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                currentSection = Section.entries[tab.position]
                applyFilters()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        DownloadCategory.entries.forEach { cat ->
            val chip = Chip(this).apply {
                id = cat.ordinal + 1000
                text = cat.label
                isCheckable = true
                isChecked = cat == DownloadCategory.ALL
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        currentCategory = cat
                        applyFilters()
                    }
                }
            }
            binding.chipGroupCategories.addView(chip)
        }

        binding.etSearchDownloads.doAfterTextChanged { text ->
            searchQuery = text?.toString().orEmpty().trim()
            applyFilters()
        }
    }

    private fun setupDetectorHeader() {
        val dh = binding.detectedHeader
        val detector = downloadManager.videoDetector

        dh.btnToggleMonitor.setOnClickListener {
            if (detector.isMonitoringActive()) {
                detector.pauseMonitoring()
            } else {
                detector.resumeMonitoring()
            }
        }

        dh.btnScopeToggle.setOnClickListener {
            filterCurrentPageOnly = !filterCurrentPageOnly
            dh.btnScopeToggle.setText(
                if (filterCurrentPageOnly) R.string.vd_scope_current_page else R.string.vd_scope_all_pages
            )
            applyFilters()
        }

        dh.btnDownloadAllDetected.setOnClickListener {
            val targets = visibleGroups.filter { it.canDownload }
            enqueueMultipleGroups(targets)
        }

        dh.etSearchDetected.doAfterTextChanged { text ->
            detectorSearchQuery = text?.toString().orEmpty().trim()
            applyFilters()
        }

        dh.btnSortDetected.setOnClickListener { anchor ->
            PopupMenu(this, anchor).apply {
                menu.add(0, CollectionSort.SIZE_DESC.ordinal, 0, R.string.vd_sort_size)
                menu.add(0, CollectionSort.NEWEST.ordinal, 1, R.string.vd_sort_newest)
                menu.add(0, CollectionSort.RESOLUTION.ordinal, 2, R.string.vd_sort_resolution)
                menu.add(0, CollectionSort.DURATION.ordinal, 3, R.string.vd_sort_duration)
                setOnMenuItemClickListener { item ->
                    detectorSort = CollectionSort.entries[item.itemId]
                    dh.btnSortDetected.setText(
                        when (detectorSort) {
                            CollectionSort.SIZE_DESC -> R.string.vd_sort_size
                            CollectionSort.NEWEST -> R.string.vd_sort_newest
                            CollectionSort.RESOLUTION -> R.string.vd_sort_resolution
                            CollectionSort.DURATION -> R.string.vd_sort_duration
                        }
                    )
                    applyFilters()
                    true
                }
            }.show()
        }

        FormatFilter.entries.forEach { fmt ->
            val chip = Chip(this).apply {
                id = fmt.ordinal + 2000
                text = fmt.label
                isCheckable = true
                isChecked = fmt == FormatFilter.ALL
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        detectorFormatFilter = fmt
                        applyFilters()
                    }
                }
            }
            dh.chipGroupFormats.addView(chip)
        }

        dh.btnAvailFilter.setOnClickListener { anchor ->
            PopupMenu(this, anchor).apply {
                menu.add(0, AvailabilityFilter.ALL.ordinal, 0, R.string.vd_avail_all)
                menu.add(0, AvailabilityFilter.DOWNLOADABLE.ordinal, 1, R.string.vd_avail_downloadable)
                menu.add(0, AvailabilityFilter.RESTRICTED.ordinal, 2, R.string.vd_avail_restricted)
                setOnMenuItemClickListener { item ->
                    detectorAvailFilter = AvailabilityFilter.entries[item.itemId]
                    dh.btnAvailFilter.setText(
                        when (detectorAvailFilter) {
                            AvailabilityFilter.ALL -> R.string.vd_avail_all
                            AvailabilityFilter.DOWNLOADABLE -> R.string.vd_avail_downloadable
                            AvailabilityFilter.RESTRICTED -> R.string.vd_avail_restricted
                        }
                    )
                    applyFilters()
                    true
                }
            }.show()
        }

        dh.cbSelectAll.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSelectAllCheckbox) {
                detector.selectAll(visibleGroups.map { it.id }.toSet(), checked)
            }
        }

        dh.btnDownloadSelected.setOnClickListener {
            val targets = visibleGroups.filter { it.isSelected && it.canDownload }
            enqueueMultipleGroups(targets)
        }

        dh.btnRemoveSelected.setOnClickListener {
            detector.removeSelected()
        }

        dh.btnClearCollection.setOnClickListener {
            if (filterCurrentPageOnly && activePageUrl.isNotBlank()) {
                detector.clearForPage(activePageUrl)
            } else {
                detector.clearAll()
            }
            showSnack(getString(R.string.dl_detected_cleared))
        }
    }

    private fun setupLists() {
        downloadsAdapter = DownloadsAdapter(
            onCardClick = { task ->
                if (task.status == DownloadStatus.COMPLETED) openTaskFile(task) else showTaskDetailsDialog(task)
            },
            onPauseResumeClick = { task ->
                when (task.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.PROBING, DownloadStatus.MERGING, DownloadStatus.QUEUED ->
                        downloadManager.pause(task.id)
                    DownloadStatus.PAUSED, DownloadStatus.SCHEDULED ->
                        downloadManager.resume(task.id)
                    DownloadStatus.FAILED, DownloadStatus.CANCELED ->
                        downloadManager.retry(task.id)
                    DownloadStatus.COMPLETED ->
                        openTaskFile(task)
                }
            },
            onSecondaryActionClick = { task ->
                when (task.status) {
                    DownloadStatus.COMPLETED, DownloadStatus.FAILED, DownloadStatus.CANCELED ->
                        openContainingFolder(task)
                    else -> downloadManager.cancel(task.id)
                }
            },
            onCancelOrDeleteClick = { task -> confirmDeleteTask(task) }
        )

        binding.rvDownloads.apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            adapter = downloadsAdapter
            itemAnimator = null
        }

        collectionAdapter = VideoCollectionAdapter(
            onToggleSelect = { group -> downloadManager.videoDetector.toggleSelect(group.id) },
            onToggleExpand = { group -> downloadManager.videoDetector.toggleExpand(group.id) },
            onDownloadGroup = { group -> enqueueGroup(group) },
            onDownloadVariant = { group, variant -> enqueueVariant(group, variant) },
            onPreview = { group ->
                val url = group.primaryUrl
                if (url.isNotBlank() && group.canDownload) {
                    startActivity(NativePlayerActivity.createIntent(this, url, group.title))
                } else {
                    showSnack(group.drmReason ?: getString(R.string.dl_detector_drm_notice))
                }
            },
            onInspectQualities = { group -> inspectGroupQualities(group) },
            onCopyUrl = { group -> copyUrl(group.primaryUrl) },
            onRemove = { group -> downloadManager.videoDetector.removeGroup(group.id) }
        )
        binding.rvDetectedMedia.apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            adapter = collectionAdapter
            itemAnimator = null
        }

        pluginAdapter = PluginDiagnosticsAdapter { plugin, enabled ->
            downloadManager.pluginRegistry.setPluginEnabled(plugin.pluginId, enabled)
        }
        binding.rvPlugins.apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity)
            adapter = pluginAdapter
            itemAnimator = null
        }
    }

    private fun setupPluginsHeader() {
        val ph = binding.pluginsHeader
        ph.btnCrawlPageUrl.setOnClickListener { showCrawlPageDialog() }
        ph.btnUpdatePackUrl.setOnClickListener { showUpdateRulePackUrlDialog() }
        ph.btnImportPackJson.setOnClickListener { showImportRulePackJsonDialog() }
        ph.btnResetPack.setOnClickListener {
            downloadManager.pluginUpdater.resetToBundled()
            showSnack(getString(R.string.plg_pack_reset))
        }
    }

    private fun setupSettingsPanel() {
        val sp = binding.settingsPanel
        sp.sliderMaxSimultaneous.addOnChangeListener { _, value, _ ->
            sp.tvMaxSimLabel.text = getString(R.string.dl_settings_max_sim_fmt, value.toInt())
        }
        sp.sliderDefaultConnections.addOnChangeListener { _, value, _ ->
            sp.tvDefaultConnLabel.text = getString(R.string.dl_settings_conn_fmt, value.toInt())
        }

        lifecycleScope.launch {
            val s = downloadManager.preferences.getSettings()
            sp.sliderMaxSimultaneous.value = s.maxSimultaneousDownloads.toFloat()
            sp.tvMaxSimLabel.text = getString(R.string.dl_settings_max_sim_fmt, s.maxSimultaneousDownloads)
            sp.sliderDefaultConnections.value = s.connectionsPerDownload.toFloat()
            sp.tvDefaultConnLabel.text = getString(R.string.dl_settings_conn_fmt, s.connectionsPerDownload)
            sp.etGlobalSpeedLimitKb.setText((s.globalSpeedLimitBytesPerSec / 1024L).takeIf { it > 0L }?.toString().orEmpty())
            sp.etDownloadSubDir.setText(s.customSubDirectory)
            sp.etDefaultUserAgent.setText(s.customUserAgent)
            sp.switchAutoSha256.isChecked = s.autoVerifySha256
            sp.switchWifiScheduled.isChecked = s.wifiOnlyScheduled
            sp.switchClipboardDetect.isChecked = s.clipboardDetectionEnabled
            sp.switchBrowserIntercept.isChecked = s.browserInterceptionEnabled
            sp.switchProxyEnabled.isChecked = s.proxyConfig.enabled
            sp.etProxyHost.setText(s.proxyConfig.host)
            sp.etProxyPort.setText(s.proxyConfig.port.toString())
            sp.switchProxySocks.isChecked = s.proxyConfig.isSocks
        }

        sp.btnSaveDownloadSettings.setOnClickListener {
            lifecycleScope.launch {
                val limitKb = sp.etGlobalSpeedLimitKb.text?.toString()?.trim()?.toLongOrNull() ?: 0L
                val proxyPort = sp.etProxyPort.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1, 65535) ?: 8080
                downloadManager.preferences.update { cur ->
                    cur.copy(
                        maxSimultaneousDownloads = sp.sliderMaxSimultaneous.value.toInt(),
                        connectionsPerDownload = sp.sliderDefaultConnections.value.toInt(),
                        globalSpeedLimitBytesPerSec = limitKb.coerceAtLeast(0L) * 1024L,
                        customSubDirectory = sp.etDownloadSubDir.text?.toString()?.trim().orEmpty().ifBlank { "SiteHubDownloads" },
                        customUserAgent = sp.etDefaultUserAgent.text?.toString()?.trim().orEmpty(),
                        autoVerifySha256 = sp.switchAutoSha256.isChecked,
                        wifiOnlyScheduled = sp.switchWifiScheduled.isChecked,
                        clipboardDetectionEnabled = sp.switchClipboardDetect.isChecked,
                        browserInterceptionEnabled = sp.switchBrowserIntercept.isChecked,
                        proxyConfig = ProxyConfig(
                            enabled = sp.switchProxyEnabled.isChecked,
                            host = sp.etProxyHost.text?.toString()?.trim().orEmpty(),
                            port = proxyPort,
                            isSocks = sp.switchProxySocks.isChecked
                        )
                    )
                }
                showSnack(getString(R.string.dl_settings_saved))
            }
        }
    }

    private fun observeEngine() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    downloadManager.tasksFlow.collect { tasks ->
                        allTasks = tasks
                        applyFilters()
                    }
                }
                launch {
                    downloadManager.analyticsFlow.collect { snap ->
                        renderAnalytics(snap)
                    }
                }
                launch {
                    downloadManager.videoDetector.collectionsFlow.collect { groups ->
                        allGroups = groups
                        val detectorTab = binding.tabSections.getTabAt(Section.DETECTOR.ordinal)
                        detectorTab?.text = if (groups.isEmpty()) {
                            getString(R.string.vd_panel_title)
                        } else {
                            "${getString(R.string.vd_panel_title)} (${groups.size})"
                        }
                        if (currentSection == Section.DETECTOR) {
                            applyFilters()
                        }
                    }
                }
                launch {
                    downloadManager.videoDetector.detectionState.collect { state ->
                        detectorState = state
                        renderDetectionStateChip()
                    }
                }
                launch {
                    downloadManager.videoDetector.activePageUrl.collect { pageUrl ->
                        activePageUrl = pageUrl
                        if (currentSection == Section.DETECTOR && filterCurrentPageOnly) {
                            applyFilters()
                        }
                    }
                }
                launch {
                    downloadManager.pluginRegistry.diagnosticsFlow.collect { list ->
                        pluginAdapter.submitList(list)
                        val tab = binding.tabSections.getTabAt(Section.PLUGINS.ordinal)
                        tab?.text = "${getString(R.string.plg_tab_title)} (${list.size})"
                    }
                }
                launch {
                    downloadManager.pluginUpdater.statusFlow.collect { st ->
                        renderPluginUpdateStatus(st)
                    }
                }
                launch {
                    downloadManager.duplicateEvents.collect { notice ->
                        if (notice != null) {
                            downloadManager.consumeDuplicateNotice()
                            Snackbar.make(
                                binding.root,
                                getString(R.string.dl_duplicate_detected, notice.fileName),
                                Snackbar.LENGTH_LONG
                            ).setAction(R.string.dl_duplicate_add_anyway) {
                                lifecycleScope.launch {
                                    downloadManager.enqueue(
                                        DownloadRequestSpec(url = notice.url, fileName = notice.fileName),
                                        allowDuplicate = true
                                    )
                                }
                            }.show()
                        }
                    }
                }
            }
        }
    }

    private fun renderAnalytics(snap: DownloadAnalyticsSnapshot) {
        binding.tvCurrentSpeed.text = DownloadFormatters.formatSpeed(snap.totalSpeedBytesPerSec)
        binding.tvAvgPeakSpeed.text = getString(
            R.string.dl_analytics_avg_peak_fmt,
            DownloadFormatters.formatSpeed(snap.averageSpeedBytesPerSec),
            DownloadFormatters.formatSpeed(snap.peakSpeedBytesPerSec)
        )
        binding.tvGlobalEta.text = if (snap.estimatedEtaSeconds > 0L) {
            getString(R.string.dl_analytics_eta_fmt, DownloadFormatters.formatEta(snap.estimatedEtaSeconds))
        } else {
            getString(R.string.dl_analytics_remaining_fmt, DownloadFormatters.formatBytes(snap.totalRemainingBytes))
        }
        binding.speedGraphView.submitSamples(snap.speedHistory)

        binding.tvKpiActive.text = getString(R.string.dl_kpi_active_fmt, snap.activeCount)
        binding.tvKpiQueued.text = getString(R.string.dl_kpi_queued_fmt, snap.queuedCount)
        binding.tvKpiDone.text = getString(R.string.dl_kpi_done_fmt, snap.completedCount)
        binding.tvKpiFailed.text = getString(R.string.dl_kpi_failed_fmt, snap.failedCount)
        binding.tvKpiDownloaded.text = DownloadFormatters.formatBytes(snap.totalDownloadedBytes)

        binding.tvHeaderSubtitle.text = if (snap.activeCount > 0) {
            "${snap.activeCount} active • ${DownloadFormatters.formatSpeed(snap.totalSpeedBytesPerSec)}"
        } else {
            getString(R.string.dl_manager_subtitle_idle)
        }
    }

    private fun renderDetectionStateChip() {
        val dh = binding.detectedHeader
        dh.tvDetectionStateChip.text = detectorState.label.uppercase()
        val colorRes = when (detectorState) {
            DetectionState.ACTIVE -> R.color.status_success
            DetectionState.PAUSED -> R.color.badge_default_amber
            DetectionState.DISABLED -> R.color.status_error
        }
        dh.tvDetectionStateChip.setTextColor(ContextCompat.getColor(this, colorRes))
        dh.btnToggleMonitor.setText(
            if (detectorState == DetectionState.ACTIVE) R.string.vd_action_pause else R.string.vd_action_resume
        )
    }

    private fun renderPluginUpdateStatus(status: PluginUpdateStatus) {
        val ph = binding.pluginsHeader
        ph.tvPackStatus.text = when {
            status.isUpdating -> getString(R.string.plg_pack_updating)
            !status.lastError.isNullOrBlank() -> "Pack ${status.packVersion} • Error: ${status.lastError}"
            else -> getString(R.string.plg_pack_status_fmt, status.packVersion, status.loadedRuleCount)
        }
    }

    private fun applyFilters() {
        val isSettings = currentSection == Section.SETTINGS
        val isDetector = currentSection == Section.DETECTOR
        val isPlugins = currentSection == Section.PLUGINS

        binding.scrollCategories.isVisible = !isSettings && !isDetector && !isPlugins
        binding.layoutSearchRow.isVisible = !isSettings && !isDetector && !isPlugins
        binding.detectedHeader.root.isVisible = isDetector
        binding.pluginsHeader.root.isVisible = isPlugins
        binding.rvPlugins.isVisible = isPlugins
        binding.fabAddDownload.isVisible = !isSettings && !isDetector && !isPlugins
        binding.settingsPanel.root.isVisible = isSettings

        if (isSettings || isPlugins) {
            binding.rvDownloads.isVisible = false
            binding.rvDetectedMedia.isVisible = false
            binding.layoutDownloadsEmpty.isVisible = false
            return
        }

        if (isDetector) {
            binding.rvDownloads.isVisible = false
            val activeUrls = allTasks
                .filter { it.status.isActive }
                .map { MediaUrlClassifier.normalizeUrl(it.url) }
                .toSet()
            val enrichedGroups = allGroups.map { g ->
                g.copy(isDownloading = g.variants.any { it.normalizedUrl in activeUrls })
            }
            val detector = downloadManager.videoDetector
            val stats = detector.statsForGroups(enrichedGroups, activeUrls)
            val dh = binding.detectedHeader
            dh.tvCollectionStats.text = getString(
                R.string.vd_stats_fmt,
                stats.totalDetected,
                stats.downloadableCount,
                stats.downloadingCount
            )
            renderDetectionStateChip()

            val pageFilter = if (filterCurrentPageOnly) activePageUrl.takeIf { it.isNotBlank() } else null
            visibleGroups = detector.filterAndSort(
                groups = enrichedGroups,
                pageUrlFilter = pageFilter,
                searchQuery = detectorSearchQuery,
                formatFilter = detectorFormatFilter,
                availabilityFilter = detectorAvailFilter,
                sort = detectorSort
            )

            val selectedCount = visibleGroups.count { it.isSelected }
            val hasSelected = selectedCount > 0
            dh.btnDownloadSelected.isVisible = hasSelected && visibleGroups.any { it.isSelected && it.canDownload }
            dh.btnRemoveSelected.isVisible = hasSelected
            dh.btnDownloadAllDetected.isEnabled = visibleGroups.any { it.canDownload }
            dh.btnDownloadAllDetected.alpha = if (dh.btnDownloadAllDetected.isEnabled) 1f else 0.45f

            isUpdatingSelectAllCheckbox = true
            dh.cbSelectAll.isChecked = visibleGroups.isNotEmpty() && selectedCount == visibleGroups.size
            isUpdatingSelectAllCheckbox = false

            binding.rvDetectedMedia.isVisible = visibleGroups.isNotEmpty()
            binding.layoutDownloadsEmpty.isVisible = visibleGroups.isEmpty()
            if (allGroups.isEmpty()) {
                binding.tvEmptyTitle.setText(R.string.dl_detector_empty_title)
                binding.tvEmptySubtitle.setText(R.string.dl_detector_empty_subtitle)
            } else {
                binding.tvEmptyTitle.setText(R.string.vd_no_matches_title)
                binding.tvEmptySubtitle.setText(R.string.vd_no_matches_subtitle)
            }
            collectionAdapter.submitList(visibleGroups)
            return
        }

        binding.rvDetectedMedia.isVisible = false

        val filtered = allTasks.filter { task ->
            val sectionMatch = when (currentSection) {
                Section.ALL -> true
                Section.ACTIVE -> task.status.isActive
                Section.QUEUE -> task.status == DownloadStatus.QUEUED ||
                    task.status == DownloadStatus.SCHEDULED ||
                    task.status == DownloadStatus.PAUSED
                Section.COMPLETED -> task.status == DownloadStatus.COMPLETED
                Section.FAILED -> task.status == DownloadStatus.FAILED || task.status == DownloadStatus.CANCELED
                else -> true
            }
            val categoryMatch = currentCategory == DownloadCategory.ALL || task.category == currentCategory
            val queryMatch = searchQuery.isEmpty() ||
                task.fileName.contains(searchQuery, ignoreCase = true) ||
                task.url.contains(searchQuery, ignoreCase = true)
            sectionMatch && categoryMatch && queryMatch
        }

        binding.rvDownloads.isVisible = filtered.isNotEmpty()
        binding.layoutDownloadsEmpty.isVisible = filtered.isEmpty()
        binding.tvEmptyTitle.setText(R.string.downloads_empty_title)
        binding.tvEmptySubtitle.setText(R.string.downloads_empty_subtitle)
        downloadsAdapter.submitList(filtered)
    }

    private fun checkClipboardForDownloadUrl() {
        lifecycleScope.launch {
            val settings = downloadManager.preferences.getSettings()
            if (!settings.clipboardDetectionEnabled) return@launch
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@launch
            val text = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (text.isEmpty() || text == lastClipboardPrompted) return@launch
            if (!text.startsWith("http://") && !text.startsWith("https://")) return@launch
            val kind = com.example.downloader.detector.VideoDetectionEngine.classify(text)
            if (kind != null && kind.isDownloadable) {
                lastClipboardPrompted = text
                Snackbar.make(
                    binding.root,
                    getString(R.string.dl_clipboard_detected),
                    Snackbar.LENGTH_LONG
                ).setAction(R.string.dl_fab_add) {
                    showAddDownloadDialog(prefillUrl = text)
                }.show()
            }
        }
    }

    private fun showAddDownloadDialog(prefillUrl: String = "") {
        val dlgBinding = DialogAddDownloadBinding.inflate(layoutInflater)
        if (prefillUrl.isNotBlank()) dlgBinding.etDownloadUrl.setText(prefillUrl)

        lifecycleScope.launch {
            val s = downloadManager.preferences.getSettings()
            dlgBinding.sliderConnections.value = s.connectionsPerDownload.toFloat()
            dlgBinding.tvConnectionsLabel.text = getString(R.string.dl_add_connections_fmt, s.connectionsPerDownload)
            dlgBinding.etUserAgent.setText(s.customUserAgent)
        }

        dlgBinding.sliderConnections.addOnChangeListener { _, value, _ ->
            dlgBinding.tvConnectionsLabel.text = getString(R.string.dl_add_connections_fmt, value.toInt())
        }
        dlgBinding.btnToggleAdvanced.setOnClickListener {
            dlgBinding.layoutAdvancedFields.isVisible = !dlgBinding.layoutAdvancedFields.isVisible
        }
        dlgBinding.btnPasteClipboard.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (clip.isNotEmpty()) dlgBinding.etDownloadUrl.setText(clip)
        }
        dlgBinding.btnProbeUrl.setOnClickListener {
            val url = dlgBinding.etDownloadUrl.text?.toString()?.trim().orEmpty()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                showSnack(getString(R.string.player_url_invalid))
                return@setOnClickListener
            }
            dlgBinding.progressProbe.isVisible = true
            dlgBinding.tvProbeSummary.isVisible = false
            lifecycleScope.launch {
                val headers = parseHeadersText(dlgBinding.etHeaders.text?.toString().orEmpty())
                val cookies = dlgBinding.etCookies.text?.toString()?.trim()
                val ua = dlgBinding.etUserAgent.text?.toString()?.trim()
                val proxy = downloadManager.preferences.getSettings().proxyConfig
                val res = withContext(Dispatchers.IO) {
                    downloadManager.httpEngine.probe(url, headers, cookies, ua, proxy)
                }
                dlgBinding.progressProbe.isVisible = false
                res.onSuccess { meta ->
                    if (dlgBinding.etFileName.text.isNullOrBlank()) {
                        dlgBinding.etFileName.setText(meta.suggestedFileName)
                    }
                    dlgBinding.tvProbeSummary.isVisible = true
                    val size = if (meta.contentLength > 0L) DownloadFormatters.formatBytes(meta.contentLength) else "Unknown size"
                    val rangeLabel = if (meta.supportsRanges) "Range supported" else "Single connection"
                    dlgBinding.tvProbeSummary.text = "$size • $rangeLabel • ${meta.contentType ?: "file"}"
                }.onFailure { err ->
                    dlgBinding.tvProbeSummary.isVisible = true
                    dlgBinding.tvProbeSummary.text = err.message ?: "Probe failed"
                }
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dl_add_dialog_title)
            .setView(dlgBinding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.dl_add_start) { _, _ ->
                val url = dlgBinding.etDownloadUrl.text?.toString()?.trim().orEmpty()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    showSnack(getString(R.string.player_url_invalid))
                    return@setPositiveButton
                }
                val delayMin = dlgBinding.etScheduleMinutes.text?.toString()?.trim()?.toLongOrNull() ?: 0L
                val speedKb = dlgBinding.etSpeedLimitKb.text?.toString()?.trim()?.toLongOrNull() ?: 0L
                val spec = DownloadRequestSpec(
                    url = url,
                    fileName = dlgBinding.etFileName.text?.toString()?.trim(),
                    connections = dlgBinding.sliderConnections.value.toInt(),
                    speedLimitBytesPerSec = speedKb.coerceAtLeast(0L) * 1024L,
                    headers = parseHeadersText(dlgBinding.etHeaders.text?.toString().orEmpty()),
                    cookies = dlgBinding.etCookies.text?.toString()?.trim(),
                    userAgent = dlgBinding.etUserAgent.text?.toString()?.trim(),
                    expectedSha256 = dlgBinding.etExpectedSha256.text?.toString()?.trim(),
                    scheduledAtMs = if (delayMin > 0L) System.currentTimeMillis() + (delayMin * 60_000L) else 0L,
                    wifiOnly = dlgBinding.switchWifiOnly.isChecked
                )
                lifecycleScope.launch {
                    downloadManager.enqueue(spec)
                    showSnack(getString(R.string.dl_added_to_queue))
                }
            }
            .show()
    }

    private fun inspectGroupQualities(group: VideoFormatGroup) {
        if (!group.canDownload) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dl_detector_drm_title)
                .setMessage(group.drmReason ?: getString(R.string.dl_detector_drm_notice))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        showSnack(getString(R.string.dl_detector_inspecting))
        lifecycleScope.launch {
            val proxy = downloadManager.preferences.getSettings().proxyConfig
            val updated = downloadManager.videoDetector.validateAndEnrichGroup(group.id, proxy) ?: group
            if (!updated.canDownload) {
                MaterialAlertDialogBuilder(this@DownloadsActivity)
                    .setTitle(R.string.dl_detector_drm_title)
                    .setMessage(updated.drmReason ?: getString(R.string.dl_detector_drm_notice))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return@launch
            }
            if (updated.variants.size <= 1 && updated.audioTracks.isEmpty()) {
                enqueueGroup(updated)
                return@launch
            }
            val labels = mutableListOf<String>()
            val actions = mutableListOf<() -> Unit>()
            updated.variants.forEach { v ->
                val sizeStr = if (v.sizeBytes > 0L) " • ${DownloadFormatters.formatBytes(v.sizeBytes)}" else ""
                val drmTag = if (v.isDrmProtected) " [DRM]" else ""
                labels.add("${v.resolutionText} • ${v.formatLabel}$sizeStr$drmTag")
                actions.add { enqueueVariant(updated, v) }
            }
            updated.audioTracks.forEach { t ->
                labels.add("Audio only • ${t.label}")
                actions.add {
                    lifecycleScope.launch {
                        val conn = downloadManager.preferences.getSettings().connectionsPerDownload
                        val primary = updated.primaryVariant
                        downloadManager.enqueue(
                            DownloadRequestSpec(
                                url = t.url,
                                fileName = buildVariantFileName(updated.title, "audio_${t.label}", "m4a"),
                                mimeType = t.mimeType,
                                thumbnailUrl = updated.thumbnailUrl,
                                connections = conn,
                                headers = primary?.referer?.let { mapOf("Referer" to it) }.orEmpty(),
                                cookies = primary?.cookies,
                                userAgent = primary?.userAgent,
                                protocol = if (t.url.contains(".m3u8", true)) StreamProtocol.HLS else StreamProtocol.HTTP,
                                selectedQualityLabel = "Audio ${t.label}"
                            )
                        )
                        showSnack(getString(R.string.dl_added_to_queue))
                        binding.tabSections.getTabAt(Section.ALL.ordinal)?.select()
                    }
                }
            }
            MaterialAlertDialogBuilder(this@DownloadsActivity)
                .setTitle(updated.title.ifBlank { "Select quality" })
                .setItems(labels.toTypedArray()) { _, idx -> actions[idx]() }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
    }

    private fun enqueueGroup(group: VideoFormatGroup) {
        val variant = group.primaryVariant ?: run {
            showSnack(group.drmReason ?: getString(R.string.dl_detector_drm_notice))
            return
        }
        enqueueVariant(group, variant)
    }

    private fun enqueueVariant(group: VideoFormatGroup, variant: VideoVariant) {
        if (!group.canDownload || variant.isDrmProtected) {
            showSnack(group.drmReason ?: getString(R.string.dl_detector_drm_notice))
            return
        }
        val protocol = when (variant.kind) {
            MediaKind.HLS_STREAM -> StreamProtocol.HLS
            MediaKind.DASH_STREAM -> StreamProtocol.DASH
            else -> StreamProtocol.HTTP
        }
        lifecycleScope.launch {
            val conn = downloadManager.preferences.getSettings().connectionsPerDownload
            val defaultExt = when (protocol) {
                StreamProtocol.HLS, StreamProtocol.DASH -> "mp4"
                else -> MediaUrlClassifier.extensionOf(variant.url).ifBlank { "mp4" }
            }
            downloadManager.enqueue(
                DownloadRequestSpec(
                    url = variant.url,
                    fileName = buildVariantFileName(group.title, variant.qualityBadge, defaultExt),
                    mimeType = variant.mimeType,
                    thumbnailUrl = group.thumbnailUrl,
                    connections = conn,
                    headers = variant.referer?.let { mapOf("Referer" to it) }.orEmpty(),
                    cookies = variant.cookies,
                    userAgent = variant.userAgent,
                    protocol = protocol,
                    selectedQualityLabel = variant.qualityBadge,
                    selectedAudioUrl = group.audioTracks.firstOrNull()?.url
                )
            )
            showSnack(getString(R.string.dl_added_to_queue))
            binding.tabSections.getTabAt(Section.ALL.ordinal)?.select()
        }
    }

    private fun enqueueMultipleGroups(groups: List<VideoFormatGroup>) {
        if (groups.isEmpty()) return
        lifecycleScope.launch {
            val conn = downloadManager.preferences.getSettings().connectionsPerDownload
            var queued = 0
            groups.forEach { group ->
                val variant = group.primaryVariant ?: return@forEach
                if (!group.canDownload || variant.isDrmProtected) return@forEach
                val protocol = when (variant.kind) {
                    MediaKind.HLS_STREAM -> StreamProtocol.HLS
                    MediaKind.DASH_STREAM -> StreamProtocol.DASH
                    else -> StreamProtocol.HTTP
                }
                val ext = when (protocol) {
                    StreamProtocol.HLS, StreamProtocol.DASH -> "mp4"
                    else -> MediaUrlClassifier.extensionOf(variant.url).ifBlank { "mp4" }
                }
                downloadManager.enqueue(
                    DownloadRequestSpec(
                        url = variant.url,
                        fileName = buildVariantFileName(group.title, variant.qualityBadge, ext),
                        mimeType = variant.mimeType,
                        thumbnailUrl = group.thumbnailUrl,
                        connections = conn,
                        headers = variant.referer?.let { mapOf("Referer" to it) }.orEmpty(),
                        cookies = variant.cookies,
                        userAgent = variant.userAgent,
                        protocol = protocol,
                        selectedQualityLabel = variant.qualityBadge,
                        selectedAudioUrl = group.audioTracks.firstOrNull()?.url
                    )
                )
                queued++
            }
            if (queued > 0) {
                showSnack(getString(R.string.vd_queued_all_fmt, queued))
                binding.tabSections.getTabAt(Section.ALL.ordinal)?.select()
            }
        }
    }

    private fun buildVariantFileName(title: String, quality: String, ext: String): String {
        val cleanTitle = title.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_").trim().take(72).ifBlank { "video" }
        val base = if (cleanTitle.endsWith(".$ext", ignoreCase = true)) {
            cleanTitle.substringBeforeLast('.')
        } else {
            cleanTitle
        }
        val cleanQuality = quality.replace(Regex("[^a-zA-Z0-9_]"), "").take(16)
        return if (cleanQuality.isNotBlank() && !base.contains(cleanQuality, ignoreCase = true)) {
            "${base}_${cleanQuality}.$ext"
        } else {
            "$base.$ext"
        }
    }

    private fun copyUrl(url: String) {
        if (url.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("video_url", url))
        showSnack(getString(R.string.vd_url_copied))
    }

    private fun showTaskDetailsDialog(task: DownloadTask) {
        val message = buildString {
            appendLine("Status: ${task.status.label}")
            appendLine("Protocol: ${task.protocol.badge} (${if (task.supportsRanges) "Range supported" else "Single stream"})")
            appendLine("Size: ${DownloadFormatters.formatBytes(task.downloadedBytes)} / ${DownloadFormatters.formatBytes(task.totalBytes)}")
            if (task.avgSpeedBytesPerSec > 0L) {
                appendLine("Avg / Peak: ${DownloadFormatters.formatSpeed(task.avgSpeedBytesPerSec)} / ${DownloadFormatters.formatSpeed(task.peakSpeedBytesPerSec)}")
            }
            if (!task.actualSha256.isNullOrBlank()) {
                appendLine("SHA-256: ${task.actualSha256}")
            }
            if (!task.errorMessage.isNullOrBlank()) {
                appendLine("Error: ${task.errorMessage}")
            }
            append("URL: ${task.url}")
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(task.fileName)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
        if (task.status == DownloadStatus.COMPLETED) {
            builder.setNeutralButton(R.string.dl_action_verify_sha) { _, _ ->
                lifecycleScope.launch {
                    downloadManager.verifySha256(task.id).onSuccess { (hash, verified) ->
                        val note = when (verified) {
                            true -> "SHA-256 verified ✓"
                            false -> "SHA-256 mismatch!"
                            null -> "SHA-256: ${hash.take(16)}…"
                        }
                        showSnack(note)
                    }.onFailure { showSnack(it.message ?: "Verification failed") }
                }
            }
            builder.setNegativeButton(R.string.dl_action_export_public) { _, _ ->
                lifecycleScope.launch {
                    val uri = withContext(Dispatchers.IO) {
                        downloadManager.storageManager.exportToPublicDownloads(File(task.filePath), task.mimeType)
                    }
                    showSnack(
                        if (uri != null) getString(R.string.dl_exported_ok) else getString(R.string.dl_exported_fail)
                    )
                }
            }
        }
        builder.show()
    }

    private fun openTaskFile(task: DownloadTask) {
        val file = File(task.filePath)
        if (!file.exists()) {
            showSnack(getString(R.string.dl_file_missing))
            return
        }
        if (task.category == DownloadCategory.VIDEO || task.category == DownloadCategory.AUDIO) {
            val uri = runCatching { downloadManager.storageManager.contentUriForFile(file) }.getOrNull()
            if (uri != null) {
                startActivity(NativePlayerActivity.createIntent(this, uri.toString(), task.fileName))
                return
            }
        }
        val opened = runCatching {
            startActivity(downloadManager.storageManager.createOpenFileIntent(file, task.mimeType))
        }.isSuccess
        if (!opened) showSnack(getString(R.string.downloads_open_error))
    }

    private fun openContainingFolder(task: DownloadTask) {
        val dir = File(task.directoryPath)
        val opened = runCatching {
            startActivity(downloadManager.storageManager.createOpenFolderIntent(dir))
        }.isSuccess
        if (!opened) {
            showSnack(getString(R.string.dl_folder_path_fmt, dir.absolutePath))
        }
    }

    private fun confirmDeleteTask(task: DownloadTask) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.downloads_remove_confirm_title)
            .setMessage(getString(R.string.downloads_remove_confirm_msg, task.fileName))
            .setNegativeButton(R.string.action_cancel, null)
            .setNeutralButton(R.string.dl_delete_record_only) { _, _ ->
                downloadManager.delete(task.id, deleteFileOnDisk = false)
                showSnack(getString(R.string.downloads_removed))
            }
            .setPositiveButton(R.string.action_delete) { _, _ ->
                downloadManager.delete(task.id, deleteFileOnDisk = true)
                showSnack(getString(R.string.downloads_removed))
            }
            .show()
    }

    private fun parseHeadersText(raw: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) out[key] = value
            }
        }
        return out
    }

    private fun showSnack(msg: String) {
        Snackbar.make(binding.root, msg, Snackbar.LENGTH_SHORT).show()
    }

    private fun showCrawlPageDialog() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.plg_dialog_crawl_hint)
            setText(activePageUrl)
            setPadding(48, 32, 48, 24)
            isSingleLine = true
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.plg_dialog_crawl_title)
            .setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.plg_action_crawl) { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    showSnack(getString(R.string.player_url_invalid))
                    return@setPositiveButton
                }
                showSnack(getString(R.string.dl_detector_inspecting))
                lifecycleScope.launch {
                    val proxy = downloadManager.preferences.getSettings().proxyConfig
                    val count = downloadManager.videoDetector.crawlPageWithPlugins(url, proxyConfig = proxy)
                    if (count > 0) {
                        showSnack(getString(R.string.plg_crawl_done_fmt, count))
                        binding.tabSections.getTabAt(Section.DETECTOR.ordinal)?.select()
                    } else {
                        showSnack(getString(R.string.plg_crawl_none))
                    }
                }
            }
            .show()
    }

    private fun showUpdateRulePackUrlDialog() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.plg_dialog_update_hint)
            setText(downloadManager.pluginUpdater.statusFlow.value.updateFeedUrl)
            setPadding(48, 32, 48, 24)
            isSingleLine = true
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.plg_dialog_update_title)
            .setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.plg_action_update_url) { _, _ ->
                val feedUrl = input.text?.toString()?.trim().orEmpty()
                lifecycleScope.launch {
                    val proxy = downloadManager.preferences.getSettings().proxyConfig
                    val res = downloadManager.pluginUpdater.updateFromUrl(feedUrl, proxy)
                    res.onSuccess { pack ->
                        showSnack(getString(R.string.plg_pack_updated_fmt, pack.packVersion, pack.rules.size))
                    }.onFailure { err ->
                        showSnack(err.message ?: "Update failed")
                    }
                }
            }
            .show()
    }

    private fun showImportRulePackJsonDialog() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.plg_dialog_import_hint)
            setPadding(48, 32, 48, 24)
            minLines = 4
            maxLines = 10
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.plg_dialog_import_title)
            .setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.plg_action_import_json) { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val res = downloadManager.pluginUpdater.importRulePackJson(raw)
                res.onSuccess { pack ->
                    showSnack(getString(R.string.plg_pack_updated_fmt, pack.packVersion, pack.rules.size))
                }.onFailure { err ->
                    showSnack(err.message ?: "Invalid JSON")
                }
            }
            .show()
    }

    companion object {
        const val EXTRA_OPEN_DETECTOR = "extra_open_detector"
        const val EXTRA_PREFILL_URL = "extra_prefill_url"

        fun createIntent(
            context: Context,
            openDetector: Boolean = false,
            prefillUrl: String? = null
        ): Intent = Intent(context, DownloadsActivity::class.java).apply {
            putExtra(EXTRA_OPEN_DETECTOR, openDetector)
            if (!prefillUrl.isNullOrBlank()) putExtra(EXTRA_PREFILL_URL, prefillUrl)
        }
    }
}
