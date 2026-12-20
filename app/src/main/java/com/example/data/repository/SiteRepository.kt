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
    private val metadataFetcher: SiteMetadataFetcher,
    private val isValidImageBytes: (ByteArray?) -> Boolean = { bytes ->
        com.example.util.FaviconDecoder.decode(bytes) != null
    },
    private val fallbackFaviconFetcher: suspend (siteUrl: String, faviconUrl: String?) -> Pair<String?, ByteArray>? =
        { siteUrl, faviconUrl -> metadataFetcher.fetchBestFavicon(siteUrl, faviconUrl) },
    private val onInvalidateCache: (siteUrl: String, faviconUrl: String?) -> Unit =
        { siteUrl, faviconUrl -> com.example.util.FaviconDecoder.invalidate(siteUrl, faviconUrl) }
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
                    blockAds = true,
                    category = "Video",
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
                    blockAds = true,
                    category = "Music",
                    createdAt = now + 1,
                    updatedAt = now + 1
                )
            )
            siteDao.insertSitesIgnore(defaults)
        }
        appPreferences.markDefaultsSeeded()
    }

    /**
     * Lazily fetches favicons & page titles for sites that are missing an icon or have
     * previously cached undecodable/corrupt bytes. Falls back to resolving [SiteEntity.faviconUrl]
     * and standard favicon fallback hosts even when the root HTML fetch fails.
     */
    suspend fun hydrateMissingMetadata() {
        val current = siteDao.getAllSitesSnapshot()
        current.filter { !hasValidBytes(it.faviconBytes) }.forEach { entity ->
            val fetched = metadataFetcher.verifyAndFetch(entity.url).getOrNull()
            val baseUrl = fetched?.finalUrl ?: entity.url
            val resolvedExistingUrl = resolveStoredIconUrl(entity.url, entity.faviconUrl)
            val resolvedFetchedUrl = resolveStoredIconUrl(baseUrl, fetched?.faviconUrl)
            val validFetchedBytes = fetched?.faviconBytes?.takeIf { isValidImageBytes(it) }

            val fallbackResult = if (validFetchedBytes == null) {
                fallbackFaviconFetcher(baseUrl, resolvedFetchedUrl ?: resolvedExistingUrl)
                    ?.takeIf { isValidImageBytes(it.second) }
            } else {
                null
            }

            val updatedBytes = validFetchedBytes ?: fallbackResult?.second
            val updatedFaviconUrl = resolveStoredIconUrl(baseUrl, fallbackResult?.first)
                ?: resolvedFetchedUrl
                ?: resolvedExistingUrl

            val updatedName = if (fetched != null && (
                entity.name.equals(UrlUtils.fallbackName(entity.url), true) ||
                    entity.name == "Vumeto" ||
                    entity.name == "Ak1ra Music"
                )
            ) {
                fetched.title.ifBlank { entity.name }
            } else {
                entity.name
            }

            val hadCorruptBytes = entity.faviconBytes != null
            val changed = updatedBytes != null ||
                updatedName != entity.name ||
                updatedFaviconUrl != entity.faviconUrl ||
                hadCorruptBytes

            if (changed) {
                siteDao.updateMetadata(
                    id = entity.id,
                    name = updatedName,
                    faviconUrl = updatedFaviconUrl,
                    faviconBytes = updatedBytes,
                    updatedAt = System.currentTimeMillis()
                )
            }
        }
    }

    /**
     * Saves a valid favicon bitmap captured from WebView or adapter fallback resolution when the
     * site currently has no valid icon bytes. Rejects empty or undecodable payloads.
     */
    suspend fun saveFaviconIfMissingOrBroken(
        siteId: Long,
        pngBytes: ByteArray,
        resolvedFaviconUrl: String? = null
    ) {
        if (!hasValidBytes(pngBytes)) return
        val entity = siteDao.getSiteById(siteId) ?: return
        if (hasValidBytes(entity.faviconBytes)) return

        val normalizedUrl = resolveStoredIconUrl(entity.url, resolvedFaviconUrl)
            ?: resolveStoredIconUrl(entity.url, entity.faviconUrl)

        siteDao.updateMetadata(
            id = entity.id,
            name = entity.name,
            faviconUrl = normalizedUrl,
            faviconBytes = pngBytes,
            updatedAt = System.currentTimeMillis()
        )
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

        val resolvedFetchedUrl = resolveStoredIconUrl(fetched.finalUrl, fetched.faviconUrl)
        val validFetchedBytes = fetched.faviconBytes?.takeIf { hasValidBytes(it) }
        val fallbackResult = if (validFetchedBytes == null) {
            fallbackFaviconFetcher(fetched.finalUrl, resolvedFetchedUrl)
                ?.takeIf { hasValidBytes(it.second) }
        } else {
            null
        }
        val finalFaviconBytes = validFetchedBytes ?: fallbackResult?.second
        val finalFaviconUrl = resolveStoredIconUrl(fetched.finalUrl, fallbackResult?.first)
            ?: resolvedFetchedUrl

        val now = System.currentTimeMillis()
        val nextOrder = siteDao.getMaxSortOrder() + 1
        val isFirstSite = siteDao.countSites() == 0

        val entity = SiteEntity(
            name = fetched.title.ifBlank { UrlUtils.fallbackName(fetched.finalUrl) },
            url = fetched.finalUrl,
            faviconUrl = finalFaviconUrl,
            faviconBytes = finalFaviconBytes,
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

        onInvalidateCache(entity.url, entity.faviconUrl)

        val fetched = metadataFetcher.verifyAndFetch(entity.url, bypassCache = true)
            .getOrElse { error -> return Result.failure(error) }

        val updatedAt = System.currentTimeMillis()
        val updatedName = fetched.title.ifBlank { entity.name }
        val resolvedFetchedUrl = resolveStoredIconUrl(fetched.finalUrl, fetched.faviconUrl)
        val resolvedExistingUrl = resolveStoredIconUrl(entity.url, entity.faviconUrl)
        val validFetchedBytes = fetched.faviconBytes?.takeIf { hasValidBytes(it) }
        val validExistingBytes = entity.faviconBytes?.takeIf { hasValidBytes(it) }

        val fallbackResult = if (validFetchedBytes == null) {
            fallbackFaviconFetcher(fetched.finalUrl, resolvedFetchedUrl ?: resolvedExistingUrl)
                ?.takeIf { hasValidBytes(it.second) }
        } else {
            null
        }

        val updatedFaviconBytes = validFetchedBytes ?: fallbackResult?.second ?: validExistingBytes
        val updatedFaviconUrl = resolveStoredIconUrl(fetched.finalUrl, fallbackResult?.first)
            ?: resolvedFetchedUrl
            ?: resolvedExistingUrl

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

    /**
     * Edits a site's display name, URL, and category. If the URL changes, it is normalized,
     * duplicate-checked against other sites, old favicon cache is invalidated, and metadata
     * is re-fetched when reachable.
     */
    suspend fun updateSiteDetails(
        siteId: Long,
        newName: String,
        newUrl: String,
        newCategory: String
    ): Result<Site> {
        val existing = siteDao.getSiteById(siteId)
            ?: return Result.failure(IllegalStateException("Site no longer exists."))

        val trimmedName = newName.trim()
        if (trimmedName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Site name cannot be empty."))
        }

        val normalizedResult = UrlUtils.normalize(newUrl)
        if (normalizedResult is UrlUtils.NormalizationResult.Error) {
            return Result.failure(IllegalArgumentException(normalizedResult.message))
        }
        val normalizedUrl = (normalizedResult as UrlUtils.NormalizationResult.Success).url
        val sanitizedCategory = newCategory.trim().take(32)

        val urlChanged = UrlUtils.canonicalKey(existing.url) != UrlUtils.canonicalKey(normalizedUrl)
        if (urlChanged) {
            val duplicate = siteDao.getAllSitesSnapshot().firstOrNull {
                it.id != siteId && UrlUtils.canonicalKey(it.url) == UrlUtils.canonicalKey(normalizedUrl)
            }
            if (duplicate != null) {
                return Result.failure(IllegalStateException("\"${duplicate.name}\" already uses this URL."))
            }
        }

        var finalUrl = normalizedUrl
        var finalFaviconUrl = existing.faviconUrl
        var finalFaviconBytes = existing.faviconBytes?.takeIf { hasValidBytes(it) }

        if (urlChanged) {
            onInvalidateCache(existing.url, existing.faviconUrl)
            val fetched = metadataFetcher.verifyAndFetch(normalizedUrl, bypassCache = true).getOrNull()
            if (fetched != null) {
                finalUrl = fetched.finalUrl
                val resolvedFetchedUrl = resolveStoredIconUrl(finalUrl, fetched.faviconUrl)
                val validFetchedBytes = fetched.faviconBytes?.takeIf { hasValidBytes(it) }
                val fallback = if (validFetchedBytes == null) {
                    fallbackFaviconFetcher(finalUrl, resolvedFetchedUrl)
                        ?.takeIf { hasValidBytes(it.second) }
                } else {
                    null
                }
                finalFaviconBytes = validFetchedBytes ?: fallback?.second
                finalFaviconUrl = resolveStoredIconUrl(finalUrl, fallback?.first) ?: resolvedFetchedUrl
            } else {
                finalFaviconBytes = null
                finalFaviconUrl = null
            }
        }

        val now = System.currentTimeMillis()
        siteDao.updateSiteDetails(
            id = siteId,
            url = finalUrl,
            name = trimmedName,
            category = sanitizedCategory,
            faviconUrl = finalFaviconUrl,
            faviconBytes = finalFaviconBytes,
            updatedAt = now
        )
        return Result.success(
            existing.copy(
                url = finalUrl,
                name = trimmedName,
                category = sanitizedCategory,
                faviconUrl = finalFaviconUrl,
                faviconBytes = finalFaviconBytes,
                updatedAt = now
            ).toDomain()
        )
    }

    suspend fun refreshAllSitesMetadata(): BulkRefreshSummary {
        val all = siteDao.getAllSitesSnapshot()
        var refreshed = 0
        var failed = 0
        for (entity in all) {
            val result = refreshSiteMetadata(entity.id)
            if (result.isSuccess) refreshed++ else failed++
        }
        return BulkRefreshSummary(refreshedCount = refreshed, failedCount = failed)
    }

    suspend fun updateSiteSettings(siteId: Long, settings: SiteSettings) {
        siteDao.updateSettings(
            id = siteId,
            desktopMode = settings.desktopMode,
            blockPopups = settings.blockPopups,
            keepScreenOn = settings.keepScreenOn,
            useNativePlayer = settings.useNativePlayer,
            blockAds = settings.blockAds,
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun deleteSite(siteId: Long) {
        val existing = siteDao.getSiteById(siteId)
        siteDao.deleteAndReassignDefault(siteId)
        if (existing != null) {
            onInvalidateCache(existing.url, existing.faviconUrl)
        }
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
            val resolvedFaviconUrl = UrlUtils.resolveIconUrl(site.url, site.faviconUrl)
            val validatedBytes = site.faviconBytes?.takeIf { hasValidBytes(it) }
            val entity = SiteEntity(
                name = site.name,
                url = site.url,
                faviconUrl = resolvedFaviconUrl,
                faviconBytes = validatedBytes,
                sortOrder = nextOrder++,
                isDefault = false,
                desktopMode = site.settings.desktopMode,
                blockPopups = site.settings.blockPopups,
                keepScreenOn = site.settings.keepScreenOn,
                useNativePlayer = site.settings.useNativePlayer,
                blockAds = site.settings.blockAds,
                category = site.category,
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

    private fun hasValidBytes(bytes: ByteArray?): Boolean =
        bytes != null && bytes.isNotEmpty() && isValidImageBytes(bytes)

    private fun resolveStoredIconUrl(baseUrl: String, candidate: String?): String? {
        val resolved = UrlUtils.resolveIconUrl(baseUrl, candidate) ?: return null
        return resolved.takeUnless { it.startsWith("data:", ignoreCase = true) }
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

    data class BulkRefreshSummary(
        val refreshedCount: Int,
        val failedCount: Int
    )
}
