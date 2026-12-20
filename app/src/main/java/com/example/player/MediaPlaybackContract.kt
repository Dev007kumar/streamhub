package com.example.player

/**
 * Modular constants and state contracts prepared for Parts 3 & 4 (Media3 ExoPlayer & session service).
 */
object MediaPlaybackContract {
    const val NOTIFICATION_CHANNEL_ID = "sitehub_media_playback"
    const val NOTIFICATION_ID = 4102

    const val ACTION_PLAY = "com.example.sitehub.action.PLAY"
    const val ACTION_PAUSE = "com.example.sitehub.action.PAUSE"
    const val ACTION_STOP = "com.example.sitehub.action.STOP"

    data class PlaybackMetadata(
        val title: String,
        val subtitle: String,
        val sourceSiteUrl: String,
        val isPlaying: Boolean
    )
}
