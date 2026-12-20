package com.example.data.local

import android.util.Base64
import com.example.data.model.Site
import com.example.data.model.SiteSettings
import com.example.util.UrlUtils
import org.json.JSONArray
import org.json.JSONObject

object SiteJsonSerializer {

    private const val SCHEMA_VERSION = 2

    data class ImportResult(
        val sites: List<Site>,
        val skippedEntries: Int
    )

    fun exportToJson(sites: List<Site>): String {
        val root = JSONObject().apply {
            put("app", "SiteHub")
            put("schemaVersion", SCHEMA_VERSION)
            put("exportedAt", System.currentTimeMillis())

            val array = JSONArray()
            sites.sortedBy { it.order }.forEachIndexed { index, site ->
                val obj = JSONObject().apply {
                    put("name", site.name)
                    put("url", site.url)
                    put("faviconUrl", site.faviconUrl ?: JSONObject.NULL)
                    if (site.faviconBytes != null && site.faviconBytes.isNotEmpty()) {
                        put(
                            "faviconBase64",
                            Base64.encodeToString(site.faviconBytes, Base64.NO_WRAP)
                        )
                    }
                    put("order", index)
                    put("isDefault", site.isDefault)
                    put(
                        "settings",
                        JSONObject().apply {
                            put("desktopMode", site.settings.desktopMode)
                            put("blockPopups", site.settings.blockPopups)
                            put("keepScreenOn", site.settings.keepScreenOn)
                            put("useNativePlayer", site.settings.useNativePlayer)
                        }
                    )
                }
                array.put(obj)
            }
            put("sites", array)
        }
        return root.toString(2)
    }

    fun importFromJson(rawJson: String): Result<ImportResult> {
        return runCatching {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("The selected file is empty.")
            }

            val array = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    root.optJSONArray("sites")
                        ?: throw IllegalArgumentException("Missing \"sites\" array in JSON file.")
                }
                else -> throw IllegalArgumentException("Invalid JSON format.")
            }

            val parsedSites = mutableListOf<Site>()
            var skipped = 0

            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i)
                if (item == null) {
                    skipped++
                    continue
                }

                val rawUrl = item.optString("url", "")
                val normalized = UrlUtils.normalize(rawUrl)
                if (normalized !is UrlUtils.NormalizationResult.Success) {
                    skipped++
                    continue
                }

                val url = normalized.url
                val rawName = item.optString("name", "").trim()
                val name = rawName.ifBlank { UrlUtils.fallbackName(url) }
                val faviconUrl = item.optString("faviconUrl", "").takeIf {
                    it.isNotBlank() && it != "null"
                }
                val faviconBase64 = item.optString("faviconBase64", "").takeIf { it.isNotBlank() }
                val faviconBytes = faviconBase64?.let {
                    runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull()
                }
                val order = item.optInt("order", i)
                val isDefault = item.optBoolean("isDefault", false)
                val settingsObj = item.optJSONObject("settings")
                val settings = SiteSettings(
                    desktopMode = settingsObj?.optBoolean("desktopMode", false)
                        ?: item.optBoolean("desktopMode", false),
                    blockPopups = settingsObj?.optBoolean("blockPopups", true)
                        ?: item.optBoolean("blockPopups", true),
                    keepScreenOn = settingsObj?.optBoolean("keepScreenOn", false)
                        ?: item.optBoolean("keepScreenOn", false),
                    useNativePlayer = settingsObj?.optBoolean("useNativePlayer", false)
                        ?: item.optBoolean("useNativePlayer", false)
                )

                parsedSites.add(
                    Site(
                        name = name,
                        url = url,
                        faviconUrl = faviconUrl,
                        faviconBytes = faviconBytes,
                        order = order,
                        isDefault = isDefault,
                        settings = settings
                    )
                )
            }

            if (parsedSites.isEmpty() && array.length() > 0) {
                throw IllegalArgumentException("No valid sites were found in the JSON file.")
            }

            ImportResult(
                sites = parsedSites.sortedBy { it.order },
                skippedEntries = skipped
            )
        }
    }
}
