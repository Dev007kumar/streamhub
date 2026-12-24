package com.example.adblock

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Downloads, verifies, and atomically caches maintained plain-text filter lists over HTTPS.
 * Keeps the previous working cached file if a download fails or fails integrity checks.
 * Never executes downloaded content.
 */
class FilterListManager(
    private val storageDir: File,
    private val okHttpClient: OkHttpClient,
    private val lists: List<FilterListDescriptor> = DEFAULT_LISTS
) {

    private val metaFile = File(storageDir, "lists_meta.json")
    private val _updateState = MutableStateFlow(FilterListUpdateState())
    val updateState: StateFlow<FilterListUpdateState> = _updateState.asStateFlow()

    @Volatile
    private var lastLoadedBundle: FilterRuleParser.ParsedFilterSet = FilterRuleParser.ParsedFilterSet()

    fun getCurrentBundle(): FilterRuleParser.ParsedFilterSet = lastLoadedBundle

    suspend fun loadCachedLists(): FilterRuleParser.ParsedFilterSet = withContext(Dispatchers.IO) {
        if (!storageDir.exists()) storageDir.mkdirs()
        val meta = readMeta()
        val statuses = ArrayList<FilterListStatus>()
        val mergedBlocked = LinkedHashMap<String, FilterRuleParser.DomainRule>()
        val mergedAllowed = LinkedHashSet<String>()
        val mergedPaths = ArrayList<FilterRuleParser.PathRule>()
        val mergedGlobalCosmetic = LinkedHashSet<String>()
        val mergedDomainCosmetic = LinkedHashMap<String, MutableSet<String>>()
        val mergedCosmeticExceptions = LinkedHashMap<String, MutableSet<String>>()

        var newestUpdateMs = meta.optLong("lastRefreshMs", 0L)
        for (descriptor in lists) {
            val file = listFile(descriptor.id)
            val listMeta = meta.optJSONObject(descriptor.id)
            if (file.exists() && file.length() > 0L) {
                val parsed = runCatching {
                    FilterRuleParser.parse(
                        rawText = file.readText(Charsets.UTF_8),
                        sourceName = descriptor.id,
                        defaultCategory = descriptor.defaultCategory
                    )
                }.getOrNull()
                if (parsed != null) {
                    mergeInto(
                        parsed,
                        mergedBlocked,
                        mergedAllowed,
                        mergedPaths,
                        mergedGlobalCosmetic,
                        mergedDomainCosmetic,
                        mergedCosmeticExceptions
                    )
                    val updatedAt = listMeta?.optLong("updatedMs", file.lastModified()) ?: file.lastModified()
                    if (updatedAt > newestUpdateMs) newestUpdateMs = updatedAt
                    statuses.add(
                        FilterListStatus(
                            id = descriptor.id,
                            name = descriptor.name,
                            url = descriptor.url,
                            enabled = true,
                            ruleCount = parsed.ruleCount,
                            lastUpdatedMs = updatedAt,
                            sha256 = listMeta?.optString("sha256").orEmpty()
                        )
                    )
                    continue
                }
            }
            statuses.add(
                FilterListStatus(
                    id = descriptor.id,
                    name = descriptor.name,
                    url = descriptor.url,
                    enabled = true,
                    ruleCount = 0,
                    lastUpdatedMs = 0L,
                    sha256 = "",
                    lastError = listMeta?.optString("lastError")?.takeIf { it.isNotBlank() }
                )
            )
        }

        val bundle = FilterRuleParser.ParsedFilterSet(
            blockedDomains = mergedBlocked,
            allowedDomains = mergedAllowed,
            pathRules = mergedPaths.take(MAX_TOTAL_PATH_RULES),
            globalCosmeticSelectors = mergedGlobalCosmetic,
            domainCosmeticSelectors = mergedDomainCosmetic,
            cosmeticExceptions = mergedCosmeticExceptions,
            ruleCount = mergedBlocked.size + mergedPaths.size.coerceAtMost(MAX_TOTAL_PATH_RULES) + mergedGlobalCosmetic.size
        )
        lastLoadedBundle = bundle
        _updateState.value = FilterListUpdateState(
            isUpdating = false,
            lastRefreshMs = newestUpdateMs,
            totalRuleCount = bundle.ruleCount,
            statuses = statuses
        )
        bundle
    }

    suspend fun refreshIfStale(maxAgeMs: Long = REFRESH_INTERVAL_MS): Boolean = withContext(Dispatchers.IO) {
        val lastMs = _updateState.value.lastRefreshMs
        val now = System.currentTimeMillis()
        if (lastMs == 0L || now - lastMs >= maxAgeMs) {
            refreshAll()
            true
        } else {
            false
        }
    }

    suspend fun refreshAll(): FilterListUpdateState = withContext(Dispatchers.IO) {
        if (!storageDir.exists()) storageDir.mkdirs()
        _updateState.value = _updateState.value.copy(isUpdating = true, lastError = null)
        val meta = readMeta()
        val now = System.currentTimeMillis()
        var anyError: String? = null
        var anySuccess = false

        for (descriptor in lists) {
            val result = downloadAndVerify(descriptor)
            val entry = meta.optJSONObject(descriptor.id) ?: JSONObject()
            if (result.isSuccess) {
                val (text, hash, ruleCount) = result.getOrThrow()
                atomicWrite(listFile(descriptor.id), text)
                entry.put("updatedMs", now)
                entry.put("sha256", hash)
                entry.put("ruleCount", ruleCount)
                entry.remove("lastError")
                anySuccess = true
            } else {
                val err = result.exceptionOrNull()?.message ?: "Update failed"
                entry.put("lastError", err)
                anyError = err
            }
            meta.put(descriptor.id, entry)
        }
        if (anySuccess) {
            meta.put("lastRefreshMs", now)
        }
        writeMeta(meta)
        loadCachedLists()
        val finalState = _updateState.value.copy(
            isUpdating = false,
            lastError = if (anySuccess) null else anyError
        )
        _updateState.value = finalState
        finalState
    }

    internal fun validateDownloadedContent(
        rawText: String,
        descriptor: FilterListDescriptor,
        minRules: Int = MIN_VALID_RULES
    ): Result<Triple<String, String, Int>> {
        if (!descriptor.url.startsWith("https://", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Filter list URL must use HTTPS"))
        }
        if (rawText.length < MIN_PAYLOAD_BYTES || rawText.length > MAX_PAYLOAD_BYTES) {
            return Result.failure(IllegalStateException("Unexpected filter list size (${rawText.length} bytes)"))
        }
        val head = rawText.take(256).lowercase()
        if (head.contains("<!doctype html") || head.contains("<html")) {
            return Result.failure(IllegalStateException("Received HTML page instead of filter rules"))
        }
        val parsed = FilterRuleParser.parse(rawText, descriptor.id, descriptor.defaultCategory)
        if (parsed.ruleCount < minRules) {
            return Result.failure(IllegalStateException("Too few valid rules (${parsed.ruleCount})"))
        }
        return Result.success(Triple(rawText, sha256Hex(rawText), parsed.ruleCount))
    }

    private fun downloadAndVerify(descriptor: FilterListDescriptor): Result<Triple<String, String, Int>> {
        if (!descriptor.url.startsWith("https://", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("HTTPS required for ${descriptor.name}"))
        }
        return runCatching {
            val request = Request.Builder()
                .url(descriptor.url)
                .header("User-Agent", "StreamHub-Shield/1.0")
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("HTTP ${response.code} for ${descriptor.name}")
                }
                val body = response.body?.string()
                    ?: throw IllegalStateException("Empty body for ${descriptor.name}")
                validateDownloadedContent(body, descriptor).getOrThrow()
            }
        }
    }

    private fun atomicWrite(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val backup = File(target.parentFile, "${target.name}.bak")
        tmp.writeText(content, Charsets.UTF_8)
        if (target.exists()) {
            target.copyTo(backup, overwrite = true)
            target.delete()
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
            if (!target.exists() && backup.exists()) {
                backup.copyTo(target, overwrite = true)
            }
        }
    }

    private fun listFile(id: String): File = File(storageDir, "$id.txt")

    private fun readMeta(): JSONObject {
        if (!metaFile.exists()) return JSONObject()
        return runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
    }

    private fun writeMeta(meta: JSONObject) {
        runCatching { atomicWrite(metaFile, meta.toString()) }
    }

    private fun mergeInto(
        src: FilterRuleParser.ParsedFilterSet,
        blocked: MutableMap<String, FilterRuleParser.DomainRule>,
        allowed: MutableSet<String>,
        paths: MutableList<FilterRuleParser.PathRule>,
        globalCosmetic: MutableSet<String>,
        domainCosmetic: MutableMap<String, MutableSet<String>>,
        cosmeticExceptions: MutableMap<String, MutableSet<String>>
    ) {
        blocked.putAll(src.blockedDomains)
        allowed.addAll(src.allowedDomains)
        if (paths.size < MAX_TOTAL_PATH_RULES) {
            paths.addAll(src.pathRules.take(MAX_TOTAL_PATH_RULES - paths.size))
        }
        if (globalCosmetic.size < MAX_GLOBAL_COSMETIC) {
            globalCosmetic.addAll(src.globalCosmeticSelectors.take(MAX_GLOBAL_COSMETIC - globalCosmetic.size))
        }
        src.domainCosmeticSelectors.forEach { (domain, selectors) ->
            domainCosmetic.getOrPut(domain) { LinkedHashSet() }.addAll(selectors)
        }
        src.cosmeticExceptions.forEach { (domain, selectors) ->
            cosmeticExceptions.getOrPut(domain) { LinkedHashSet() }.addAll(selectors)
        }
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val REFRESH_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L
        private const val MIN_PAYLOAD_BYTES = 200
        private const val MAX_PAYLOAD_BYTES = 18 * 1024 * 1024
        private const val MIN_VALID_RULES = 10
        private const val MAX_TOTAL_PATH_RULES = 2_500
        private const val MAX_GLOBAL_COSMETIC = 500

        val DEFAULT_LISTS: List<FilterListDescriptor> = listOf(
            FilterListDescriptor(
                id = "peterlowe",
                name = "Peter Lowe's Ad & Tracking Servers",
                url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
                defaultCategory = BlockCategory.ADS,
                licenseNote = "Public hosts list by Peter Lowe"
            ),
            FilterListDescriptor(
                id = "easylist",
                name = "EasyList",
                url = "https://easylist.to/easylist/easylist.txt",
                defaultCategory = BlockCategory.ADS,
                licenseNote = "EasyList (CC BY-SA 3.0 / GPLv3)"
            ),
            FilterListDescriptor(
                id = "easyprivacy",
                name = "EasyPrivacy",
                url = "https://easylist.to/easylist/easyprivacy.txt",
                defaultCategory = BlockCategory.TRACKERS,
                licenseNote = "EasyPrivacy (CC BY-SA 3.0 / GPLv3)"
            ),
            FilterListDescriptor(
                id = "adguard_tracking",
                name = "AdGuard Tracking Protection",
                url = "https://filters.adtidy.org/extension/ublock/filters/3.txt",
                defaultCategory = BlockCategory.TRACKERS,
                licenseNote = "AdGuard Filters (GPLv3)"
            ),
            FilterListDescriptor(
                id = "ublock_badware",
                name = "uBlock Origin Badware Risks",
                url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt",
                defaultCategory = BlockCategory.MALWARE,
                licenseNote = "uAssets (GPLv3)"
            )
        )
    }
}
