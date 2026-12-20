package com.example.data.model

/**
 * Per-site browser, display, and media preferences used by SiteHub's WebView container.
 */
data class SiteSettings(
    val desktopMode: Boolean = false,
    val blockPopups: Boolean = true,
    val keepScreenOn: Boolean = false,
    val useNativePlayer: Boolean = false,
    val blockAds: Boolean = true
)
