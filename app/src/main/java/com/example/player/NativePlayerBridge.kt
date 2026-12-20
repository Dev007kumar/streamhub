package com.example.player

import android.webkit.JavascriptInterface

/**
 * Validated web-to-native JavascriptInterface bridge allowing a web page (only when the user enables
 * "Use native player for media" for that site) to hand off a media URL, title, and artwork URL
 * directly to [NativePlayerActivity].
 */
class NativePlayerBridge(
    private val isEnabled: () -> Boolean,
    private val onOpenMedia: (mediaUrl: String, title: String, artworkUrl: String?) -> Unit
) {

    @JavascriptInterface
    fun openMedia(url: String?, title: String?, artworkUrl: String?) {
        if (!isEnabled()) return
        val safeUrl = MediaFormatHelper.sanitizeHttpUrl(url) ?: return
        val safeTitle = MediaFormatHelper.sanitizeTitle(title, safeUrl)
        val safeArtwork = MediaFormatHelper.sanitizeHttpUrl(artworkUrl)
        onOpenMedia(safeUrl, safeTitle, safeArtwork)
    }

    @JavascriptInterface
    fun isNativePlayerEnabled(): Boolean = isEnabled()

    companion object {
        const val JS_INTERFACE_NAME = "SiteHubNativePlayer"
    }
}
