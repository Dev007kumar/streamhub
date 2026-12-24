package com.example

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.webkit.WebChromeClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import com.example.data.model.Site
import com.example.data.model.SiteSettings
import com.example.databinding.ActivityMainBinding
import com.example.databinding.DialogRenameSiteBinding
import com.example.databinding.DialogSiteSettingsBinding
import com.example.databinding.LayoutNavRailItemBinding
import com.example.databinding.LayoutSiteTabItemBinding
import com.example.player.NativePlayerActivity
import com.example.ui.settings.SiteManagerFragment
import com.example.util.FaviconDecoder
import com.example.util.UrlUtils
import com.example.webview.DownloadHelper
import com.example.webview.SiteWebViewManager
import com.example.webview.SiteWebViewTab
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var navController: NavController
    private lateinit var webViewManager: SiteWebViewManager

    private val siteRepository by lazy { (application as SiteHubApp).siteRepository }

    private var savedSites: List<Site> = emptyList()
    private var selectedSiteId: Long? = null
    private var isManagerVisible: Boolean = false
    private var hasOpenedInitialDefault: Boolean = false
    private var isUpdatingBottomNavProgrammatically: Boolean = false
    private var isKeyboardVisible: Boolean = false

    private var customFullscreenView: View? = null
    private var customFullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private val webPipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_WEB_PIP_PLAY_PAUSE) {
                webViewManager.activeTab()?.toggleVideoPlaybackFromPip()
                updateWebPipParams()
            }
        }
    }

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Permissions are optional for SAF picker and gracefully respected */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        val useDynamic = runCatching {
            runBlocking { (application as SiteHubApp).preferences.getDynamicColorsBlocking() }
        }.getOrDefault(false)
        if (useDynamic) {
            DynamicColors.applyToActivityIfAvailable(this)
        }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        syncSystemBarAppearance(resources.configuration)
        registerWebPipReceiver()
        applyWindowInsets()
        setupNavigation()
        setupWebViewManager()
        setupBackNavigation()
        setupBottomBarActions()
        observeSites()
        showBriefBrandedSplash(skipDelay = savedInstanceState != null)
        requestMediaPermissionsIfNeeded()
        observeNetworkState()

        if (savedInstanceState == null) {
            handleIncomingShareIntent(intent)
        } else {
            isManagerVisible = savedInstanceState.getBoolean(STATE_MANAGER_VISIBLE, false)
            if (savedInstanceState.containsKey(STATE_SELECTED_SITE_ID)) {
                selectedSiteId = savedInstanceState.getLong(STATE_SELECTED_SITE_ID)
                hasOpenedInitialDefault = true
            }
            if (isManagerVisible) {
                binding.emptySitesState.isVisible = false
                binding.webViewHost.isVisible = false
                binding.webProgressBar.isVisible = false
                binding.navHostFragment.isVisible = true
                updateManageButtonHighlight(true)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_MANAGER_VISIBLE, isManagerVisible)
        selectedSiteId?.let { outState.putLong(STATE_SELECTED_SITE_ID, it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun observeNetworkState() {
        val app = application as SiteHubApp
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                launch {
                    app.networkMonitor.reconnectedEvents.collect {
                        val autoRetry = app.preferences.getAutoRetryOnReconnectBlocking()
                        if (autoRetry) {
                            val retried = webViewManager.retryOfflineTabs()
                            if (retried > 0) {
                                Snackbar.make(
                                    binding.root,
                                    getString(R.string.network_reconnected_retrying),
                                    Snackbar.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
                launch {
                    app.networkMonitor.status.collect { status ->
                        val saverEnabled = app.preferences.getDataSaverOnMeteredBlocking()
                        webViewManager.applyDataSaverMode(saverEnabled && status.isMetered)
                    }
                }
                launch {
                    app.downloadManager.videoDetector.collectionsFlow.collect {
                        updateDetectorControls()
                    }
                }
                launch {
                    app.downloadManager.videoDetector.detectionState.collect {
                        updateDetectorControls()
                    }
                }
                launch {
                    app.adBlockEngine.statsFlow.collect {
                        updateShieldControls()
                    }
                }
                launch {
                    app.adBlockEngine.configRevisionFlow.collect {
                        updateShieldControls()
                    }
                }
                launch {
                    app.dnsFailSafeEvents.collect { reason ->
                        Snackbar.make(
                            binding.root,
                            getString(R.string.dns_failsafe_banner_fmt, reason),
                            Snackbar.LENGTH_LONG
                        ).setAction(R.string.dns_disable_action) {
                            lifecycleScope.launch {
                                app.preferences.setDohProviderId(com.example.data.network.DohProvider.SYSTEM.id)
                                app.cloudflareDohResolver.selectProvider(com.example.data.network.DohProvider.SYSTEM)
                                app.cloudflareDohProxy.applyToWebView(false)
                            }
                        }.show()
                    }
                }
            }
        }
        binding.btnDetectedMediaPill?.setOnClickListener {
            startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(this, openDetector = true))
        }
        binding.btnDetectedMediaPill?.setOnLongClickListener { anchor ->
            showDetectorQuickMenu(anchor)
            true
        }
        val openDetectorClick = View.OnClickListener {
            startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(this, openDetector = true))
        }
        val openDetectorLongClick = View.OnLongClickListener { anchor ->
            showDetectorQuickMenu(anchor)
            true
        }
        binding.btnOpenDetectorBar?.setOnClickListener(openDetectorClick)
        binding.btnOpenDetectorBar?.setOnLongClickListener(openDetectorLongClick)
        binding.btnRailOpenDetector?.setOnClickListener(openDetectorClick)
        binding.btnRailOpenDetector?.setOnLongClickListener(openDetectorLongClick)

        val openShieldClick = View.OnClickListener {
            val activeUrl = webViewManager.activeTab()?.webView?.url
                ?: savedSites.firstOrNull { it.id == selectedSiteId }?.url
                .orEmpty()
            openBrowserShield(activeUrl)
        }
        binding.btnShieldBar?.setOnClickListener(openShieldClick)
        binding.btnRailShield?.setOnClickListener(openShieldClick)
        updateShieldControls()
    }

    private fun openBrowserShield(siteUrl: String) {
        if (supportFragmentManager.findFragmentByTag(com.example.ui.shield.BrowserShieldBottomSheet.TAG) != null) return
        com.example.ui.shield.BrowserShieldBottomSheet.newInstance(siteUrl) {
            webViewManager.activeTab()?.reload()
            updateShieldControls()
        }.show(supportFragmentManager, com.example.ui.shield.BrowserShieldBottomSheet.TAG)
    }

    private fun updateShieldControls() {
        val app = application as SiteHubApp
        val engine = app.adBlockEngine
        val activeSiteUrl = webViewManager.activeTab()?.webView?.url
            ?: savedSites.firstOrNull { it.id == selectedSiteId }?.url
        val cfg = engine.getSiteConfig(activeSiteUrl)
        val globalOn = engine.allowlistManager.globalEnabled
        val tintRes = when {
            !globalOn -> R.color.text_muted
            cfg.allowlisted -> R.color.text_muted
            cfg.isTemporarilyDisabled() -> R.color.badge_default_amber
            else -> R.color.brand_cyan
        }
        val tint = ContextCompat.getColor(this, tintRes)
        val total = engine.statistics.forSite(activeSiteUrl).totalBlocked
        val labelText = if (total > 0L) {
            "${getString(R.string.nav_shield_short)} ($total)"
        } else {
            getString(R.string.nav_shield_short)
        }
        binding.ivShieldBarIcon?.setColorFilter(tint)
        binding.tvShieldBarLabel?.setTextColor(tint)
        binding.tvShieldBarLabel?.text = labelText
        binding.ivRailShieldIcon?.setColorFilter(tint)
        binding.tvRailShieldLabel?.setTextColor(tint)
        binding.tvRailShieldLabel?.text = labelText
    }

    private fun updateDetectorControls() {
        val app = application as SiteHubApp
        val activeState = app.downloadManager.videoDetector.detectionState.value
        val count = app.downloadManager.videoDetector.collectionsFlow.value.size
        val showPill = (count > 0 || activeState == com.example.downloader.detector.DetectionState.PAUSED) &&
            activeState != com.example.downloader.detector.DetectionState.DISABLED &&
            !isManagerVisible && customFullscreenView == null
        binding.btnDetectedMediaPill?.isVisible = showPill
        if (showPill) {
            binding.btnDetectedMediaPill?.text = when {
                activeState == com.example.downloader.detector.DetectionState.PAUSED ->
                    getString(R.string.vd_pill_paused)
                count == 1 -> getString(R.string.vd_pill_one)
                else -> getString(R.string.vd_pill_count_fmt, count)
            }
        }

        val tintColor = ContextCompat.getColor(
            this,
            when {
                activeState == com.example.downloader.detector.DetectionState.PAUSED -> R.color.badge_default_amber
                activeState == com.example.downloader.detector.DetectionState.DISABLED -> R.color.text_muted
                count > 0 -> R.color.brand_cyan
                else -> R.color.text_secondary
            }
        )
        val labelText = when {
            count > 0 -> "${getString(R.string.nav_detector_short)} ($count)"
            else -> getString(R.string.nav_detector_short)
        }
        binding.ivDetectorBarIcon?.setColorFilter(tintColor)
        binding.tvDetectorBarLabel?.setTextColor(tintColor)
        binding.tvDetectorBarLabel?.text = labelText
        binding.ivRailDetectorIcon?.setColorFilter(tintColor)
        binding.tvRailDetectorLabel?.setTextColor(tintColor)
        binding.tvRailDetectorLabel?.text = labelText
    }

    private fun showDetectorQuickMenu(anchor: View) {
        val app = application as SiteHubApp
        val detector = app.downloadManager.videoDetector
        val state = detector.detectionState.value
        val isPaused = state == com.example.downloader.detector.DetectionState.PAUSED
        val isDisabled = state == com.example.downloader.detector.DetectionState.DISABLED
        android.widget.PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.vd_menu_open_panel)
            menu.add(0, 6, 1, R.string.vd_menu_open_downloads)
            menu.add(
                0,
                2,
                2,
                when {
                    isDisabled -> R.string.vd_action_enable
                    isPaused -> R.string.vd_action_resume
                    else -> R.string.vd_action_pause
                }
            )
            menu.add(0, 3, 3, R.string.vd_action_download_all)
            menu.add(0, 4, 4, R.string.vd_action_clear)
            if (!isDisabled) {
                menu.add(0, 5, 5, R.string.vd_action_disable)
            }
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(this@MainActivity, openDetector = true))
                    6 -> startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(this@MainActivity, openDetector = false))
                    2 -> if (isPaused || isDisabled) detector.resumeMonitoring() else detector.pauseMonitoring()
                    3 -> lifecycleScope.launch {
                        val conn = app.downloadManager.preferences.getSettings().connectionsPerDownload
                        val supported = detector.collectionsFlow.value.filter { it.canDownload }
                        supported.forEach { g ->
                            val v = g.primaryVariant ?: return@forEach
                            app.downloadManager.enqueue(
                                com.example.downloader.model.DownloadRequestSpec(
                                    url = v.url,
                                    fileName = com.example.downloader.network.HttpDownloadEngine.resolveFileName(v.url, null, v.mimeType),
                                    mimeType = v.mimeType,
                                    thumbnailUrl = g.thumbnailUrl,
                                    connections = conn,
                                    headers = v.referer?.let { mapOf("Referer" to it) }.orEmpty(),
                                    cookies = v.cookies,
                                    userAgent = v.userAgent,
                                    protocol = when (v.kind) {
                                        com.example.downloader.model.MediaKind.HLS_STREAM -> com.example.downloader.model.StreamProtocol.HLS
                                        com.example.downloader.model.MediaKind.DASH_STREAM -> com.example.downloader.model.StreamProtocol.DASH
                                        else -> com.example.downloader.model.StreamProtocol.HTTP
                                    },
                                    selectedQualityLabel = v.qualityBadge
                                )
                            )
                        }
                        Snackbar.make(binding.root, getString(R.string.vd_queued_all_fmt, supported.size), Snackbar.LENGTH_SHORT).show()
                    }
                    4 -> detector.clearAll()
                    5 -> detector.setEnabled(false)
                }
                true
            }
        }.show()
    }

    private fun shouldUseNavRail(config: Configuration = resources.configuration): Boolean {
        return config.screenWidthDp >= 600 || config.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun syncSystemBarAppearance(config: Configuration) {
        val isLightMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_NO
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = isLightMode
            isAppearanceLightNavigationBars = isLightMode
        }
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainContent) { view, insets ->
            val barsAndCutout = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            isKeyboardVisible = ime.bottom > 0
            val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode
            val useRail = shouldUseNavRail()

            view.updatePadding(
                left = if (inPip) 0 else barsAndCutout.left,
                top = if (inPip) 0 else barsAndCutout.top,
                right = if (inPip) 0 else barsAndCutout.right,
                bottom = if (isKeyboardVisible) ime.bottom else 0
            )
            binding.bottomBarContainer.updatePadding(
                bottom = if (!useRail && !isKeyboardVisible && !inPip) barsAndCutout.bottom else 0
            )
            binding.navRailContainer.updatePadding(
                bottom = if (useRail && !isKeyboardVisible && !inPip) barsAndCutout.bottom else 0
            )
            binding.contentArea.updatePadding(
                bottom = if (useRail && !isKeyboardVisible && !inPip) barsAndCutout.bottom else 0
            )
            applyNavChromeVisibility()
            insets
        }
    }

    private fun applyNavChromeVisibility(config: Configuration = resources.configuration) {
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode
        val showChrome = !isKeyboardVisible && customFullscreenView == null && !inPip
        val useRail = shouldUseNavRail(config)

        binding.navRailContainer.isVisible = showChrome && useRail
        binding.navRailDivider.isVisible = showChrome && useRail
        binding.bottomBarContainer.isVisible = showChrome && !useRail
        binding.navDivider.isVisible = showChrome && !useRail
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncSystemBarAppearance(newConfig)
        updateResponsiveNavigation(savedSites, newConfig)
        ViewCompat.requestApplyInsets(binding.mainContent)
        updateWebPipParams()
    }

    private fun setupNavigation() {
        val navHostFragment = supportFragmentManager
            .findFragmentById(R.id.navHostFragment) as NavHostFragment
        navController = navHostFragment.navController
        binding.bottomNavigation.itemIconTintList = null
    }

    private fun setupWebViewManager() {
        webViewManager = SiteWebViewManager(
            context = this,
            hostContainer = binding.webViewHost,
            callbacks = object : SiteWebViewTab.Callbacks {
                override fun onProgressChanged(siteId: Long, progress: Int) {
                    if (isManagerVisible || siteId != selectedSiteId) return
                    updateProgressBar(progress)
                }

                override fun onOpenExternalUrl(url: String) {
                    openInExternalBrowser(url)
                }

                override fun onConfirmExternalUrl(url: String, host: String) {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.webview_external_redirect_blocked, host),
                        Snackbar.LENGTH_LONG
                    ).setAction(R.string.webview_open_external_action) {
                        val isHttp = url.startsWith("http://", ignoreCase = true) ||
                            url.startsWith("https://", ignoreCase = true)
                        if (!isHttp || !webViewManager.loadUrlInActive(url)) {
                            openInExternalBrowser(url)
                        }
                    }.show()
                }

                override fun onDownloadRequested(
                    url: String,
                    userAgent: String?,
                    contentDisposition: String?,
                    mimeType: String?
                ) {
                    handleDownload(url, userAgent, contentDisposition, mimeType)
                }

                override fun onShowCustomFullscreenView(
                    view: View,
                    callback: WebChromeClient.CustomViewCallback
                ) {
                    enterFullscreenVideo(view, callback)
                }

                override fun onHideCustomFullscreenView() {
                    exitFullscreenVideo()
                }

                override fun onOpenInNativePlayer(
                    mediaUrl: String,
                    title: String,
                    artworkUrl: String?
                ) {
                    startActivity(
                        NativePlayerActivity.createIntent(
                            context = this@MainActivity,
                            mediaUrl = mediaUrl,
                            title = title,
                            artworkUrl = artworkUrl
                        )
                    )
                }

                override fun onVideoPlayingStateChanged(siteId: Long, isPlaying: Boolean) {
                    if (siteId == selectedSiteId) {
                        updateWebPipParams()
                    }
                }

                override fun onSiteIconReceived(siteId: Long, icon: android.graphics.Bitmap) {
                    val copy = runCatching {
                        icon.copy(icon.config ?: android.graphics.Bitmap.Config.ARGB_8888, false)
                    }.getOrNull() ?: return
                    lifecycleScope.launch {
                        val bytes = withContext(Dispatchers.IO) {
                            runCatching {
                                java.io.ByteArrayOutputStream().use { out ->
                                    copy.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, out)
                                    out.toByteArray()
                                }
                            }.getOrNull()
                        }
                        copy.recycle()
                        if (bytes != null && bytes.isNotEmpty()) {
                            siteRepository.saveFaviconIfMissingOrBroken(siteId, bytes)
                        }
                    }
                }
            }
        )
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customFullscreenView != null -> exitFullscreenVideo()
                    isManagerVisible && savedSites.isNotEmpty() -> showWebViewMode()
                    !isManagerVisible && webViewManager.goBackInActive() -> Unit
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    private fun setupBottomBarActions() {
        binding.btnOpenSiteManager.setOnClickListener { showSiteManager() }
        binding.btnRailOpenSiteManager.setOnClickListener { showSiteManager() }
        binding.btnEmptyManageSites.setOnClickListener { showSiteManager() }

        binding.bottomNavigation.setOnItemSelectedListener { item ->
            if (isUpdatingBottomNavProgrammatically) return@setOnItemSelectedListener true
            val siteId = item.itemId.toLong()
            val targetSite = savedSites.firstOrNull { it.id == siteId }
            if (targetSite != null) {
                selectSiteTab(targetSite)
                true
            } else {
                false
            }
        }
    }

    private fun observeSites() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                siteRepository.sitesFlow.collect { sites ->
                    val previousIds = savedSites.map { it.id }
                    savedSites = sites
                    webViewManager.syncSites(sites)

                    if (sites.isEmpty()) {
                        selectedSiteId = null
                        hasOpenedInitialDefault = false
                        renderDynamicBottomBar(emptyList())
                        if (!isManagerVisible) {
                            binding.webViewHost.isVisible = false
                            binding.emptySitesState.isVisible = true
                            binding.webProgressBar.isVisible = false
                        }
                        return@collect
                    }

                    val desiredSite = when {
                        !hasOpenedInitialDefault -> {
                            hasOpenedInitialDefault = true
                            sites.firstOrNull { it.isDefault } ?: sites.first()
                        }
                        selectedSiteId != null && sites.any { it.id == selectedSiteId } -> {
                            sites.first { it.id == selectedSiteId }
                        }
                        else -> sites.firstOrNull { it.isDefault } ?: sites.first()
                    }

                    val siteChanged = selectedSiteId != desiredSite.id
                    selectedSiteId = desiredSite.id
                    renderDynamicBottomBar(sites)

                    if (!isManagerVisible) {
                        binding.emptySitesState.isVisible = false
                        binding.webViewHost.isVisible = true
                        if (siteChanged || webViewManager.activeTab() == null) {
                            val tab = webViewManager.showSite(desiredSite)
                            updateProgressBar(tab.progress)
                        } else {
                            webViewManager.revealActive()
                        }
                    } else if (previousIds.isEmpty() && sites.isNotEmpty()) {
                        updateManageButtonHighlight(true)
                    }
                }
            }
        }
    }

    private fun renderDynamicBottomBar(sites: List<Site>) {
        updateResponsiveNavigation(sites, resources.configuration)
    }

    private fun updateResponsiveNavigation(sites: List<Site>, config: Configuration = resources.configuration) {
        val useRail = shouldUseNavRail(config)
        applyNavChromeVisibility(config)

        if (useRail) {
            renderNavRail(sites)
        } else {
            val useScrollableBar = sites.size > MAX_BOTTOM_NAV_SITES
            binding.bottomNavigation.isVisible = !useScrollableBar && sites.isNotEmpty()
            binding.scrollableTabBar.isVisible = useScrollableBar

            if (!useScrollableBar) {
                renderStandardBottomNav(sites)
            } else {
                renderScrollableTabBar(sites)
            }
        }
        updateManageButtonHighlight(isManagerVisible)
    }

    private fun renderNavRail(sites: List<Site>) {
        val container = binding.navRailItems
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val activeCyan = ContextCompat.getColor(this, R.color.brand_cyan)
        val mutedText = ContextCompat.getColor(this, R.color.text_muted)

        sites.forEach { site ->
            val itemBinding = LayoutNavRailItemBinding.inflate(inflater, container, false)
            val isSelected = !isManagerVisible && site.id == selectedSiteId

            itemBinding.tvRailLabel.text = site.name
            itemBinding.tvRailLabel.setTextColor(if (isSelected) activeCyan else mutedText)
            itemBinding.railIndicatorContainer.setBackgroundResource(
                if (isSelected) R.drawable.bg_active_tab_pill else 0
            )
            FaviconDecoder.bindFaviconOrInitial(
                imageView = itemBinding.ivRailIcon,
                fallbackBadge = itemBinding.tvRailInitial,
                bytes = site.faviconBytes,
                siteName = site.name,
                url = site.url,
                faviconUrl = site.faviconUrl,
                onFaviconResolved = { resolvedUrl, resolvedBytes ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        siteRepository.saveFaviconIfMissingOrBroken(site.id, resolvedBytes, resolvedUrl)
                    }
                }
            )

            itemBinding.railItemRoot.setOnClickListener { selectSiteTab(site) }
            itemBinding.railItemRoot.setOnLongClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showTabContextDialog(site)
                true
            }
            container.addView(itemBinding.root)
        }
    }

    private fun renderStandardBottomNav(sites: List<Site>) {
        val menu = binding.bottomNavigation.menu
        isUpdatingBottomNavProgrammatically = true
        menu.clear()

        sites.forEachIndexed { index, site ->
            val itemId = site.id.toInt()
            val menuItem = menu.add(Menu.NONE, itemId, index, site.name)
            menuItem.icon = FaviconDecoder.createNavIconDrawable(
                context = this,
                bytes = site.faviconBytes,
                siteName = site.name,
                url = site.url,
                sizeDp = 22,
                faviconUrl = site.faviconUrl
            )
        }

        if (!isManagerVisible && selectedSiteId != null && sites.any { it.id == selectedSiteId }) {
            binding.bottomNavigation.selectedItemId = selectedSiteId!!.toInt()
        }
        isUpdatingBottomNavProgrammatically = false

        binding.bottomNavigation.post {
            sites.forEach { site ->
                binding.bottomNavigation.findViewById<View>(site.id.toInt())?.setOnLongClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    showTabContextDialog(site)
                    true
                }
            }
        }
    }

    private fun renderScrollableTabBar(sites: List<Site>) {
        val container = binding.scrollableTabItems
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val activeCyan = ContextCompat.getColor(this, R.color.brand_cyan)
        val mutedText = ContextCompat.getColor(this, R.color.text_muted)

        var selectedTabView: View? = null

        sites.forEach { site ->
            val tabBinding = LayoutSiteTabItemBinding.inflate(inflater, container, false)
            val isSelected = !isManagerVisible && site.id == selectedSiteId

            tabBinding.tvTabLabel.text = site.name
            tabBinding.tvTabLabel.setTextColor(if (isSelected) activeCyan else mutedText)
            tabBinding.tabIndicatorContainer.setBackgroundResource(
                if (isSelected) R.drawable.bg_active_tab_pill else 0
            )
            FaviconDecoder.bindFaviconOrInitial(
                imageView = tabBinding.ivTabIcon,
                fallbackBadge = tabBinding.tvTabInitial,
                bytes = site.faviconBytes,
                siteName = site.name,
                url = site.url,
                faviconUrl = site.faviconUrl,
                onFaviconResolved = { resolvedUrl, resolvedBytes ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        siteRepository.saveFaviconIfMissingOrBroken(site.id, resolvedBytes, resolvedUrl)
                    }
                }
            )

            tabBinding.tabRoot.setOnClickListener { selectSiteTab(site) }
            tabBinding.tabRoot.setOnLongClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showTabContextDialog(site)
                true
            }

            if (isSelected) selectedTabView = tabBinding.tabRoot
            container.addView(tabBinding.root)
        }

        selectedTabView?.let { target ->
            binding.scrollableTabBar.post {
                val scrollX = target.left - (binding.scrollableTabBar.width - target.width) / 2
                binding.scrollableTabBar.smoothScrollTo(scrollX.coerceAtLeast(0), 0)
            }
        }
    }

    private fun selectSiteTab(site: Site) {
        selectedSiteId = site.id
        isManagerVisible = false
        binding.navHostFragment.isVisible = false
        binding.emptySitesState.isVisible = false
        binding.webViewHost.isVisible = true
        updateDetectorControls()
        updateShieldControls()

        val tab = webViewManager.showSite(site)
        updateProgressBar(tab.progress)
        renderDynamicBottomBar(savedSites)
    }

    private fun showSiteManager(pendingSharedUrl: String? = null) {
        isManagerVisible = true
        webViewManager.hideAll()
        binding.emptySitesState.isVisible = false
        binding.webProgressBar.isVisible = false
        binding.btnDetectedMediaPill?.isVisible = false
        binding.navHostFragment.isVisible = true

        val args = pendingSharedUrl?.let {
            bundleOf(SiteManagerFragment.ARG_PENDING_SHARED_URL to it)
        }
        if (navController.currentDestination?.id != R.id.siteManagerFragment || args != null) {
            navController.navigate(R.id.siteManagerFragment, args)
        }
        updateResponsiveNavigation(savedSites)
    }

    private fun showWebViewMode() {
        val active = savedSites.firstOrNull { it.id == selectedSiteId }
            ?: savedSites.firstOrNull { it.isDefault }
            ?: savedSites.firstOrNull()
        if (active == null) {
            isManagerVisible = false
            binding.navHostFragment.isVisible = false
            binding.webViewHost.isVisible = false
            binding.emptySitesState.isVisible = true
            updateManageButtonHighlight(false)
            return
        }
        selectSiteTab(active)
    }

    private fun updateManageButtonHighlight(selected: Boolean) {
        val activeCyan = ContextCompat.getColor(this, R.color.brand_cyan)
        val mutedText = ContextCompat.getColor(this, R.color.text_muted)
        val indicatorBg = if (selected) R.drawable.bg_active_tab_pill else 0
        val tintColor = if (selected) activeCyan else mutedText

        binding.manageIndicatorContainer.setBackgroundResource(indicatorBg)
        binding.ivManageIcon.setColorFilter(tintColor)
        binding.tvManageLabel.setTextColor(tintColor)

        binding.railManageIndicatorContainer.setBackgroundResource(indicatorBg)
        binding.ivRailManageIcon.setColorFilter(tintColor)
        binding.tvRailManageLabel.setTextColor(tintColor)
    }

    private fun updateProgressBar(progress: Int) {
        if (progress in 1..99 && !isManagerVisible) {
            binding.webProgressBar.isVisible = true
            binding.webProgressBar.setProgressCompat(progress, true)
        } else {
            binding.webProgressBar.isVisible = false
        }
    }

    private fun showTabContextDialog(site: Site) {
        val options = buildList {
            add(getString(R.string.tab_action_shield))
            add(getString(R.string.tab_action_detector))
            add(getString(R.string.tab_action_downloads))
            add(getString(R.string.tab_action_reload))
            add(getString(R.string.tab_action_edit))
            add(getString(R.string.settings_sheet_title))
            if (!site.isDefault) add(getString(R.string.tab_action_set_default))
            add(getString(R.string.tab_action_delete))
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(site.name)
            .setItems(options) { _, which ->
                when (options[which]) {
                    getString(R.string.tab_action_shield) -> {
                        openBrowserShield(site.url)
                    }
                    getString(R.string.tab_action_detector) -> {
                        startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(this, openDetector = true))
                    }
                    getString(R.string.tab_action_downloads) -> {
                        startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(this, openDetector = false))
                    }
                    getString(R.string.tab_action_reload) -> {
                        if (isManagerVisible || selectedSiteId != site.id) selectSiteTab(site)
                        webViewManager.reloadSite(site)
                    }
                    getString(R.string.tab_action_edit) -> showRenameDialog(site)
                    getString(R.string.settings_sheet_title) -> showSiteSettingsDialog(site)
                    getString(R.string.tab_action_set_default) -> {
                        lifecycleScope.launch {
                            siteRepository.setDefaultSite(site.id)
                            Snackbar.make(
                                binding.root,
                                getString(R.string.dialog_default_updated, site.name),
                                Snackbar.LENGTH_SHORT
                            ).show()
                        }
                    }
                    getString(R.string.tab_action_delete) -> confirmDeleteSite(site)
                }
            }
            .show()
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

        val dialog = MaterialAlertDialogBuilder(this)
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
                lifecycleScope.launch {
                    siteRepository.updateSiteDetails(site.id, newName, newUrl, newCategory)
                        .onSuccess { updated ->
                            Snackbar.make(binding.root, getString(R.string.dialog_edit_saved, updated.name), Snackbar.LENGTH_SHORT).show()
                            dialog.dismiss()
                        }
                        .onFailure { error ->
                            saveButton.isEnabled = true
                            dialogBinding.tilEditUrl.error = error.message
                        }
                }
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

        MaterialAlertDialogBuilder(this)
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
                lifecycleScope.launch {
                    siteRepository.updateSiteSettings(site.id, updated)
                    val modeMsg = if (updated.desktopMode != site.settings.desktopMode) {
                        getString(
                            if (updated.desktopMode) R.string.tab_desktop_reloaded else R.string.tab_mobile_reloaded,
                            site.name
                        )
                    } else {
                        getString(R.string.settings_saved, site.name)
                    }
                    Snackbar.make(binding.root, modeMsg, Snackbar.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun confirmDeleteSite(site: Site) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_delete_title)
            .setMessage(getString(R.string.dialog_delete_message, site.name, site.url))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.dialog_delete_confirm) { _, _ ->
                lifecycleScope.launch {
                    siteRepository.deleteSite(site.id)
                    Snackbar.make(
                        binding.root,
                        getString(R.string.dialog_site_deleted, site.name),
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }
            .show()
    }

    private fun enterFullscreenVideo(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customFullscreenView != null) {
            callback.onCustomViewHidden()
            return
        }
        customFullscreenView = view
        customFullscreenCallback = callback
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        binding.fullscreenVideoContainer.apply {
            removeAllViews()
            addView(view)
            isVisible = true
        }
        applyNavChromeVisibility()
        binding.webProgressBar.isVisible = false

        WindowCompat.getInsetsController(window, binding.root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun exitFullscreenVideo() {
        val view = customFullscreenView ?: return
        binding.fullscreenVideoContainer.apply {
            removeView(view)
            isVisible = false
        }
        customFullscreenView = null
        customFullscreenCallback?.onCustomViewHidden()
        customFullscreenCallback = null
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

        applyNavChromeVisibility()
        ViewCompat.requestApplyInsets(binding.mainContent)
        WindowCompat.getInsetsController(window, binding.root)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !isManagerVisible &&
            webViewManager.activeTab()?.isMediaActiveForPip() == true
        ) {
            buildWebPipParams()?.let { enterPictureInPictureMode(it) }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        applyNavChromeVisibility(newConfig)
        ViewCompat.requestApplyInsets(binding.mainContent)
        binding.webProgressBar.isVisible = false
    }

    private fun updateWebPipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) {
            buildWebPipParams()?.let { setPictureInPictureParams(it) }
        }
    }

    private fun computeClampedPipRatio(): Rational {
        val reference = customFullscreenView?.takeIf { it.width > 0 && it.height > 0 }
            ?: binding.contentArea.takeIf { it.width > 0 && it.height > 0 }
        val rawRatio = if (reference != null) {
            reference.width.toFloat() / reference.height.toFloat()
        } else {
            16f / 9f
        }
        val clamped = rawRatio.coerceIn(0.418410f, 2.39f)
        return Rational((clamped * 1000f).roundToInt(), 1000)
    }

    private fun buildWebPipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val isPlaying = webViewManager.activeTab()?.isVideoPlaying == true
        val icon = Icon.createWithResource(this, if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val title = getString(if (isPlaying) R.string.player_pip_pause else R.string.player_pip_play)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            202,
            Intent(ACTION_WEB_PIP_PLAY_PAUSE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return PictureInPictureParams.Builder()
            .setAspectRatio(computeClampedPipRatio())
            .setActions(listOf(RemoteAction(icon, title, title, pendingIntent)))
            .build()
    }

    private fun registerWebPipReceiver() {
        val filter = IntentFilter(ACTION_WEB_PIP_PLAY_PAUSE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(webPipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(webPipReceiver, filter)
        }
    }

    private fun openInExternalBrowser(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Snackbar.make(binding.root, getString(R.string.webview_external_link_error), Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun handleDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        val app = application as SiteHubApp
        lifecycleScope.launch {
            val settings = app.downloadManager.preferences.getSettings()
            if (settings.browserInterceptionEnabled && (url.startsWith("http://") || url.startsWith("https://"))) {
                val fileName = com.example.downloader.network.HttpDownloadEngine.resolveFileName(
                    url, contentDisposition, mimeType
                )
                val cookies = runCatching { android.webkit.CookieManager.getInstance().getCookie(url) }.getOrNull()
                app.downloadManager.enqueue(
                    com.example.downloader.model.DownloadRequestSpec(
                        url = url,
                        fileName = fileName,
                        mimeType = mimeType,
                        connections = settings.connectionsPerDownload,
                        cookies = cookies,
                        userAgent = userAgent
                    )
                )
                Snackbar.make(
                    binding.root,
                    getString(R.string.webview_download_started, fileName),
                    Snackbar.LENGTH_LONG
                ).setAction(R.string.downloads_title) {
                    startActivity(com.example.ui.downloads.DownloadsActivity.createIntent(this@MainActivity))
                }.show()
                return@launch
            }
            when (val result = DownloadHelper.enqueueDownload(this@MainActivity, url, userAgent, contentDisposition, mimeType)) {
                is DownloadHelper.DownloadResult.Started -> {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.webview_download_started, result.fileName),
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
                is DownloadHelper.DownloadResult.Failed -> {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.webview_download_failed, result.reason),
                        Snackbar.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun requestMediaPermissionsIfNeeded() {
        val toRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(
                Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VIDEO
            ).forEach { perm ->
                if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                    toRequest.add(perm)
                }
            }
        } else {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                toRequest.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (toRequest.isNotEmpty()) {
            runtimePermissionsLauncher.launch(toRequest.toTypedArray())
        }
    }

    private fun showBriefBrandedSplash(skipDelay: Boolean) {
        if (skipDelay) {
            binding.splashBrandOverlay.visibility = View.GONE
            return
        }
        binding.splashBrandOverlay.visibility = View.VISIBLE
        binding.splashBrandOverlay.alpha = 1f
        binding.splashBrandOverlay.postDelayed({
            binding.splashBrandOverlay.animate()
                .alpha(0f)
                .setDuration(260L)
                .withEndAction { binding.splashBrandOverlay.visibility = View.GONE }
                .start()
        }, 650L)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        if (intent.type?.startsWith("text/") != true) return

        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
        val extractedUrl = UrlUtils.extractFirstUrl(sharedText)
        intent.action = null

        if (extractedUrl == null) {
            Snackbar.make(binding.root, getString(R.string.shared_link_invalid), Snackbar.LENGTH_LONG).show()
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.shared_link_title)
            .setMessage("${getString(R.string.shared_link_message)}\n\n$extractedUrl")
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.shared_link_add) { _, _ ->
                showSiteManager(pendingSharedUrl = extractedUrl)
            }
            .show()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(webPipReceiver) }
        if (::webViewManager.isInitialized) {
            webViewManager.destroyAll()
        }
        super.onDestroy()
    }

    companion object {
        private const val MAX_BOTTOM_NAV_SITES = 5
        private const val ACTION_WEB_PIP_PLAY_PAUSE = "com.example.sitehub.action.WEB_PIP_TOGGLE"
        private const val STATE_MANAGER_VISIBLE = "state_manager_visible"
        private const val STATE_SELECTED_SITE_ID = "state_selected_site_id"
    }
}
