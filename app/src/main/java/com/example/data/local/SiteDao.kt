package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SiteDao {

    @Query("SELECT * FROM sites ORDER BY sort_order ASC, id ASC")
    fun observeAllSites(): Flow<List<SiteEntity>>

    @Query("SELECT * FROM sites WHERE is_default = 1 ORDER BY sort_order ASC, id ASC LIMIT 1")
    fun observeDefaultSite(): Flow<SiteEntity?>

    @Query("SELECT * FROM sites ORDER BY sort_order ASC, id ASC")
    suspend fun getAllSitesSnapshot(): List<SiteEntity>

    @Query("SELECT * FROM sites WHERE id = :id LIMIT 1")
    suspend fun getSiteById(id: Long): SiteEntity?

    @Query("SELECT * FROM sites WHERE url = :url LIMIT 1")
    suspend fun findByUrl(url: String): SiteEntity?

    @Query("SELECT COUNT(*) FROM sites")
    suspend fun countSites(): Int

    @Query("SELECT COALESCE(MAX(sort_order), -1) FROM sites")
    suspend fun getMaxSortOrder(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSite(site: SiteEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSitesIgnore(sites: List<SiteEntity>): List<Long>

    @Update
    suspend fun updateSite(site: SiteEntity)

    @Query("UPDATE sites SET name = :name, updated_at = :updatedAt WHERE id = :id")
    suspend fun renameSite(id: Long, name: String, updatedAt: Long)

    @Query(
        """
        UPDATE sites
        SET name = :name,
            favicon_url = :faviconUrl,
            favicon_bytes = :faviconBytes,
            updated_at = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateMetadata(
        id: Long,
        name: String,
        faviconUrl: String?,
        faviconBytes: ByteArray?,
        updatedAt: Long
    )

    @Query(
        """
        UPDATE sites
        SET url = :url,
            name = :name,
            category = :category,
            favicon_url = :faviconUrl,
            favicon_bytes = :faviconBytes,
            updated_at = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateSiteDetails(
        id: Long,
        url: String,
        name: String,
        category: String,
        faviconUrl: String?,
        faviconBytes: ByteArray?,
        updatedAt: Long
    )

    @Query("UPDATE sites SET category = :category, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateCategory(id: Long, category: String, updatedAt: Long)

    @Query(
        """
        UPDATE sites
        SET desktop_mode = :desktopMode,
            block_popups = :blockPopups,
            keep_screen_on = :keepScreenOn,
            use_native_player = :useNativePlayer,
            block_ads = :blockAds,
            updated_at = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateSettings(
        id: Long,
        desktopMode: Boolean,
        blockPopups: Boolean,
        keepScreenOn: Boolean,
        useNativePlayer: Boolean,
        blockAds: Boolean,
        updatedAt: Long
    )

    @Query("UPDATE sites SET sort_order = :sortOrder, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateSortOrder(id: Long, sortOrder: Int, updatedAt: Long)

    @Query("UPDATE sites SET is_default = 0")
    suspend fun clearDefaultFlags()

    @Query("UPDATE sites SET is_default = 1, updated_at = :updatedAt WHERE id = :id")
    suspend fun markAsDefault(id: Long, updatedAt: Long)

    @Query("DELETE FROM sites WHERE id = :id")
    suspend fun deleteSiteById(id: Long)

    @Transaction
    suspend fun setDefaultSite(id: Long, updatedAt: Long = System.currentTimeMillis()) {
        clearDefaultFlags()
        markAsDefault(id, updatedAt)
    }

    @Transaction
    suspend fun reorderSites(orderedIds: List<Long>, updatedAt: Long = System.currentTimeMillis()) {
        orderedIds.forEachIndexed { index, siteId ->
            updateSortOrder(siteId, index, updatedAt)
        }
    }

    @Transaction
    suspend fun deleteAndReassignDefault(id: Long, updatedAt: Long = System.currentTimeMillis()) {
        val target = getSiteById(id) ?: return
        deleteSiteById(id)
        if (target.isDefault) {
            val remaining = getAllSitesSnapshot()
            remaining.firstOrNull()?.let { nextDefault ->
                markAsDefault(nextDefault.id, updatedAt)
            }
        }
    }
}
