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

    suspend fun getThemeModeBlocking(): Int = themeMode.first()

    suspend fun getDynamicColorsBlocking(): Boolean = dynamicColorsEnabled.first()

    suspend fun getCloudflareDohEnabledBlocking(): Boolean = cloudflareDohEnabled.first()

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
        }
    }
}
