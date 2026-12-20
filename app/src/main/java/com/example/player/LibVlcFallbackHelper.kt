package com.example.player

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Optional libVLC fallback module helper.
 *
 * SiteHub ships with Media3 ExoPlayer + Jellyfin FFmpeg decoder enabled by default to keep APK
 * size reasonable. If you encounter rare containers/codecs (such as legacy RMVB or unusual WMV
 * streams) that ExoPlayer cannot decode, you can enable the optional libVLC fallback engine:
 *
 * 1. Add to `gradle/libs.versions.toml`:
 *    ```toml
 *    [versions]
 *    libvlc = "3.6.0"
 *    [libraries]
 *    videolan-libvlc = { group = "org.videolan.android", name = "libvlc-all", version.ref = "libvlc" }
 *    ```
 * 2. Add to `app/build.gradle.kts`:
 *    ```kotlin
 *    implementation(libs.videolan.libvlc)
 *    ```
 * 3. Create a `LibVlcPlayerActivity` wrapping `org.videolan.libvlc.LibVLC`, `MediaPlayer`,
 *    and `VLCVideoLayout`, then invoke it here when [isEmbeddedLibVlcAvailable] returns true.
 */
object LibVlcFallbackHelper {

    const val LIBVLC_GRADLE_COORDINATE = "org.videolan.android:libvlc-all:3.6.0"

    fun isEmbeddedLibVlcAvailable(): Boolean {
        return try {
            Class.forName("org.videolan.libvlc.LibVLC")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    /**
     * Checks if VLC is installed on the device and launches it directly as an instant fallback.
     */
    fun launchInstalledVlc(context: Context, uri: Uri, title: String?): Boolean {
        val vlcPackages = listOf("org.videolan.vlc", "org.videolan.vlc.debug")
        for (pkg in vlcPackages) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/*")
                setPackage(pkg)
                putExtra("title", title ?: "SiteHub Media")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                return true
            }
        }
        return false
    }

    fun instructionsText(): String =
        "To bundle libVLC directly inside SiteHub:\n\n" +
            "1. Add dependency in app/build.gradle.kts:\n" +
            "   implementation(\"$LIBVLC_GRADLE_COORDINATE\")\n\n" +
            "2. Wire LibVLC + MediaPlayer inside LibVlcPlayerActivity for unsupported streams.\n\n" +
            "Alternatively, install VLC from Google Play or use \"Open in external player\" below."
}
