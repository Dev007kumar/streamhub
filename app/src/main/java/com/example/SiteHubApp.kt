package com.example

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.example.data.local.AppPreferences
import com.example.data.local.SiteDatabase
import com.example.data.network.CloudflareDohProxy
import com.example.data.network.CloudflareDohResolver
import com.example.data.network.DohProvider
import com.example.data.network.NetworkMonitor
import com.example.data.network.RetryInterceptor
import com.example.data.network.SiteMetadataFetcher
import com.example.data.repository.SiteRepository
import com.example.webview.FilterListRepository
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.File
import java.util.concurrent.TimeUnit

class SiteHubApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val networkMonitor: NetworkMonitor by lazy { NetworkMonitor(this) }

    val cloudflareDohResolver: CloudflareDohResolver by lazy {
        CloudflareDohResolver(enabled = true, provider = DohProvider.CLOUDFLARE)
    }

    val cloudflareDohProxy: CloudflareDohProxy by lazy {
        CloudflareDohProxy(cloudflareDohResolver)
    }

    private val _dnsFailSafeEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 2)
    val dnsFailSafeEvents: kotlinx.coroutines.flow.SharedFlow<String> = _dnsFailSafeEvents

    val okHttpClient: OkHttpClient by lazy {
        val httpCacheDir = File(cacheDir, "http_cache").apply { mkdirs() }
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 12
        }
        OkHttpClient.Builder()
            .dns(cloudflareDohResolver)
            .cache(Cache(httpCacheDir, 24L * 1024L * 1024L))
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .dispatcher(dispatcher)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .addInterceptor(RetryInterceptor(maxRetries = 2, baseDelayMs = 220L))
            .retryOnConnectionFailure(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    val database: SiteDatabase by lazy { SiteDatabase.getInstance(this) }
    val preferences: AppPreferences by lazy { AppPreferences(this) }
    val filterListRepository: FilterListRepository by lazy {
        FilterListRepository(this, okHttpClient)
    }
    val adBlockEngine: com.example.adblock.AdBlockEngine by lazy {
        com.example.adblock.AdBlockEngine(
            storageDir = File(filesDir, "adblock"),
            okHttpClient = okHttpClient
        )
    }
    val faviconCache: com.example.util.FaviconCache by lazy {
        com.example.util.FaviconCache.create(this)
    }
    val metadataFetcher: SiteMetadataFetcher by lazy {
        SiteMetadataFetcher(okHttpClient, faviconCache)
    }
    val siteRepository: SiteRepository by lazy {
        SiteRepository(
            siteDao = database.siteDao(),
            appPreferences = preferences,
            metadataFetcher = metadataFetcher
        )
    }

    val downloadDatabase: com.example.downloader.data.DownloadDatabase by lazy {
        com.example.downloader.data.DownloadDatabase.getInstance(this)
    }
    val downloadPreferences: com.example.downloader.data.DownloadPreferences by lazy {
        com.example.downloader.data.DownloadPreferences(this)
    }
    val downloadManager: com.example.downloader.engine.SiteHubDownloadManager by lazy {
        com.example.downloader.engine.SiteHubDownloadManager(
            context = this,
            okHttpClient = okHttpClient,
            dao = downloadDatabase.downloadDao(),
            preferences = downloadPreferences,
            networkMonitor = networkMonitor
        )
    }

    fun flushNetworkCaches() {
        cloudflareDohResolver.clearCache()
        runCatching { okHttpClient.connectionPool.evictAll() }
    }

    override fun onCreate() {
        super.onCreate()

        // Default to Dark obsidian theme (#09090E) and optionally enable Material 3 dynamic colors
        val savedMode = runCatching {
            runBlocking { preferences.getThemeModeBlocking() }
        }.getOrDefault(AppCompatDelegate.MODE_NIGHT_YES)
        AppCompatDelegate.setDefaultNightMode(savedMode)

        val useDynamic = runCatching {
            runBlocking { preferences.getDynamicColorsBlocking() }
        }.getOrDefault(false)
        if (useDynamic) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }

        val savedProviderId = runCatching {
            runBlocking { preferences.getDohProviderIdBlocking() }
        }.getOrDefault(DohProvider.CLOUDFLARE.id)
        val savedCustomDohUrl = runCatching {
            runBlocking { preferences.getCustomDohUrlBlocking() }
        }.getOrDefault("")
        val savedDnsFiltering = runCatching {
            runBlocking { preferences.getDnsFilteringEnabledBlocking() }
        }.getOrDefault(true)
        val provider = DohProvider.fromId(savedProviderId)
        cloudflareDohProxy.blockAdsAtDnsLayer = savedDnsFiltering
        cloudflareDohProxy.allowlistCheck = { host ->
            adBlockEngine.allowlistManager.isDomainAllowlisted(host)
        }
        cloudflareDohProxy.onFailSafeDetached = { reason ->
            cloudflareDohProxy.detachFailSafe()
            _dnsFailSafeEvents.tryEmit(reason)
        }
        cloudflareDohResolver.selectProvider(provider, customUrl = savedCustomDohUrl)
        cloudflareDohProxy.applyToWebView(provider.isEncryptedDoh)

        networkMonitor.start()
        appScope.launch {
            networkMonitor.networkChangedEvents.collect { net ->
                // Evict stale DNS entries and sockets whenever Wi-Fi/Cellular/VPN changes
                flushNetworkCaches()
                cloudflareDohResolver.onNetworkChanged(net.isOnline)
                if (net.isOnline && cloudflareDohResolver.enabled && !cloudflareDohProxy.isRunning()) {
                    cloudflareDohProxy.applyToWebView(true)
                }
            }
        }

        com.example.util.FaviconDecoder.configure(okHttpClient, faviconCache)
        com.example.ui.downloads.VideoThumbnailLoader.configure(okHttpClient)
        com.example.webview.AdTrackerBlocker.attachEngine(adBlockEngine)

        appScope.launch {
            adBlockEngine.loadCachedState()
            filterListRepository.loadCachedLists()
            com.example.webview.AdTrackerBlocker.syncCountFromEngine()
            siteRepository.ensureDefaultSitesSeeded()
            siteRepository.hydrateMissingMetadata()
            adBlockEngine.updateFilterLists(force = false)
            filterListRepository.refreshIfStale()
        }
    }
}
