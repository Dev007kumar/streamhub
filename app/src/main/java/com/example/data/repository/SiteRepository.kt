package com.example.data.repository

import com.example.data.local.AppPreferences
import com.example.data.local.SiteDao
import com.example.data.local.SiteEntity
import com.example.data.local.SiteJsonSerializer
import com.example.data.model.Site
import com.example.data.model.SiteSettings
import com.example.data.network.SiteMetadataFetcher
import com.example.util.UrlUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class SiteRepository(
    private val siteDao: SiteDao,
    private val appPreferences: AppPreferences,
    private val metadataFetcher: SiteMetadataFetcher
) {

    val sitesFlow: Flow<List<Site>> = siteDao.observeAllSites()
        .map { entities -> entities.map { it.toDomain() } }

    val defaultSiteFlow: Flow<Site?> = siteDao.observeDefaultSite()
        .map { entity -> entity?.toDomain() }

    /**
     * Pre-adds the two starter sites exactly once on first launch.
     */
    suspend fun ensureDefaultSitesSeeded() {
        if (appPreferences.hasSeededDefaults()) return
        if (siteDao.countSites() == 0) {
            val now = System.currentTimeMillis()
            val defaults = listOf(
                SiteEntity(
                    name = "Vumeto",
                    url = "https://vumeto.live/",
                    sortOrder = 0,
                    isDefault = true,
                    desktopMode = false,
                    blockPopups = true,
                    keepScreenOn = true,
                    useNativePlayer = false,
                    createdAt = now,
                    updatedAt = now
                ),
                SiteEntity(
                    name = "Ak1ra Music",
                    url = "https://music.ak1ra.de5.net/",
                    sortOrder = 1,
                    isDefault = false,
                    desktopMode = false,
                    blockPopups = true,
                    keepScreenOn = false,
                    useNativePlayer = false,
                    createdAt = now + 1,
                    updatedAt = now + 1
                )
            )
            siteDao.insertSitesIgnore(defaults)
        }
        appPreferences.markDefaultsSeeded()
    }

    /**
     * Lazily fetches favicons & page titles for seeded sites that don't have one yet.
     */
    suspend fun hydrateMissingMetadata() {
        val current = siteDao.getAllSitesSnapshot()
        current.filter { it.faviconBytes == null || it.faviconBytes.isEmpty() }.forEach { entity ->
            val fetched = metadataFetcher.verifyAndFetch(entity.url).getOrNull() ?: return@forEach
            val updatedName = if (entity.name.equals(UrlUtils.fallbackName(entity.url), true) ||
                entity.name == "Vumeto" ||
                entity.name == "Ak1ra Music"
            ) {
                fetched.title.ifBlank { entity.name }
            } else {
                entity.name
            }
            siteDao.updateMetadata(
                id = entity.id,
                name = updatedName,
                faviconUrl = fetched.faviconUrl,
                faviconBytes = fetched.faviconBytes,
                updatedAt = System.currentTimeMillis()
            )
        }
    }

    suspend fun addSiteFromUrl(rawUrl: String): Result<Site> {
        val normalizedResult = UrlUtils.normalize(rawUrl)
        if (normalizedResult is UrlUtils.NormalizationResult.Error) {
            return Result.failure(IllegalArgumentException(normalizedResult.message))
        }
        val normalizedUrl = (normalizedResult as UrlUtils.NormalizationResult.Success).url

        val existing = findDuplicate(normalizedUrl)
        if (existing != null) {
            return Result.failure(IllegalStateException("\"${existing.name}\" is already saved."))
        }

        val fetched = metadataFetcher.verifyAndFetch(normalizedUrl)
            .getOrElse { error -> return Result.failure(error) }

        val duplicateAfterRedirect = findDuplicate(fetched.finalUrl)
        if (duplicateAfterRedirect != null) {
            return Result.failure(IllegalStateException("\"${duplicateAfterRedirect.name}\" is already saved."))
        }

        val now = System.currentTimeMillis()
        val nextOrder = siteDao.getMaxSortOrder() + 1
        val isFirstSite = siteDao.countSites() == 0

        val entity = SiteEntity(
            name = fetched.title.ifBlank { UrlUtils.fallbackName(fetched.finalUrl) },
            url = fetched.finalUrl,
            faviconUrl = fetched.faviconUrl,
            faviconBytes = fetched.faviconBytes,
            sortOrder = nextOrder,
            isDefault = isFirstSite,
            desktopMode = false,
            blockPopups = true,
            keepScreenOn = false,
            useNativePlayer = false,
            createdAt = now,
            updatedAt = now
        )

        val insertedId = siteDao.insertSite(entity)
        return Result.success(entity.copy(id = insertedId).toDomain())
    }

    suspend fun refreshSiteMetadata(siteId: Long): Result<Site> {
        val entity = siteDao.getSiteById(siteId)
            ?: return Result.failure(IllegalStateException("Site no longer exists."))

        val fetched = metadataFetcher.verifyAndFetch(entity.url)
            .getOrElse { error -> return Result.failure(error) }

        val updatedAt = System.currentTimeMillis()
        val updatedName = fetched.title.ifBlank { entity.name }
        val updatedFaviconBytes = fetched.faviconBytes ?: entity.faviconBytes
        val updatedFaviconUrl = fetched.faviconUrl ?: entity.faviconUrl

        siteDao.updateMetadata(
            id = entity.id,
            name = updatedName,
            faviconUrl = updatedFaviconUrl,
            faviconBytes = updatedFaviconBytes,
            updatedAt = updatedAt
        )

        return Result.success(
            entity.copy(
                name = updatedName,
                faviconUrl = updatedFaviconUrl,
                faviconBytes = updatedFaviconBytes,
                updatedAt = updatedAt
            ).toDomain()
        )
    }

    suspend fun renameSite(siteId: Long, newName: String): Result<Unit> {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Site name cannot be empty."))
        }
        siteDao.renameSite(siteId, trimmed, System.currentTimeMillis())
        return Result.success(Unit)
    }

    suspend fun updateSiteSettings(siteId: Long, settings: SiteSettings) {
        siteDao.updateSettings(
            id = siteId,
            desktopMode = settings.desktopMode,
            blockPopups = settings.blockPopups,
            keepScreenOn = settings.keepScreenOn,
            useNativePlayer = settings.useNativePlayer,
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun deleteSite(siteId: Long) {
        siteDao.deleteAndReassignDefault(siteId)
    }

    suspend fun setDefaultSite(siteId: Long) {
        siteDao.setDefaultSite(siteId)
    }

    suspend fun reorderSites(orderedSiteIds: List<Long>) {
        siteDao.reorderSites(orderedSiteIds)
    }

    suspend fun exportSitesToJson(): String {
        val allSites = siteDao.getAllSitesSnapshot().map { it.toDomain() }
        return SiteJsonSerializer.exportToJson(allSites)
    }

    suspend fun importSitesFromJson(rawJson: String): Result<ImportSummary> {
        val parsed = SiteJsonSerializer.importFromJson(rawJson)
            .getOrElse { error -> return Result.failure(error) }

        val existingKeys = siteDao.getAllSitesSnapshot()
            .map { UrlUtils.canonicalKey(it.url) }
            .toMutableSet()

        var nextOrder = siteDao.getMaxSortOrder() + 1
        var addedCount = 0
        var duplicateCount = 0
        var defaultSiteIdToApply: Long? = null
        val hasDefaultAlready = siteDao.getAllSitesSnapshot().any { it.isDefault }
        val now = System.currentTimeMillis()

        parsed.sites.forEach { site ->
            val key = UrlUtils.canonicalKey(site.url)
            if (existingKeys.contains(key)) {
                duplicateCount++
                return@forEach
            }
            existingKeys.add(key)

            val shouldMarkDefault = !hasDefaultAlready && addedCount == 0 || site.isDefault
            val entity = SiteEntity(
                name = site.name,
                url = site.url,
                faviconUrl = site.faviconUrl,
                faviconBytes = site.faviconBytes,
                sortOrder = nextOrder++,
                isDefault = false,
                desktopMode = site.settings.desktopMode,
                blockPopups = site.settings.blockPopups,
                keepScreenOn = site.settings.keepScreenOn,
                useNativePlayer = site.settings.useNativePlayer,
                createdAt = now,
                updatedAt = now
            )
            val id = siteDao.insertSite(entity)
            if (shouldMarkDefault && defaultSiteIdToApply == null) {
                defaultSiteIdToApply = id
            }
            addedCount++
        }

        defaultSiteIdToApply?.let { siteDao.setDefaultSite(it) }

        return Result.success(
            ImportSummary(
                addedCount = addedCount,
                duplicateCount = duplicateCount,
                skippedInvalidCount = parsed.skippedEntries
            )
        )
    }

    private suspend fun findDuplicate(candidateUrl: String): SiteEntity? {
        val direct = siteDao.findByUrl(candidateUrl)
        if (direct != null) return direct
        val key = UrlUtils.canonicalKey(candidateUrl)
        return siteDao.getAllSitesSnapshot().firstOrNull { UrlUtils.canonicalKey(it.url) == key }
    }

    data class ImportSummary(
        val addedCount: Int,
        val duplicateCount: Int,
        val skippedInvalidCount: Int
    )
}
