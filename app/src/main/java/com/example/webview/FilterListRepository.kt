package com.example.webview

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

/**
 * Downloads, caches on disk, and loads community uBlock-style filter lists into [AdTrackerBlocker].
 * Uses AdAway Default, Peter Lowe's Adservers, and uBlock Origin's Badware list.
 */
class FilterListRepository(
    context: Context,
    private val okHttpClient: OkHttpClient
) {

    data class ShieldStatus(
        val ruleCount: Int = 0,
        val lastUpdatedMs: Long = 0L,
        val isUpdating: Boolean = false,
        val lastError: String? = null
    )

    private val shieldDir = File(context.filesDir, "shield").apply { mkdirs() }
    private val blockedFile = File(shieldDir, "blocked_domains.txt")
    private val allowedFile = File(shieldDir, "allowed_domains.txt")
    private val metaFile = File(shieldDir, "meta.txt")

    private val _status = MutableStateFlow(ShieldStatus())
    val status: StateFlow<ShieldStatus> = _status.asStateFlow()

    suspend fun loadCachedLists() = withContext(Dispatchers.IO) {
        if (!blockedFile.exists()) return@withContext
        val blocked = readDomainFile(blockedFile)
        val allowed = readDomainFile(allowedFile)
        val lastUpdated = runCatching { metaFile.readText().trim().toLong() }.getOrDefault(0L)
        if (blocked.isNotEmpty() || allowed.isNotEmpty()) {
            AdTrackerBlocker.updateDynamicRules(blocked, allowed)
            _status.update {
                it.copy(
                    ruleCount = blocked.size + AdTrackerBlocker.builtInRuleCount(),
                    lastUpdatedMs = lastUpdated,
                    lastError = null
                )
            }
        }
    }

    suspend fun refreshIfStale(maxAgeMs: Long = DEFAULT_REFRESH_INTERVAL_MS) {
        val last = _status.value.lastUpdatedMs
        if (last > 0L && (System.currentTimeMillis() - last) < maxAgeMs) return
        updateFilterLists()
    }

    suspend fun updateFilterLists(): Result<Int> = withContext(Dispatchers.IO) {
        _status.update { it.copy(isUpdating = true, lastError = null) }
        val blocked = LinkedHashSet<String>()
        val allowed = LinkedHashSet<String>()
        var succeededCount = 0

        for (source in FILTER_SOURCES) {
            val text = downloadText(source.url)
            if (!text.isNullOrBlank()) {
                FilterListParser.parseInto(text, blocked, allowed)
                succeededCount++
            }
        }

        if (succeededCount == 0 || blocked.isEmpty()) {
            val err = "Could not download filter lists. Check your connection."
            _status.update { it.copy(isUpdating = false, lastError = err) }
            return@withContext Result.failure(IllegalStateException(err))
        }

        // Remove any explicitly allowlisted domain from the blocked set as well
        blocked.removeAll(allowed)

        writeDomainFileAtomic(blockedFile, blocked)
        writeDomainFileAtomic(allowedFile, allowed)
        val now = System.currentTimeMillis()
        writeTextAtomic(metaFile, now.toString())

        AdTrackerBlocker.updateDynamicRules(blocked, allowed)
        val total = blocked.size + AdTrackerBlocker.builtInRuleCount()
        _status.update {
            it.copy(
                ruleCount = total,
                lastUpdatedMs = now,
                isUpdating = false,
                lastError = null
            )
        }
        Result.success(total)
    }

    private fun downloadText(url: String): String? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", WebViewConfigHelper.MOBILE_CHROME_USER_AGENT)
                .get()
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.string()
            }
        }.getOrNull()
    }

    private fun readDomainFile(file: File): Set<String> {
        if (!file.exists()) return emptySet()
        return runCatching {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
        }.getOrDefault(emptySet())
    }

    private fun writeDomainFileAtomic(target: File, domains: Set<String>) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).bufferedWriter(Charsets.UTF_8).use { writer ->
            for (domain in domains) {
                writer.write(domain)
                writer.newLine()
            }
        }
        if (target.exists()) target.delete()
        tmp.renameTo(target)
    }

    private fun writeTextAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (target.exists()) target.delete()
        tmp.renameTo(target)
    }

    private data class FilterSource(val name: String, val url: String)

    companion object {
        private const val DEFAULT_REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L

        private val FILTER_SOURCES = listOf(
            FilterSource(
                name = "Peter Lowe's Ad & Tracking List",
                url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext"
            ),
            FilterSource(
                name = "AdAway Default Hosts",
                url = "https://adaway.org/hosts.txt"
            ),
            FilterSource(
                name = "uBlock Origin Badware",
                url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt"
            )
        )
    }
}
