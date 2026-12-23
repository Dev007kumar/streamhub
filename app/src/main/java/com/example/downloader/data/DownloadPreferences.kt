package com.example.downloader.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.downloader.model.DownloadSettings
import com.example.downloader.model.ProxyConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.downloadDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sitehub_downloader_prefs"
)

class DownloadPreferences(private val context: Context) {

    private val keyMaxSimultaneous = intPreferencesKey("max_simultaneous")
    private val keyConnectionsPerDownload = intPreferencesKey("connections_per_download")
    private val keyGlobalSpeedLimitBps = longPreferencesKey("global_speed_limit_bps")
    private val keyAutoRetryCount = intPreferencesKey("auto_retry_count")
    private val keyWifiOnlyScheduled = booleanPreferencesKey("wifi_only_scheduled")
    private val keyCustomSubDir = stringPreferencesKey("custom_sub_dir")
    private val keyCustomUserAgent = stringPreferencesKey("custom_user_agent")
    private val keyAutoVerifySha256 = booleanPreferencesKey("auto_verify_sha256")
    private val keyClipboardDetect = booleanPreferencesKey("clipboard_detect")
    private val keyBrowserIntercept = booleanPreferencesKey("browser_intercept")
    private val keyProxyEnabled = booleanPreferencesKey("proxy_enabled")
    private val keyProxyHost = stringPreferencesKey("proxy_host")
    private val keyProxyPort = intPreferencesKey("proxy_port")
    private val keyProxySocks = booleanPreferencesKey("proxy_socks")

    val settingsFlow: Flow<DownloadSettings> = context.downloadDataStore.data.map { prefs ->
        DownloadSettings(
            maxSimultaneousDownloads = (prefs[keyMaxSimultaneous] ?: 3).coerceIn(1, 6),
            connectionsPerDownload = (prefs[keyConnectionsPerDownload] ?: 4).coerceIn(1, 16),
            globalSpeedLimitBytesPerSec = (prefs[keyGlobalSpeedLimitBps] ?: 0L).coerceAtLeast(0L),
            autoRetryCount = (prefs[keyAutoRetryCount] ?: 3).coerceIn(0, 10),
            wifiOnlyScheduled = prefs[keyWifiOnlyScheduled] ?: true,
            customSubDirectory = prefs[keyCustomSubDir]?.takeIf { it.isNotBlank() } ?: "SiteHubDownloads",
            customUserAgent = prefs[keyCustomUserAgent].orEmpty(),
            autoVerifySha256 = prefs[keyAutoVerifySha256] ?: false,
            clipboardDetectionEnabled = prefs[keyClipboardDetect] ?: true,
            browserInterceptionEnabled = prefs[keyBrowserIntercept] ?: true,
            proxyConfig = ProxyConfig(
                enabled = prefs[keyProxyEnabled] ?: false,
                host = prefs[keyProxyHost].orEmpty(),
                port = (prefs[keyProxyPort] ?: 8080).coerceIn(1, 65535),
                isSocks = prefs[keyProxySocks] ?: false
            )
        )
    }

    suspend fun getSettings(): DownloadSettings = settingsFlow.first()

    suspend fun update(transform: (DownloadSettings) -> DownloadSettings) {
        context.downloadDataStore.edit { prefs ->
            val current = DownloadSettings(
                maxSimultaneousDownloads = (prefs[keyMaxSimultaneous] ?: 3).coerceIn(1, 6),
                connectionsPerDownload = (prefs[keyConnectionsPerDownload] ?: 4).coerceIn(1, 16),
                globalSpeedLimitBytesPerSec = (prefs[keyGlobalSpeedLimitBps] ?: 0L).coerceAtLeast(0L),
                autoRetryCount = (prefs[keyAutoRetryCount] ?: 3).coerceIn(0, 10),
                wifiOnlyScheduled = prefs[keyWifiOnlyScheduled] ?: true,
                customSubDirectory = prefs[keyCustomSubDir]?.takeIf { it.isNotBlank() } ?: "SiteHubDownloads",
                customUserAgent = prefs[keyCustomUserAgent].orEmpty(),
                autoVerifySha256 = prefs[keyAutoVerifySha256] ?: false,
                clipboardDetectionEnabled = prefs[keyClipboardDetect] ?: true,
                browserInterceptionEnabled = prefs[keyBrowserIntercept] ?: true,
                proxyConfig = ProxyConfig(
                    enabled = prefs[keyProxyEnabled] ?: false,
                    host = prefs[keyProxyHost].orEmpty(),
                    port = (prefs[keyProxyPort] ?: 8080).coerceIn(1, 65535),
                    isSocks = prefs[keyProxySocks] ?: false
                )
            )
            val next = transform(current)
            prefs[keyMaxSimultaneous] = next.maxSimultaneousDownloads.coerceIn(1, 6)
            prefs[keyConnectionsPerDownload] = next.connectionsPerDownload.coerceIn(1, 16)
            prefs[keyGlobalSpeedLimitBps] = next.globalSpeedLimitBytesPerSec.coerceAtLeast(0L)
            prefs[keyAutoRetryCount] = next.autoRetryCount.coerceIn(0, 10)
            prefs[keyWifiOnlyScheduled] = next.wifiOnlyScheduled
            prefs[keyCustomSubDir] = next.customSubDirectory.trim().ifBlank { "SiteHubDownloads" }
            prefs[keyCustomUserAgent] = next.customUserAgent.trim()
            prefs[keyAutoVerifySha256] = next.autoVerifySha256
            prefs[keyClipboardDetect] = next.clipboardDetectionEnabled
            prefs[keyBrowserIntercept] = next.browserInterceptionEnabled
            prefs[keyProxyEnabled] = next.proxyConfig.enabled
            prefs[keyProxyHost] = next.proxyConfig.host.trim()
            prefs[keyProxyPort] = next.proxyConfig.port.coerceIn(1, 65535)
            prefs[keyProxySocks] = next.proxyConfig.isSocks
        }
    }
}
