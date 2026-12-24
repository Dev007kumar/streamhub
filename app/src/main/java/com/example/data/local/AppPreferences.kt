package com.example.data.local

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.siteHubDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sitehub_preferences"
)

class AppPreferences(private val context: Context) {

    private val keyDefaultsSeeded = booleanPreferencesKey("defaults_seeded_v1")
    private val keyLastOpenedSiteId = longPreferencesKey("last_opened_site_id")
    private val keyThemeMode = intPreferencesKey("theme_mode")
    private val keyDynamicColors = booleanPreferencesKey("dynamic_colors_enabled")
    private val keyCloudflareDoh = booleanPreferencesKey("cloudflare_doh_enabled")
    private val keyDohProvider = androidx.datastore.preferences.core.stringPreferencesKey("doh_provider_id")
    private val keyAutoRetryReconnect = booleanPreferencesKey("auto_retry_reconnect")
    private val keyDataSaverMetered = booleanPreferencesKey("data_saver_metered")
    private val keyCustomDohUrl = androidx.datastore.preferences.core.stringPreferencesKey("custom_doh_url")
    private val keyDnsFilteringEnabled = booleanPreferencesKey("dns_filtering_enabled")

    val lastOpenedSiteId: Flow<Long?> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyLastOpenedSiteId]
    }

    val themeMode: Flow<Int> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyThemeMode] ?: AppCompatDelegate.MODE_NIGHT_YES
    }

    val dynamicColorsEnabled: Flow<Boolean> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyDynamicColors] ?: false
    }

    val cloudflareDohEnabled: Flow<Boolean> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyCloudflareDoh] ?: true
    }

    val dohProviderId: Flow<String> = context.siteHubDataStore.data.map { prefs ->
        val saved = prefs[keyDohProvider]
        if (!saved.isNullOrBlank()) {
            saved
        } else if (prefs[keyCloudflareDoh] == false) {
            "system"
        } else {
            "cloudflare"
        }
    }

    val customDohUrl: Flow<String> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyCustomDohUrl] ?: ""
    }

    val dnsFilteringEnabled: Flow<Boolean> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyDnsFilteringEnabled] ?: true
    }

    val autoRetryOnReconnect: Flow<Boolean> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyAutoRetryReconnect] ?: true
    }

    val dataSaverOnMetered: Flow<Boolean> = context.siteHubDataStore.data.map { prefs ->
        prefs[keyDataSaverMetered] ?: false
    }

    suspend fun getThemeModeBlocking(): Int = themeMode.first()

    suspend fun getDynamicColorsBlocking(): Boolean = dynamicColorsEnabled.first()

    suspend fun getCloudflareDohEnabledBlocking(): Boolean = cloudflareDohEnabled.first()

    suspend fun getDohProviderIdBlocking(): String = dohProviderId.first()

    suspend fun getCustomDohUrlBlocking(): String = customDohUrl.first()

    suspend fun getDnsFilteringEnabledBlocking(): Boolean = dnsFilteringEnabled.first()

    suspend fun getAutoRetryOnReconnectBlocking(): Boolean = autoRetryOnReconnect.first()

    suspend fun getDataSaverOnMeteredBlocking(): Boolean = dataSaverOnMetered.first()

    suspend fun hasSeededDefaults(): Boolean {
        return context.siteHubDataStore.data.first()[keyDefaultsSeeded] ?: false
    }

    suspend fun markDefaultsSeeded() {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyDefaultsSeeded] = true
        }
    }

    suspend fun setLastOpenedSiteId(siteId: Long) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyLastOpenedSiteId] = siteId
        }
    }

    suspend fun setThemeMode(mode: Int) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyThemeMode] = mode
        }
    }

    suspend fun setDynamicColorsEnabled(enabled: Boolean) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyDynamicColors] = enabled
        }
    }

    suspend fun setCloudflareDohEnabled(enabled: Boolean) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyCloudflareDoh] = enabled
            prefs[keyDohProvider] = if (enabled) "cloudflare" else "system"
        }
    }

    suspend fun setDohProviderId(providerId: String) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyDohProvider] = providerId
            prefs[keyCloudflareDoh] = providerId != "system"
        }
    }

    suspend fun setCustomDohUrl(url: String) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyCustomDohUrl] = url.trim()
        }
    }

    suspend fun setDnsFilteringEnabled(enabled: Boolean) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyDnsFilteringEnabled] = enabled
        }
    }

    suspend fun setAutoRetryOnReconnect(enabled: Boolean) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyAutoRetryReconnect] = enabled
        }
    }

    suspend fun setDataSaverOnMetered(enabled: Boolean) {
        context.siteHubDataStore.edit { prefs ->
            prefs[keyDataSaverMetered] = enabled
        }
    }
}
