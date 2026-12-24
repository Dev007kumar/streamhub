package com.example.downloader.plugins

import android.content.Context
import com.example.downloader.model.ProxyConfig
import com.example.downloader.network.HttpDownloadEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Independent Plugin Update Manager using safe, schema-validated declarative JSON rule packs.
 * Complies strictly with Google Play policies: NO dynamic code loading (.dex/.jar/.so).
 */
class PluginUpdateManager(
    private val context: Context,
    private val registry: MediaPluginRegistry,
    private val httpEngine: HttpDownloadEngine
) {
    private val pluginsDir = File(context.filesDir, "plugins").apply { mkdirs() }
    private val packFile = File(pluginsDir, "remote_rule_pack.json")
    private val feedUrlFile = File(pluginsDir, "feed_url.txt")

    private val _statusFlow = MutableStateFlow(PluginUpdateStatus())
    val statusFlow: StateFlow<PluginUpdateStatus> = _statusFlow.asStateFlow()

    fun loadInstalledRulePack() {
        val savedFeedUrl = runCatching { feedUrlFile.takeIf { it.exists() }?.readText()?.trim().orEmpty() }.getOrDefault("")
        if (packFile.exists()) {
            val raw = runCatching { packFile.readText(Charsets.UTF_8) }.getOrNull()
            if (!raw.isNullOrBlank()) {
                val parsed = parseAndValidateRulePack(raw)
                if (parsed.isSuccess) {
                    applyRulePack(parsed.getOrThrow(), isRemote = true, feedUrl = savedFeedUrl)
                    return
                }
            }
        }
        val bundled = bundledRulePack()
        applyRulePack(bundled, isRemote = false, feedUrl = savedFeedUrl)
    }

    suspend fun updateFromUrl(
        feedUrl: String,
        proxyConfig: ProxyConfig = ProxyConfig()
    ): Result<PluginRulePack> = withContext(Dispatchers.IO) {
        val cleanUrl = feedUrl.trim()
        if (!cleanUrl.startsWith("https://", ignoreCase = true)) {
            val err = IllegalArgumentException("Plugin update URL must use HTTPS for security.")
            _statusFlow.value = _statusFlow.value.copy(lastError = err.message, isUpdating = false)
            return@withContext Result.failure(err)
        }
        _statusFlow.value = _statusFlow.value.copy(isUpdating = true, lastError = null, updateFeedUrl = cleanUrl)
        val raw = httpEngine.fetchText(cleanUrl, proxyConfig = proxyConfig).getOrElse { err ->
            _statusFlow.value = _statusFlow.value.copy(isUpdating = false, lastError = err.message ?: "Download failed")
            return@withContext Result.failure(err)
        }
        val parsed = importRulePackJson(raw, feedUrl = cleanUrl)
        parsed.onFailure { err ->
            _statusFlow.value = _statusFlow.value.copy(isUpdating = false, lastError = err.message)
        }
        parsed
    }

    fun importRulePackJson(rawJson: String, feedUrl: String = _statusFlow.value.updateFeedUrl): Result<PluginRulePack> {
        val validated = parseAndValidateRulePack(rawJson)
        validated.onSuccess { pack ->
            runCatching {
                packFile.writeText(rawJson, Charsets.UTF_8)
                if (feedUrl.isNotBlank()) feedUrlFile.writeText(feedUrl, Charsets.UTF_8)
            }
            applyRulePack(pack, isRemote = true, feedUrl = feedUrl)
        }.onFailure { err ->
            _statusFlow.value = _statusFlow.value.copy(isUpdating = false, lastError = err.message ?: "Invalid rule pack JSON")
        }
        return validated
    }

    fun resetToBundled() {
        runCatching { if (packFile.exists()) packFile.delete() }
        val bundled = bundledRulePack()
        applyRulePack(bundled, isRemote = false, feedUrl = _statusFlow.value.updateFeedUrl)
    }

    private fun applyRulePack(pack: PluginRulePack, isRemote: Boolean, feedUrl: String) {
        val plugins = pack.rules
            .filter { it.enabled }
            .map { DeclarativeCrawlerPlugin(it, isRemoteRulePack = isRemote) }
        registry.replaceRemoteRulePlugins(plugins)
        _statusFlow.value = PluginUpdateStatus(
            packVersion = if (isRemote) pack.packVersion else "bundled-${pack.packVersion}",
            loadedRuleCount = plugins.size,
            lastUpdatedAtMs = pack.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            lastError = null,
            isUpdating = false,
            updateFeedUrl = feedUrl
        )
    }

    companion object {
        const val MAX_PACK_BYTES = 512 * 1024
        const val MAX_REGEX_LEN = 220

        fun bundledRulePack(): PluginRulePack = PluginRulePack(
            schemaVersion = 1,
            packVersion = "1.0.0",
            updatedAtMs = System.currentTimeMillis(),
            rules = listOf(
                DeclarativeCrawlerRule(
                    id = "rule.peertube",
                    name = "PeerTube Instances Rule",
                    version = "1.0.0",
                    supportedWebsites = "PeerTube instances (/w/*, /videos/watch/*)",
                    hostPatterns = listOf("peertube", "tilvids\\.com", "makertube\\.net", "diode\\.zone"),
                    pathPatterns = listOf("/(?:w|videos/watch)/"),
                    mediaUrlRegexes = listOf(
                        """(https?://[^\s"'<>]+\.(?:mp4|webm|m3u8)(?:\?[^\s"'<>]*)?)"""
                    ),
                    accessNote = "Supports public PeerTube videos exposing direct MP4 or HLS streams."
                ),
                DeclarativeCrawlerRule(
                    id = "rule.ted",
                    name = "TED Talks Metadata Rule",
                    version = "1.0.0",
                    supportedWebsites = "ted.com/talks/*",
                    hostPatterns = listOf("(?:^|\\.)ted\\.com$"),
                    pathPatterns = listOf("^/talks/"),
                    mediaUrlRegexes = listOf(
                        """(https?://[^\s"'<>]*ted\.com[^\s"'<>]*\.(?:mp4|m3u8)(?:\?[^\s"'<>]*)?)"""
                    ),
                    accessNote = "Extracts publicly exposed TED Talk media metadata only."
                )
            )
        )

        fun parseAndValidateRulePack(rawJson: String): Result<PluginRulePack> = runCatching {
            require(rawJson.length <= MAX_PACK_BYTES) { "Rule pack exceeds 512 KB safety limit." }
            val root = JSONObject(rawJson)
            val schema = root.optInt("schemaVersion", 0)
            require(schema == 1) { "Unsupported rule pack schemaVersion: $schema (expected 1)." }
            val version = root.optString("packVersion").trim()
            require(version.isNotEmpty() && version.length <= 32) { "Missing or invalid packVersion." }
            val updatedAt = root.optLong("updatedAtMs", System.currentTimeMillis())
            val rulesArr = root.optJSONArray("rules") ?: throw IllegalArgumentException("Missing 'rules' array.")
            val rules = mutableListOf<DeclarativeCrawlerRule>()

            for (i in 0 until rulesArr.length()) {
                val obj = rulesArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                val ruleVersion = obj.optString("version").trim().ifBlank { version }
                val supported = obj.optString("supportedWebsites").trim().ifBlank { name }
                require(id.isNotEmpty() && id.matches(Regex("[a-zA-Z0-9._\\-]+"))) { "Invalid rule id at index $i." }
                require(name.isNotEmpty()) { "Missing rule name for $id." }

                val hosts = readValidatedRegexList(obj.optJSONArray("hostPatterns"), "hostPatterns for $id")
                require(hosts.isNotEmpty()) { "Rule $id must declare at least one hostPattern." }
                val paths = readValidatedRegexList(obj.optJSONArray("pathPatterns"), "pathPatterns for $id")
                val mediaRegexes = readValidatedRegexList(obj.optJSONArray("mediaUrlRegexes"), "mediaUrlRegexes for $id")
                val titleKeys = readStringList(obj.optJSONArray("titleMetaKeys")).ifEmpty { listOf("og:title", "twitter:title") }
                val thumbKeys = readStringList(obj.optJSONArray("thumbnailMetaKeys")).ifEmpty { listOf("og:image", "twitter:image") }
                val drmKw = readStringList(obj.optJSONArray("drmKeywords")).ifEmpty { listOf("widevine", "playready", "fairplay", "drm") }

                rules.add(
                    DeclarativeCrawlerRule(
                        id = id,
                        name = name,
                        version = ruleVersion,
                        supportedWebsites = supported,
                        hostPatterns = hosts,
                        pathPatterns = paths,
                        mediaUrlRegexes = mediaRegexes,
                        titleMetaKeys = titleKeys,
                        thumbnailMetaKeys = thumbKeys,
                        drmKeywords = drmKw,
                        accessNote = obj.optString("accessNote").takeIf { it.isNotBlank() },
                        enabled = obj.optBoolean("enabled", true)
                    )
                )
            }

            PluginRulePack(schemaVersion = schema, packVersion = version, updatedAtMs = updatedAt, rules = rules)
        }

        private fun readValidatedRegexList(arr: JSONArray?, label: String): List<String> {
            if (arr == null) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val pattern = arr.optString(i).trim()
                if (pattern.isEmpty()) continue
                require(pattern.length <= MAX_REGEX_LEN) { "Regex too long in $label." }
                // Compile check ensures broken remote rules never crash the app
                runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }
                    .getOrElse { throw IllegalArgumentException("Invalid regex in $label: $pattern") }
                out.add(pattern)
            }
            return out
        }

        private fun readStringList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val v = arr.optString(i).trim()
                if (v.isNotEmpty()) out.add(v)
            }
            return out
        }
    }
}
