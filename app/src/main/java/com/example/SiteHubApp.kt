package com.example

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.example.data.local.AppPreferences
import com.example.data.local.SiteDatabase
import com.example.data.network.CloudflareDohProxy
import com.example.data.network.CloudflareDohResolver
import com.example.data.network.SiteMetadataFetcher
import com.example.data.repository.SiteRepository
import com.example.webview.FilterListRepository
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class SiteHubApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val cloudflareDohResolver: CloudflareDohResolver by lazy {
        CloudflareDohResolver(enabled = true)
    }

    val cloudflareDohProxy: CloudflareDohProxy by lazy {
        CloudflareDohProxy(cloudflareDohResolver)
    }

    val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(cloudflareDohResolver)
            .connectTimeout(10, TimeUnit.SECONDS)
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

        val dohEnabled = runCatching {
            runBlocking { preferences.getCloudflareDohEnabledBlocking() }
        }.getOrDefault(true)
        cloudflareDohProxy.applyToWebView(dohEnabled)

        com.example.util.FaviconDecoder.configure(okHttpClient, faviconCache)

        appScope.launch {
            filterListRepository.loadCachedLists()
            siteRepository.ensureDefaultSitesSeeded()
            siteRepository.hydrateMissingMetadata()
            filterListRepository.refreshIfStale()
        }
    }
}
