package com.example.player

import android.content.Context
import android.view.LayoutInflater
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import com.example.R
import com.example.databinding.DialogOpenMediaUrlBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Clean Material 3 dialog helpers for speed, audio track, subtitle track, and media URL selection.
 */
object PlayerTrackDialogs {

    private val SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f)

    fun showSpeedDialog(context: Context, currentSpeed: Float, onSelected: (Float) -> Unit) {
        val labels = SPEED_OPTIONS.map { "${it}x" }.toTypedArray()
        val checked = SPEED_OPTIONS.indexOfFirst { kotlin.math.abs(it - currentSpeed) < 0.01f }
            .coerceAtLeast(2)

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.player_speed)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                onSelected(SPEED_OPTIONS[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    fun showTracksDialog(
        context: Context,
        player: Player,
        onLoadExternalSubtitle: () -> Unit
    ) {
        val rootOptions = arrayOf(
            context.getString(R.string.player_audio_tracks),
            context.getString(R.string.player_subtitle_tracks),
            context.getString(R.string.player_load_subtitle)
        )
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.player_tracks)
            .setItems(rootOptions) { _, which ->
                when (which) {
                    0 -> showTrackGroupChooser(context, player, C.TRACK_TYPE_AUDIO, includeOff = false)
                    1 -> showTrackGroupChooser(context, player, C.TRACK_TYPE_TEXT, includeOff = true)
                    2 -> onLoadExternalSubtitle()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showTrackGroupChooser(
        context: Context,
        player: Player,
        trackType: Int,
        includeOff: Boolean
    ) {
        data class TrackEntry(val label: String, val group: Tracks.Group?, val trackIndex: Int)

        val entries = mutableListOf<TrackEntry>()
        if (includeOff) {
            entries.add(TrackEntry(context.getString(R.string.player_subtitles_off), null, -1))
        }

        val currentTracks = player.currentTracks
        var selectedIndex = if (includeOff) 0 else -1

        currentTracks.groups.filter { it.type == trackType }.forEach { group ->
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                val baseLabel = buildString {
                    append(format.label?.takeIf { it.isNotBlank() } ?: format.language?.uppercase() ?: "Track ${entries.size + 1}")
                    if (!format.sampleMimeType.isNullOrBlank()) {
                        append(" · ")
                        append(format.sampleMimeType!!.substringAfter('/'))
                    }
                    if (format.bitrate > 0) {
                        append(" · ${format.bitrate / 1000} kbps")
                    }
                }
                if (group.isTrackSelected(i)) {
                    selectedIndex = entries.size
                }
                entries.add(TrackEntry(baseLabel, group, i))
            }
        }

        if (entries.isEmpty()) {
            MaterialAlertDialogBuilder(context)
                .setTitle(
                    if (trackType == C.TRACK_TYPE_AUDIO) R.string.player_audio_tracks else R.string.player_subtitle_tracks
                )
                .setMessage("No selectable tracks found for this stream.")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }

        val labels = entries.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle(
                if (trackType == C.TRACK_TYPE_AUDIO) R.string.player_audio_tracks else R.string.player_subtitle_tracks
            )
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                val chosen = entries[which]
                val builder = player.trackSelectionParameters.buildUpon()
                if (chosen.group == null) {
                    builder.setTrackTypeDisabled(trackType, true)
                } else {
                    builder.setTrackTypeDisabled(trackType, false)
                    builder.setOverrideForType(
                        TrackSelectionOverride(chosen.group.mediaTrackGroup, listOf(chosen.trackIndex))
                    )
                }
                player.trackSelectionParameters = builder.build()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    fun showOpenUrlDialog(context: Context, onUrlConfirmed: (String) -> Unit) {
        val binding = DialogOpenMediaUrlBinding.inflate(LayoutInflater.from(context))
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.player_url_dialog_title)
            .setView(binding.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            positive.text = context.getString(R.string.player_pip_play)
            positive.setOnClickListener {
                val raw = binding.etMediaUrl.text?.toString().orEmpty()
                val safe = MediaFormatHelper.sanitizeHttpUrl(raw)
                if (safe == null) {
                    binding.tilMediaUrl.error = context.getString(R.string.player_url_invalid)
                } else {
                    onUrlConfirmed(safe)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
}
