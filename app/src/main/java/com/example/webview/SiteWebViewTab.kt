package com.example.webview

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Message
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.example.R
import com.example.data.model.Site
import com.example.databinding.LayoutWebviewErrorBinding
import com.example.player.NativePlayerBridge
import com.example.util.UrlUtils
import kotlinx.coroutines.launch

/**
 * Encapsulates a single persistent WebView tab with SwipeRefreshLayout, SSL/offline error screen,
 * hardware-accelerated video, fullscreen callback, keep-awake while playing, and optional
 * web-to-native Media3 handoff bridge.
 */
class SiteWebViewTab(
    private val context: Context,
    initialSite: Site,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onProgressChanged(siteId: Long, progress: Int)
        fun onOpenExternalUrl(url: String)
        fun onConfirmExternalUrl(url: String, host: String) {}
        fun onDownloadRequested(
            url: String,
            userAgent: String?,
            contentDisposition: String?,
            mimeType: String?
        )
        fun onShowCustomFullscreenView(view: View, callback: WebChromeClient.CustomViewCallback)
        fun onHideCustomFullscreenView()
        fun onOpenInNativePlayer(mediaUrl: String, title: String, artworkUrl: String?)
        fun onVideoPlayingStateChanged(siteId: Long, isPlaying: Boolean)
        fun onSiteIconReceived(siteId: Long, icon: Bitmap) {}
    }

    var site: Site = initialSite
        private set

    var progress: Int = 0
        private set

    @Volatile
    var isVideoPlaying: Boolean = false
        private set

    @Volatile
    var isFullscreenActive: Boolean = false
        private set

    private var lastFailedUrl: String? = null
    private var displayedErrorUrl: String? = null
    private var pendingMainFrameUrl: String? = null
    private var hasMainFrameError: Boolean = false
    private var hasOfflineError: Boolean = false
    private var isDestroyed: Boolean = false

    val rootContainer: FrameLayout = FrameLayout(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(ContextCompat.getColor(context, R.color.bg_obsidian))
    }

    val webView: WebView = WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(ContextCompat.getColor(context, R.color.bg_obsidian))
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
    }

    val swipeRefreshLayout: SwipeRefreshLayout = SwipeRefreshLayout(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setColorSchemeResources(R.color.brand_cyan, R.color.brand_indigo)
        setProgressBackgroundColorSchemeResource(R.color.surface_elevated)
        addView(webView)
    }

    private val errorBinding: LayoutWebviewErrorBinding = LayoutWebviewErrorBinding.inflate(
        LayoutInflater.from(context),
        rootContainer,
        false
    )

    private val mediaDetector = MediaPlaybackDetector { playing ->
        webView.post {
            isVideoPlaying = playing
            swipeRefreshLayout.isEnabled = !playing && !isFullscreenActive
            updateKeepScreenOn()
            callbacks.onVideoPlayingStateChanged(site.id, playing)
        }
    }

    private val nativePlayerBridge = NativePlayerBridge(
        isEnabled = { site.settings.useNativePlayer },
        onOpenMedia = { url, title, artwork ->
            webView.post { callbacks.onOpenInNativePlayer(url, title, artwork) }
        }
    )

    private val videoDetectorBridge = com.example.downloader.detector.VideoDetectorBridge(
        onPageNavigated = { newUrl ->
            val app = context.applicationContext as? com.example.SiteHubApp ?: return@VideoDetectorBridge
            app.downloadManager.videoDetector.setActivePageUrl(site.id, newUrl)
        },
        onMediaDetectedJson = { payloadJson ->
            val payload = com.example.downloader.detector.VideoDetectorBridge.parsePayload(payloadJson) ?: return@VideoDetectorBridge
            val app = context.applicationContext as? com.example.SiteHubApp ?: return@VideoDetectorBridge
            val cookies = runCatching { CookieManager.getInstance().getCookie(payload.url) }.getOrNull()
            val ua = runCatching { webView.settings.userAgentString }.getOrNull()
            app.downloadManager.videoDetector.registerCandidate(
                url = payload.url,
                pageUrl = payload.pageUrl,
                title = payload.title,
                mimeType = payload.mimeType,
                thumbnailUrl = payload.thumbnailUrl,
                durationMs = payload.durationMs,
                width = payload.width,
                height = payload.height,
                cookies = cookies,
                userAgent = ua,
                subtitleTracks = payload.subtitles,
                isDrmHint = payload.isDrmHint,
                sourceKind = payload.sourceKind
            )
        }
    )

    init {
        rootContainer.addView(swipeRefreshLayout)
        rootContainer.addView(errorBinding.root)
        configureWebView()
        configureSwipeRefresh()
        configureErrorOverlay()
        loadInitialUrl()
    }

    @SuppressLint("JavascriptInterface")
    private fun configureWebView() {
        WebViewConfigHelper.applyCoreSettings(webView, site.settings)
        updateKeepScreenOn()
        webView.addJavascriptInterface(mediaDetector, MediaPlaybackDetector.JS_INTERFACE_NAME)
        webView.addJavascriptInterface(nativePlayerBridge, NativePlayerBridge.JS_INTERFACE_NAME)
        webView.addJavascriptInterface(
            videoDetectorBridge,
            com.example.downloader.detector.VideoDetectorBridge.JS_INTERFACE_NAME
        )

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val targetUrl = request?.url?.toString() ?: return false
                val blocked = handleNavigation(
                    targetUrl = targetUrl,
                    isMainFrame = request.isForMainFrame,
                    hasGesture = request.hasGesture(),
                    isRedirect = request.isRedirect
                )
                if (!blocked && request.isForMainFrame) {
                    pendingMainFrameUrl = targetUrl
                }
                return blocked
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url != null) {
                    pendingMainFrameUrl = url
                    hasMainFrameError = false
                    hasOfflineError = false
                    displayedErrorUrl = null
                    errorBinding.root.isVisible = false
                    webView.isVisible = true
                    (context.applicationContext as? com.example.SiteHubApp)
                        ?.downloadManager?.videoDetector?.setActivePageUrl(site.id, url)
                }
                progress = 5
                callbacks.onProgressChanged(site.id, progress)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                swipeRefreshLayout.isRefreshing = false
                if (!hasMainFrameError) {
                    pendingMainFrameUrl = null
                    errorBinding.root.isVisible = false
                    webView.isVisible = true
                }
                progress = 100
                callbacks.onProgressChanged(site.id, 100)
                CookieManager.getInstance().flush()
                val app = context.applicationContext as? com.example.SiteHubApp
                val isPaused = app?.downloadManager?.videoDetector?.isMonitoringActive() == false
                if (url != null) {
                    app?.downloadManager?.videoDetector?.setActivePageUrl(site.id, url)
                    val detector = app?.downloadManager?.videoDetector
                    if (detector != null && !isPaused && detector.hasCrawlerForUrl(url)) {
                        val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                        val ua = view?.settings?.userAgentString
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                            runCatching {
                                detector.crawlPageWithPlugins(url, cookies = cookies, userAgent = ua)
                            }
                        }
                    }
                }
                view?.let {
                    mediaDetector.injectInto(it)
                    videoDetectorBridge.injectInto(it, isPaused = isPaused)
                    injectShieldInto(it, url ?: site.url)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                val app = context.applicationContext as? com.example.SiteHubApp
                val isPaused = app?.downloadManager?.videoDetector?.isMonitoringActive() == false
                if (url != null) {
                    app?.downloadManager?.videoDetector?.setActivePageUrl(site.id, url)
                }
                view?.let {
                    mediaDetector.injectInto(it)
                    videoDetectorBridge.injectInto(it, isPaused = isPaused)
                    injectShieldInto(it, url ?: site.url)
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): android.webkit.WebResourceResponse? {
                if (request != null && !request.isForMainFrame) {
                    val reqUrl = request.url?.toString().orEmpty()
                    val app = context.applicationContext as? com.example.SiteHubApp
                    val pageUrl = pendingMainFrameUrl ?: site.url
                    if (reqUrl.isNotEmpty()) {
                        val accept = request.requestHeaders?.get("Accept")
                            ?: request.requestHeaders?.get("accept")
                        val dest = request.requestHeaders?.get("Sec-Fetch-Dest")
                            ?: request.requestHeaders?.get("sec-fetch-dest")
                        val decision = app?.adBlockEngine?.evaluateSubResource(
                            requestUrl = reqUrl,
                            pageUrl = pageUrl,
                            acceptHeader = accept,
                            destHeader = dest,
                            siteBlockAdsOverride = site.settings.blockAds,
                            recordStats = true
                        )
                        val shouldBlock = if (decision != null) {
                            if (decision.blocked) {
                                AdTrackerBlocker.syncCountFromEngine()
                            }
                            decision.blocked
                        } else {
                            site.settings.blockAds && AdTrackerBlocker.shouldBlock(reqUrl, site.url).also {
                                if (it) AdTrackerBlocker.recordBlocked()
                            }
                        }
                        if (shouldBlock) {
                            return android.webkit.WebResourceResponse(
                                "text/plain",
                                "utf-8",
                                java.io.ByteArrayInputStream(ByteArray(0))
                            )
                        }
                    }
                    if (reqUrl.isNotEmpty()) {
                        if (app != null && app.downloadManager.videoDetector.isMonitoringActive()) {
                            val kind = com.example.downloader.detector.MediaUrlClassifier.classify(reqUrl)
                            if (kind != null && kind.isDownloadable) {
                                val cookies = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                                val referer = request.requestHeaders?.get("Referer")
                                    ?: request.requestHeaders?.get("referer")
                                    ?: pendingMainFrameUrl
                                    ?: site.url
                                val ua = request.requestHeaders?.get("User-Agent")
                                    ?: request.requestHeaders?.get("user-agent")
                                app.downloadManager.videoDetector.registerCandidate(
                                    url = reqUrl,
                                    pageUrl = referer,
                                    title = site.name,
                                    cookies = cookies,
                                    userAgent = ua,
                                    sourceKind = "NET"
                                )
                            }
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame != true) return
                val errorCode = error?.errorCode ?: ERROR_UNKNOWN
                if (errorCode == ERROR_UNKNOWN && error?.description?.toString()?.contains("ERR_ABORTED", true) == true) {
                    return
                }
                swipeRefreshLayout.isRefreshing = false
                val failedUrl = request.url?.toString() ?: site.url
                lastFailedUrl = failedUrl
                hasMainFrameError = true
                val isOffline = errorCode == ERROR_HOST_LOOKUP ||
                    errorCode == ERROR_CONNECT ||
                    errorCode == ERROR_TIMEOUT ||
                    errorCode == ERROR_IO
                hasOfflineError = isOffline
                showErrorScreen(
                    isSsl = false,
                    isOffline = isOffline,
                    detail = error?.description?.toString().orEmpty().ifBlank { "Error $errorCode" },
                    url = failedUrl
                )
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                // Never auto-proceed on SSL errors
                handler?.cancel()
                val failedUrl = error?.url?.takeIf { it.isNotBlank() } ?: pendingMainFrameUrl ?: webView.url ?: site.url
                val decision = SslErrorPolicy.evaluate(
                    failedUrl = failedUrl,
                    siteUrl = site.url,
                    activeWebViewUrl = webView.url,
                    pendingMainFrameUrl = pendingMainFrameUrl,
                    isBlockedAdOrTracker = AdTrackerBlocker.shouldBlock(failedUrl, site.url)
                )
                if (!decision.showErrorScreen) {
                    // Bad certificate on an ad/tracker, static asset, or third-party subframe:
                    // cancel it safely without blanking the loaded page.
                    return
                }
                swipeRefreshLayout.isRefreshing = false
                lastFailedUrl = failedUrl
                hasMainFrameError = true
                val kind = SslErrorPolicy.classifyErrorKind(
                    hasUntrusted = error?.hasError(SslError.SSL_UNTRUSTED) == true,
                    hasIdMismatch = error?.hasError(SslError.SSL_IDMISMATCH) == true,
                    hasExpired = error?.hasError(SslError.SSL_EXPIRED) == true,
                    hasNotYetValid = error?.hasError(SslError.SSL_NOTYETVALID) == true
                )
                val reasonRes = when (kind) {
                    SslErrorPolicy.ErrorKind.EXPIRED -> R.string.webview_ssl_expired
                    SslErrorPolicy.ErrorKind.NOT_YET_VALID -> R.string.webview_ssl_not_yet_valid
                    SslErrorPolicy.ErrorKind.ID_MISMATCH -> R.string.webview_ssl_id_mismatch
                    SslErrorPolicy.ErrorKind.UNTRUSTED -> R.string.webview_ssl_untrusted
                    SslErrorPolicy.ErrorKind.INVALID -> R.string.webview_ssl_invalid
                }
                showErrorScreen(
                    isSsl = true,
                    isOffline = false,
                    isUnexpectedRedirect = decision.isUnexpectedRedirect,
                    detail = context.getString(reasonRes),
                    url = failedUrl
                )
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                progress = newProgress
                callbacks.onProgressChanged(site.id, newProgress)
                if (newProgress >= 100) {
                    swipeRefreshLayout.isRefreshing = false
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val targetUrl = runCatching {
                    val hit = view?.hitTestResult
                    when (hit?.type) {
                        WebView.HitTestResult.SRC_ANCHOR_TYPE,
                        WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> hit.extra
                        else -> null
                    }
                }.getOrNull()
                val app = context.applicationContext as? com.example.SiteHubApp
                val pageUrl = view?.url ?: site.url
                val popupDecision = app?.adBlockEngine?.evaluatePopup(
                    tabId = site.id,
                    pageUrl = pageUrl,
                    targetUrl = targetUrl,
                    isUserGesture = isUserGesture,
                    isDialog = isDialog,
                    siteBlockPopupsOverride = site.settings.blockPopups
                )
                if (popupDecision != null) {
                    AdTrackerBlocker.syncCountFromEngine()
                    if (popupDecision.allow && !targetUrl.isNullOrBlank()) {
                        // Load trusted auth/payment or user-initiated same-site window inside this WebView tab safely
                        pendingMainFrameUrl = targetUrl
                        view?.loadUrl(targetUrl)
                        return false
                    }
                    if (popupDecision.promptUser && isUserGesture && !targetUrl.isNullOrBlank()) {
                        val effectiveBlockAds = app?.adBlockEngine?.getSiteConfig(pageUrl)?.let { cfg ->
                            app.adBlockEngine.allowlistManager.isProtectionActiveForSite(pageUrl) && cfg.blockAds
                        } ?: site.settings.blockAds
                        if (!isBlockedAdOrUnsafeLink(targetUrl, pageUrl, app, effectiveBlockAds)) {
                            pendingMainFrameUrl = targetUrl
                            view?.loadUrl(targetUrl)
                        } else {
                            AdTrackerBlocker.recordBlocked()
                        }
                        return false
                    }
                }
                return false
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null || callback == null) return
                isFullscreenActive = true
                swipeRefreshLayout.isEnabled = false
                updateKeepScreenOn()
                callbacks.onShowCustomFullscreenView(view, callback)
            }

            override fun onHideCustomView() {
                isFullscreenActive = false
                swipeRefreshLayout.isEnabled = !isVideoPlaying
                updateKeepScreenOn()
                callbacks.onHideCustomFullscreenView()
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                super.onReceivedIcon(view, icon)
                if (icon != null && !icon.isRecycled && icon.width > 0 && icon.height > 0) {
                    callbacks.onSiteIconReceived(site.id, icon)
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            callbacks.onDownloadRequested(url, userAgent, contentDisposition, mimetype)
        }
    }

    private fun injectShieldInto(view: WebView, pageUrl: String) {
        val app = context.applicationContext as? com.example.SiteHubApp
        val engineScript = app?.adBlockEngine?.buildCosmeticScript(
            pageUrl = pageUrl,
            siteBlockAdsOverride = site.settings.blockAds,
            siteBlockPopupsOverride = site.settings.blockPopups
        )
        if (engineScript != null) {
            if (engineScript.isNotEmpty()) {
                view.evaluateJavascript(engineScript, null)
            }
        } else {
            CosmeticShieldScript.injectInto(view, site.settings.blockAds, site.settings.blockPopups)
        }
    }

    private fun handleNavigation(
        targetUrl: String,
        isMainFrame: Boolean,
        hasGesture: Boolean,
        isRedirect: Boolean
    ): Boolean {
        val app = context.applicationContext as? com.example.SiteHubApp
        val currentPageUrl = webView.url?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: pendingMainFrameUrl ?: site.url

        if (isMainFrame && app != null) {
            val redirectDecision = app.adBlockEngine.evaluateNavigation(
                tabId = site.id,
                targetUrl = targetUrl,
                siteHomeUrl = currentPageUrl,
                hasUserGesture = hasGesture,
                isRedirect = isRedirect,
                siteBlockAdsOverride = site.settings.blockAds,
                siteBlockPopupsOverride = site.settings.blockPopups
            )
            if (redirectDecision.block) {
                AdTrackerBlocker.syncCountFromEngine()
                return true
            }
        }
        val siteCfg = app?.adBlockEngine?.getSiteConfig(currentPageUrl)
        val shieldActiveForSite = app?.adBlockEngine?.allowlistManager?.isProtectionActiveForSite(currentPageUrl) ?: true
        val effectiveBlockAds = shieldActiveForSite && (siteCfg?.blockAds ?: site.settings.blockAds)
        val effectiveBlockPopups = shieldActiveForSite && (siteCfg?.blockPopups ?: site.settings.blockPopups)

        val isBlockedAd = isMainFrame && isBlockedAdOrUnsafeLink(targetUrl, currentPageUrl, app, effectiveBlockAds)
        return when (
            DomainPolicy.classifyExternalAction(
                siteHomeUrl = currentPageUrl,
                targetUrl = targetUrl,
                isMainFrame = isMainFrame,
                hasGesture = hasGesture,
                isRedirect = isRedirect,
                blockAds = effectiveBlockAds,
                blockPopups = effectiveBlockPopups,
                isBlockedAdOrTracker = isBlockedAd
            )
        ) {
            DomainPolicy.ExternalNavigationAction.ALLOW_IN_WEBVIEW -> false
            DomainPolicy.ExternalNavigationAction.OPEN_EXTERNAL_IMMEDIATELY -> {
                callbacks.onOpenExternalUrl(targetUrl)
                true
            }
            DomainPolicy.ExternalNavigationAction.CONFIRM_EXTERNAL -> {
                // Keep legitimate user-tapped links inside SiteHub's WebView so video detection stays active.
                if (isBlockedAd) {
                    AdTrackerBlocker.recordBlocked()
                    true
                } else {
                    pendingMainFrameUrl = targetUrl
                    false
                }
            }
            DomainPolicy.ExternalNavigationAction.BLOCK_SILENTLY -> {
                if (isBlockedAd) AdTrackerBlocker.recordBlocked()
                true
            }
        }
    }

    private fun isBlockedAdOrUnsafeLink(
        targetUrl: String,
        pageUrl: String,
        app: com.example.SiteHubApp?,
        effectiveBlockAds: Boolean
    ): Boolean {
        val scheme = targetUrl.trim().substringBefore(':').lowercase()
        if (scheme != "http" && scheme != "https") return false
        val targetHost = runCatching { java.net.URI(targetUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull()
            ?: return true
        if (SslErrorPolicy.isIpAddress(targetHost)) return true
        if (app?.adBlockEngine?.popupBlocker?.isPopupAdHost(targetHost) == true) return true
        if (app?.adBlockEngine?.redirectProtection?.isKnownRedirector(targetHost) == true) return true
        if (!effectiveBlockAds) return false
        if (AdTrackerBlocker.shouldBlock(targetUrl, pageUrl)) return true
        val navBlock = app?.adBlockEngine?.evaluateSubResource(
            requestUrl = targetUrl,
            pageUrl = pageUrl,
            destHeader = "document",
            siteBlockAdsOverride = true,
            recordStats = false
        )?.blocked == true
        return navBlock
    }

    private fun configureSwipeRefresh() {
        swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            isVideoPlaying ||
                isFullscreenActive ||
                webView.scrollY > 0 ||
                webView.canScrollVertically(-1)
        }
        swipeRefreshLayout.setOnRefreshListener { reload() }
    }

    private fun configureErrorOverlay() {
        errorBinding.btnRetryPage.setOnClickListener { retryLastFailedOrReload() }
        errorBinding.btnBackOrHome.setOnClickListener { navigateBackOrHomeFromError() }
        errorBinding.btnOpenBrowser.setOnClickListener {
            val target = displayedErrorUrl ?: lastFailedUrl ?: site.url
            callbacks.onOpenExternalUrl(target)
        }
    }

    private fun navigateBackOrHomeFromError() {
        hasMainFrameError = false
        lastFailedUrl = null
        displayedErrorUrl = null
        errorBinding.root.isVisible = false
        webView.isVisible = true
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            pendingMainFrameUrl = site.url
            webView.loadUrl(site.url)
        }
    }

    private fun showErrorScreen(
        isSsl: Boolean,
        isOffline: Boolean,
        detail: String,
        url: String,
        isUnexpectedRedirect: Boolean = false
    ) {
        webView.isVisible = false
        errorBinding.root.isVisible = true
        displayedErrorUrl = url
        errorBinding.tvErrorUrl.text = url

        val canNavigateBack = webView.canGoBack()
        val differsFromHome = !SslErrorPolicy.isSamePageTarget(url, site.url)
        val showBackOrHome = canNavigateBack || isUnexpectedRedirect || differsFromHome
        errorBinding.btnBackOrHome.isVisible = showBackOrHome
        errorBinding.btnBackOrHome.setText(
            if (canNavigateBack) R.string.webview_go_back else R.string.webview_back_to_site
        )
        errorBinding.btnOpenBrowser.isVisible = isSsl || (!isOffline && url.startsWith("http", ignoreCase = true))

        val primaryColor = ContextCompat.getColorStateList(context, R.color.brand_cyan)
        val secondaryBg = ContextCompat.getColorStateList(context, R.color.surface_elevated)
        val onPrimary = ContextCompat.getColor(context, R.color.brand_on_primary)
        val textPrimary = ContextCompat.getColor(context, R.color.text_primary)
        if (isUnexpectedRedirect && showBackOrHome) {
            errorBinding.btnRetryPage.backgroundTintList = secondaryBg
            errorBinding.btnRetryPage.setTextColor(textPrimary)
            errorBinding.btnRetryPage.iconTint = ContextCompat.getColorStateList(context, R.color.text_primary)
        } else {
            errorBinding.btnRetryPage.backgroundTintList = primaryColor
            errorBinding.btnRetryPage.setTextColor(onPrimary)
            errorBinding.btnRetryPage.iconTint = ContextCompat.getColorStateList(context, R.color.brand_on_primary)
        }

        when {
            isSsl -> {
                errorBinding.ivErrorIcon.setImageResource(R.drawable.ic_warning_shield)
                errorBinding.ivErrorIcon.setColorFilter(
                    ContextCompat.getColor(context, R.color.badge_default_amber)
                )
                errorBinding.tvErrorTitle.text = context.getString(R.string.webview_error_ssl_title)
                errorBinding.tvErrorMessage.text = if (isUnexpectedRedirect) {
                    context.getString(R.string.webview_error_ssl_redirect_message, detail)
                } else {
                    context.getString(R.string.webview_error_ssl_message, detail)
                }
            }
            isOffline -> {
                errorBinding.ivErrorIcon.setImageResource(R.drawable.ic_wifi_off)
                errorBinding.ivErrorIcon.setColorFilter(
                    ContextCompat.getColor(context, R.color.status_error)
                )
                errorBinding.tvErrorTitle.text =
                    context.getString(R.string.webview_error_offline_title)
                errorBinding.tvErrorMessage.text =
                    context.getString(R.string.webview_error_offline_message)
            }
            else -> {
                errorBinding.ivErrorIcon.setImageResource(R.drawable.ic_error_outline)
                errorBinding.ivErrorIcon.setColorFilter(
                    ContextCompat.getColor(context, R.color.status_error)
                )
                errorBinding.tvErrorTitle.text =
                    context.getString(R.string.webview_error_generic_title)
                errorBinding.tvErrorMessage.text =
                    context.getString(R.string.webview_error_generic_message, detail)
            }
        }
    }

    private fun updateKeepScreenOn() {
        webView.keepScreenOn = site.settings.keepScreenOn || isVideoPlaying || isFullscreenActive
    }

    fun isMediaActiveForPip(): Boolean = isVideoPlaying || isFullscreenActive

    fun toggleVideoPlaybackFromPip() {
        val script = """
            (function() {
              var videos = document.querySelectorAll('video');
              for (var i = 0; i < videos.length; i++) {
                var v = videos[i];
                if (!v.paused && !v.ended) { v.pause(); return false; }
              }
              if (videos.length > 0) { videos[0].play(); return true; }
              return false;
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    private fun loadInitialUrl() {
        pendingMainFrameUrl = site.url
        webView.loadUrl(site.url)
    }

    fun updateSite(updated: Site) {
        val prevSettings = site.settings
        val prevUrl = site.url
        site = updated
        updateKeepScreenOn()

        val userAgentChanged = prevSettings.desktopMode != updated.settings.desktopMode
        val popupChanged = prevSettings.blockPopups != updated.settings.blockPopups
        if (userAgentChanged || popupChanged) {
            WebViewConfigHelper.applyPerSiteSettings(webView.settings, updated.settings)
        }
        if (userAgentChanged || prevUrl != updated.url) {
            if (prevUrl != updated.url) {
                pendingMainFrameUrl = updated.url
                webView.loadUrl(updated.url)
            } else {
                reload()
            }
        }
    }

    fun reload() {
        hasMainFrameError = false
        displayedErrorUrl = null
        errorBinding.root.isVisible = false
        webView.isVisible = true
        val target = lastFailedUrl ?: webView.url ?: site.url
        lastFailedUrl = null
        pendingMainFrameUrl = target
        if (webView.url.isNullOrBlank() || target != webView.url) {
            webView.loadUrl(target)
        } else {
            webView.reload()
        }
    }

    fun retryLastFailedOrReload() {
        val target = lastFailedUrl ?: webView.url ?: site.url
        hasMainFrameError = false
        lastFailedUrl = null
        displayedErrorUrl = null
        pendingMainFrameUrl = target
        errorBinding.root.isVisible = false
        webView.isVisible = true
        webView.loadUrl(target)
    }

    fun retryIfOfflineError(): Boolean {
        if (!hasMainFrameError || !hasOfflineError) return false
        retryLastFailedOrReload()
        return true
    }

    fun applyDataSaverCacheMode(useCacheFirst: Boolean) {
        webView.settings.cacheMode = if (useCacheFirst) {
            android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK
        } else {
            android.webkit.WebSettings.LOAD_DEFAULT
        }
    }

    fun loadUrl(url: String) {
        hasMainFrameError = false
        displayedErrorUrl = null
        errorBinding.root.isVisible = false
        webView.isVisible = true
        pendingMainFrameUrl = url
        webView.loadUrl(url)
    }

    fun canGoBack(): Boolean = webView.canGoBack()

    fun goBack() {
        if (hasMainFrameError) {
            hasMainFrameError = false
            displayedErrorUrl = null
            errorBinding.root.isVisible = false
            webView.isVisible = true
        }
        if (webView.canGoBack()) {
            webView.goBack()
        }
    }

    fun onDestroy() {
        if (isDestroyed) return
        isDestroyed = true
        val app = context.applicationContext as? com.example.SiteHubApp
        app?.downloadManager?.videoDetector?.onTabClosed(site.id)
        app?.adBlockEngine?.onTabClosed(site.id)
        webView.stopLoading()
        webView.removeJavascriptInterface(MediaPlaybackDetector.JS_INTERFACE_NAME)
        webView.removeJavascriptInterface(NativePlayerBridge.JS_INTERFACE_NAME)
        webView.removeJavascriptInterface(com.example.downloader.detector.VideoDetectorBridge.JS_INTERFACE_NAME)
        webView.loadUrl("about:blank")
        webView.clearHistory()
        webView.removeAllViews()
        swipeRefreshLayout.removeAllViews()
        webView.destroy()
    }
}
