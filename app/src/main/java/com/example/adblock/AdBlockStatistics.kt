package com.example.adblock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks real ad/tracker/pop-up/redirect/video-ad block events with estimated data saved.
 * Never stores browsing history and never fabricates statistics.
 */
class AdBlockStatistics(
    private val storageDir: File
) {

    private val statsFile = File(storageDir, "stats.json")
    private val lock = Any()

    private val adsCount = AtomicLong(0L)
    private val trackersCount = AtomicLong(0L)
    private val popupsCount = AtomicLong(0L)
    private val redirectsCount = AtomicLong(0L)
    private val videoAdsCount = AtomicLong(0L)
    private val malwareCount = AtomicLong(0L)
    private val fingerprintCount = AtomicLong(0L)
    private val estimatedBytes = AtomicLong(0L)

    private val perSiteStats = ConcurrentHashMap<String, AdBlockSiteStats>()
    private val perBlockedDomain = ConcurrentHashMap<String, AtomicLong>()
    private val dailyCounts = ConcurrentHashMap<String, AtomicLong>()

    private val _snapshotFlow = MutableStateFlow(AdBlockStatsSnapshot(todayKey = currentDayKey()))
    val snapshotFlow: StateFlow<AdBlockStatsSnapshot> = _snapshotFlow.asStateFlow()

    @Volatile
    private var lastPersistMs: Long = 0L

    fun load() {
        synchronized(lock) {
            if (!statsFile.exists()) return
            runCatching {
                val json = JSONObject(statsFile.readText(Charsets.UTF_8))
                adsCount.set(json.optLong("ads", 0L))
                trackersCount.set(json.optLong("trackers", 0L))
                popupsCount.set(json.optLong("popups", 0L))
                redirectsCount.set(json.optLong("redirects", 0L))
                videoAdsCount.set(json.optLong("videoAds", 0L))
                malwareCount.set(json.optLong("malware", 0L))
                fingerprintCount.set(json.optLong("fingerprint", 0L))
                estimatedBytes.set(json.optLong("bytes", 0L))

                perSiteStats.clear()
                json.optJSONObject("perSite")?.let { obj ->
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val host = keys.next()
                        val o = obj.optJSONObject(host) ?: continue
                        perSiteStats[host] = AdBlockSiteStats(
                            adsBlocked = o.optLong("ads", 0L),
                            trackersBlocked = o.optLong("trackers", 0L),
                            popupsBlocked = o.optLong("popups", 0L),
                            redirectsBlocked = o.optLong("redirects", 0L),
                            videoAdsBlocked = o.optLong("videoAds", 0L),
                            malwareBlocked = o.optLong("malware", 0L),
                            estimatedBytesSaved = o.optLong("bytes", 0L)
                        )
                    }
                }

                perBlockedDomain.clear()
                json.optJSONObject("domains")?.let { obj ->
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val d = keys.next()
                        perBlockedDomain[d] = AtomicLong(obj.optLong(d, 0L))
                    }
                }

                dailyCounts.clear()
                json.optJSONObject("daily")?.let { obj ->
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val day = keys.next()
                        dailyCounts[day] = AtomicLong(obj.optLong(day, 0L))
                    }
                }
                publishSnapshot()
            }
        }
    }

    fun record(
        category: BlockCategory,
        siteHost: String?,
        blockedDomain: String?,
        bytesSaved: Long
    ) {
        val safeBytes = bytesSaved.coerceAtLeast(0L)
        when (category) {
            BlockCategory.ADS, BlockCategory.COSMETIC -> adsCount.incrementAndGet()
            BlockCategory.TRACKERS -> trackersCount.incrementAndGet()
            BlockCategory.POPUPS -> popupsCount.incrementAndGet()
            BlockCategory.REDIRECTS -> redirectsCount.incrementAndGet()
            BlockCategory.VIDEO_ADS -> videoAdsCount.incrementAndGet()
            BlockCategory.MALWARE -> malwareCount.incrementAndGet()
            BlockCategory.FINGERPRINT -> fingerprintCount.incrementAndGet()
        }
        if (safeBytes > 0L) {
            estimatedBytes.addAndGet(safeBytes)
        }

        val normSite = AdBlockHostUtils.normalizeHost(siteHost)
        if (normSite != null && perSiteStats.size < MAX_TRACKED_SITES || (normSite != null && perSiteStats.containsKey(normSite))) {
            perSiteStats.compute(normSite) { _, prev ->
                val cur = prev ?: AdBlockSiteStats()
                when (category) {
                    BlockCategory.ADS, BlockCategory.COSMETIC -> cur.copy(
                        adsBlocked = cur.adsBlocked + 1L,
                        estimatedBytesSaved = cur.estimatedBytesSaved + safeBytes
                    )
                    BlockCategory.TRACKERS, BlockCategory.FINGERPRINT -> cur.copy(
                        trackersBlocked = cur.trackersBlocked + 1L,
                        estimatedBytesSaved = cur.estimatedBytesSaved + safeBytes
                    )
                    BlockCategory.POPUPS -> cur.copy(
                        popupsBlocked = cur.popupsBlocked + 1L,
                        estimatedBytesSaved = cur.estimatedBytesSaved + safeBytes
                    )
                    BlockCategory.REDIRECTS -> cur.copy(
                        redirectsBlocked = cur.redirectsBlocked + 1L,
                        estimatedBytesSaved = cur.estimatedBytesSaved + safeBytes
                    )
                    BlockCategory.VIDEO_ADS -> cur.copy(
                        videoAdsBlocked = cur.videoAdsBlocked + 1L,
                        estimatedBytesSaved = cur.estimatedBytesSaved + safeBytes
                    )
                    BlockCategory.MALWARE -> cur.copy(
                        malwareBlocked = cur.malwareBlocked + 1L,
                        estimatedBytesSaved = cur.estimatedBytesSaved + safeBytes
                    )
                }
            }
        }

        val normBlocked = AdBlockHostUtils.normalizeHost(blockedDomain)
        if (normBlocked != null && (perBlockedDomain.size < MAX_TRACKED_DOMAINS || perBlockedDomain.containsKey(normBlocked))) {
            perBlockedDomain.computeIfAbsent(normBlocked) { AtomicLong(0L) }.incrementAndGet()
        }

        val today = currentDayKey()
        dailyCounts.computeIfAbsent(today) { AtomicLong(0L) }.incrementAndGet()
        pruneOldDaysLocked()

        publishSnapshot()
        val now = System.currentTimeMillis()
        if (now - lastPersistMs >= PERSIST_THROTTLE_MS) {
            lastPersistMs = now
            persistAsync()
        }
    }

    fun forSite(siteUrlOrHost: String?): AdBlockSiteStats {
        val host = if (siteUrlOrHost?.contains("://") == true) {
            AdBlockHostUtils.extractHost(siteUrlOrHost)
        } else {
            AdBlockHostUtils.normalizeHost(siteUrlOrHost)
        } ?: return AdBlockSiteStats()
        return perSiteStats[host] ?: AdBlockSiteStats()
    }

    fun reset() {
        synchronized(lock) {
            adsCount.set(0L)
            trackersCount.set(0L)
            popupsCount.set(0L)
            redirectsCount.set(0L)
            videoAdsCount.set(0L)
            malwareCount.set(0L)
            fingerprintCount.set(0L)
            estimatedBytes.set(0L)
            perSiteStats.clear()
            perBlockedDomain.clear()
            dailyCounts.clear()
            publishSnapshot()
            persistLocked()
        }
    }

    fun persist() {
        synchronized(lock) { persistLocked() }
    }

    private fun persistAsync() {
        // Keep writes synchronous on small files under lock so callers & tests stay deterministic
        synchronized(lock) { persistLocked() }
    }

    private fun persistLocked() {
        runCatching {
            if (!storageDir.exists()) storageDir.mkdirs()
            val root = JSONObject().apply {
                put("ads", adsCount.get())
                put("trackers", trackersCount.get())
                put("popups", popupsCount.get())
                put("redirects", redirectsCount.get())
                put("videoAds", videoAdsCount.get())
                put("malware", malwareCount.get())
                put("fingerprint", fingerprintCount.get())
                put("bytes", estimatedBytes.get())

                val sitesObj = JSONObject()
                perSiteStats.forEach { (host, st) ->
                    sitesObj.put(
                        host,
                        JSONObject().apply {
                            put("ads", st.adsBlocked)
                            put("trackers", st.trackersBlocked)
                            put("popups", st.popupsBlocked)
                            put("redirects", st.redirectsBlocked)
                            put("videoAds", st.videoAdsBlocked)
                            put("malware", st.malwareBlocked)
                            put("bytes", st.estimatedBytesSaved)
                        }
                    )
                }
                put("perSite", sitesObj)

                val domObj = JSONObject()
                perBlockedDomain.entries
                    .sortedByDescending { it.value.get() }
                    .take(60)
                    .forEach { (d, cnt) -> domObj.put(d, cnt.get()) }
                put("domains", domObj)

                val dayObj = JSONObject()
                dailyCounts.forEach { (day, cnt) -> dayObj.put(day, cnt.get()) }
                put("daily", dayObj)
            }
            val tmp = File(storageDir, "stats.json.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (statsFile.exists()) statsFile.delete()
            if (!tmp.renameTo(statsFile)) {
                tmp.copyTo(statsFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun publishSnapshot() {
        val today = currentDayKey()
        val total = adsCount.get() + trackersCount.get() + popupsCount.get() +
            redirectsCount.get() + videoAdsCount.get() + malwareCount.get() + fingerprintCount.get()
        val topDomains = perBlockedDomain.entries
            .map { it.key to it.value.get() }
            .sortedByDescending { it.second }
            .take(15)
        _snapshotFlow.value = AdBlockStatsSnapshot(
            totalBlocked = total,
            adsBlocked = adsCount.get(),
            trackersBlocked = trackersCount.get(),
            popupsBlocked = popupsCount.get(),
            redirectsBlocked = redirectsCount.get(),
            videoAdsBlocked = videoAdsCount.get(),
            malwareBlocked = malwareCount.get(),
            fingerprintBlocked = fingerprintCount.get(),
            estimatedBytesSaved = estimatedBytes.get(),
            todayKey = today,
            todayBlocked = dailyCounts[today]?.get() ?: 0L,
            perSite = perSiteStats.toMap(),
            topBlockedDomains = topDomains
        )
    }

    private fun pruneOldDaysLocked() {
        if (dailyCounts.size <= MAX_DAYS_KEPT) return
        val keysToRemove = dailyCounts.keys.sorted().dropLast(MAX_DAYS_KEPT)
        keysToRemove.forEach { dailyCounts.remove(it) }
    }

    companion object {
        private const val MAX_TRACKED_SITES = 120
        private const val MAX_TRACKED_DOMAINS = 250
        private const val MAX_DAYS_KEPT = 30
        private const val PERSIST_THROTTLE_MS = 3_000L

        fun currentDayKey(nowMs: Long = System.currentTimeMillis()): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
                bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
                bytes >= 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
                else -> "$bytes B"
            }
        }
    }
}
