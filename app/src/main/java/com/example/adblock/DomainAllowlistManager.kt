package com.example.adblock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages global allowlist, custom user blocklist rules, privacy level (`STANDARD`, `STRICT`, `CUSTOM`),
 * and per-website protection overrides. Persisted atomically in JSON under `filesDir/adblock/config.json`.
 */
class DomainAllowlistManager(
    private val storageDir: File
) {

    private val configFile: File = File(storageDir, "config.json")
    private val writeLock = Any()

    @Volatile
    var globalEnabled: Boolean = true
        private set

    @Volatile
    var privacyLevel: PrivacyLevel = PrivacyLevel.STANDARD
        private set

    private val allowlistedDomains = ConcurrentHashMap.newKeySet<String>()
    private val customBlockRules = ConcurrentHashMap.newKeySet<String>()
    private val siteConfigs = ConcurrentHashMap<String, AdBlockSiteConfig>()

    private val _revisionFlow = MutableStateFlow(0L)
    val revisionFlow: StateFlow<Long> = _revisionFlow.asStateFlow()

    // Essential authentication, payment, and banking domains protected against accidental breakage
    private val criticalSafeDomains = setOf(
        "accounts.google.com",
        "appleid.apple.com",
        "login.microsoftonline.com",
        "login.live.com",
        "github.com",
        "auth0.com",
        "okta.com",
        "stripe.com",
        "js.stripe.com",
        "checkout.stripe.com",
        "paypal.com",
        "paypalobjects.com",
        "braintreegateway.com",
        "checkout.razorpay.com",
        "api.razorpay.com",
        "adyen.com",
        "challenges.cloudflare.com",
        "recaptcha.net",
        "hcaptcha.com"
    )

    fun load() {
        synchronized(writeLock) {
            if (!configFile.exists()) return
            runCatching {
                val json = JSONObject(configFile.readText(Charsets.UTF_8))
                globalEnabled = json.optBoolean("globalEnabled", true)
                privacyLevel = PrivacyLevel.fromId(json.optString("privacyLevel", PrivacyLevel.STANDARD.id))

                allowlistedDomains.clear()
                json.optJSONArray("allowlisted")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        AdBlockHostUtils.normalizeHost(arr.optString(i))?.let { allowlistedDomains.add(it) }
                    }
                }

                customBlockRules.clear()
                json.optJSONArray("customRules")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { customBlockRules.add(it) }
                    }
                }

                siteConfigs.clear()
                json.optJSONObject("sites")?.let { sitesObj ->
                    val keys = sitesObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val host = AdBlockHostUtils.normalizeHost(key) ?: continue
                        val o = sitesObj.optJSONObject(key) ?: continue
                        siteConfigs[host] = AdBlockSiteConfig(
                            host = host,
                            enabled = o.optBoolean("enabled", true),
                            blockAds = o.optBoolean("blockAds", true),
                            blockPopups = o.optBoolean("blockPopups", true),
                            blockTrackers = o.optBoolean("blockTrackers", true),
                            blockCosmetic = o.optBoolean("blockCosmetic", true),
                            blockRedirects = o.optBoolean("blockRedirects", true),
                            blockVideoAds = o.optBoolean("blockVideoAds", true),
                            allowlisted = o.optBoolean("allowlisted", false),
                            temporaryDisableUntilMs = o.optLong("tempDisableUntilMs", 0L)
                        )
                    }
                }
                bumpRevision()
            }
        }
    }

    private fun saveLocked() {
        runCatching {
            if (!storageDir.exists()) storageDir.mkdirs()
            val root = JSONObject().apply {
                put("globalEnabled", globalEnabled)
                put("privacyLevel", privacyLevel.id)
                put("allowlisted", JSONArray(allowlistedDomains.sorted()))
                put("customRules", JSONArray(customBlockRules.sorted()))
                val sitesObj = JSONObject()
                siteConfigs.values.sortedBy { it.host }.forEach { cfg ->
                    sitesObj.put(
                        cfg.host,
                        JSONObject().apply {
                            put("enabled", cfg.enabled)
                            put("blockAds", cfg.blockAds)
                            put("blockPopups", cfg.blockPopups)
                            put("blockTrackers", cfg.blockTrackers)
                            put("blockCosmetic", cfg.blockCosmetic)
                            put("blockRedirects", cfg.blockRedirects)
                            put("blockVideoAds", cfg.blockVideoAds)
                            put("allowlisted", cfg.allowlisted)
                            put("tempDisableUntilMs", cfg.temporaryDisableUntilMs)
                        }
                    )
                }
                put("sites", sitesObj)
            }
            val tmp = File(storageDir, "config.json.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (configFile.exists()) configFile.delete()
            if (!tmp.renameTo(configFile)) {
                tmp.copyTo(configFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun isCriticalSafeHost(rawHost: String?): Boolean {
        val host = AdBlockHostUtils.normalizeHost(rawHost) ?: return false
        return AdBlockHostUtils.matchesDomainSet(host, criticalSafeDomains)
    }

    fun isDomainAllowlisted(rawHost: String?): Boolean {
        val host = AdBlockHostUtils.normalizeHost(rawHost) ?: return false
        return AdBlockHostUtils.matchesDomainSet(host, allowlistedDomains)
    }

    fun getAllowlistedDomains(): Set<String> = allowlistedDomains.toSet()

    fun getCustomRules(): Set<String> = customBlockRules.toSet()

    fun getSiteConfig(pageUrlOrHost: String?): AdBlockSiteConfig {
        val host = extractNormalizedHost(pageUrlOrHost) ?: return AdBlockSiteConfig(host = "")
        val stored = siteConfigs[host] ?: AdBlockSiteConfig(
            host = host,
            allowlisted = isDomainAllowlisted(host)
        )
        return if (isDomainAllowlisted(host) && !stored.allowlisted) {
            stored.copy(allowlisted = true)
        } else {
            stored
        }
    }

    fun isProtectionActiveForSite(pageUrlOrHost: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!globalEnabled) return false
        val host = extractNormalizedHost(pageUrlOrHost) ?: return true
        if (isDomainAllowlisted(host)) return false
        val cfg = siteConfigs[host] ?: return true
        return cfg.isProtectionActive(nowMs)
    }

    fun setGlobalEnabled(enabled: Boolean) {
        synchronized(writeLock) {
            globalEnabled = enabled
            saveLocked()
            bumpRevision()
        }
    }

    fun setPrivacyLevel(level: PrivacyLevel) {
        synchronized(writeLock) {
            privacyLevel = level
            saveLocked()
            bumpRevision()
        }
    }

    fun setDomainAllowlisted(pageUrlOrHost: String, allowlisted: Boolean) {
        val host = extractNormalizedHost(pageUrlOrHost) ?: return
        synchronized(writeLock) {
            if (allowlisted) {
                allowlistedDomains.add(host)
            } else {
                allowlistedDomains.remove(host)
            }
            val current = siteConfigs[host] ?: AdBlockSiteConfig(host = host)
            siteConfigs[host] = current.copy(
                allowlisted = allowlisted,
                temporaryDisableUntilMs = if (allowlisted) 0L else current.temporaryDisableUntilMs
            )
            saveLocked()
            bumpRevision()
        }
    }

    fun updateSiteConfig(config: AdBlockSiteConfig) {
        val host = extractNormalizedHost(config.host) ?: return
        synchronized(writeLock) {
            siteConfigs[host] = config.copy(host = host)
            if (config.allowlisted) {
                allowlistedDomains.add(host)
            } else {
                allowlistedDomains.remove(host)
            }
            saveLocked()
            bumpRevision()
        }
    }

    fun temporarilyDisableSite(pageUrlOrHost: String, durationMs: Long = TEN_MINUTES_MS, nowMs: Long = System.currentTimeMillis()) {
        val host = extractNormalizedHost(pageUrlOrHost) ?: return
        synchronized(writeLock) {
            val current = siteConfigs[host] ?: AdBlockSiteConfig(host = host)
            siteConfigs[host] = current.copy(temporaryDisableUntilMs = nowMs + durationMs.coerceAtLeast(1_000L))
            saveLocked()
            bumpRevision()
        }
    }

    fun restoreSiteProtection(pageUrlOrHost: String) {
        val host = extractNormalizedHost(pageUrlOrHost) ?: return
        synchronized(writeLock) {
            allowlistedDomains.remove(host)
            val current = siteConfigs[host] ?: AdBlockSiteConfig(host = host)
            siteConfigs[host] = current.copy(
                enabled = true,
                allowlisted = false,
                temporaryDisableUntilMs = 0L
            )
            saveLocked()
            bumpRevision()
        }
    }

    fun addCustomRule(rawRule: String): Boolean {
        val rule = rawRule.trim()
        if (rule.isEmpty() || rule.length > 260) return false
        synchronized(writeLock) {
            customBlockRules.add(rule)
            saveLocked()
            bumpRevision()
        }
        return true
    }

    fun removeCustomRule(rawRule: String): Boolean {
        val rule = rawRule.trim()
        synchronized(writeLock) {
            val removed = customBlockRules.remove(rule)
            if (removed) {
                saveLocked()
                bumpRevision()
            }
            return removed
        }
    }

    private fun extractNormalizedHost(pageUrlOrHost: String?): String? {
        if (pageUrlOrHost.isNullOrBlank()) return null
        return if (pageUrlOrHost.contains("://")) {
            AdBlockHostUtils.extractHost(pageUrlOrHost)
        } else {
            AdBlockHostUtils.normalizeHost(pageUrlOrHost)
        }
    }

    private fun bumpRevision() {
        _revisionFlow.value = _revisionFlow.value + 1L
    }

    companion object {
        const val TEN_MINUTES_MS: Long = 10L * 60L * 1000L
    }
}
