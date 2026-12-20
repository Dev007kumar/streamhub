package com.example.player

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import java.security.MessageDigest

private val Context.playbackPositionsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sitehub_playback_positions"
)

/**
 * Remembers playback position per media URI/file so users resume right where they left off.
 * Automatically clears saved progress once playback reaches 95% or more.
 */
class PlaybackPositionStore(private val context: Context) {

    suspend fun getSavedPosition(mediaId: String): Long {
        if (mediaId.isBlank()) return 0L
        val key = keyFor(mediaId)
        return context.playbackPositionsDataStore.data.first()[key] ?: 0L
    }

    suspend fun savePosition(mediaId: String, positionMs: Long, durationMs: Long) {
        if (mediaId.isBlank()) return
        val key = keyFor(mediaId)
        context.playbackPositionsDataStore.edit { prefs ->
            if (durationMs > 0L && positionMs >= (durationMs * 0.95f).toLong()) {
                prefs.remove(key)
            } else if (positionMs > 2_000L) {
                prefs[key] = positionMs
            }
        }
    }

    suspend fun clearPosition(mediaId: String) {
        if (mediaId.isBlank()) return
        val key = keyFor(mediaId)
        context.playbackPositionsDataStore.edit { prefs ->
            prefs.remove(key)
        }
    }

    private fun keyFor(mediaId: String): Preferences.Key<Long> {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(mediaId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return longPreferencesKey("pos_$digest")
    }
}
