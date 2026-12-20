package com.example.webview

import com.example.data.model.Site

/**
 * Modular contract prepared for Part 2 (WebView tab host integration).
 * Maps persisted [Site] settings into runtime WebView configuration flags.
 */
data class SiteWebViewConfig(
    val siteId: Long,
    val initialUrl: String,
    val desktopUserAgent: Boolean,
    val blockPopups: Boolean,
    val keepScreenOn: Boolean
) {
    companion object {
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

        fun fromSite(site: Site): SiteWebViewConfig = SiteWebViewConfig(
            siteId = site.id,
            initialUrl = site.url,
            desktopUserAgent = site.settings.desktopMode,
            blockPopups = site.settings.blockPopups,
            keepScreenOn = site.settings.keepScreenOn
        )
    }
}
