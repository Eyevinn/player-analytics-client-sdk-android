package com.analytics.sdk

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import org.json.JSONObject

/**
 * Builds the EPAS 0.9.0 `audio_track_changed` / `text_track_changed` payloads from an ExoPlayer
 * [Tracks] snapshot. Pure (no player or session state) so it is unit-testable with a fake
 * [Tracks]; the gating, de-duplication and transport live in [AnalyticsEventSender].
 *
 * Field names follow EPAS 0.9.0 (Eyevinn/player-analytics-specification#52, verified against the
 * published `json/schema.json`):
 *  - audio: `enabled` (required) plus optional `language`, `label`, `codec`, `channels`.
 *  - text:  `enabled` (required) plus optional `language`, `label`, `kind`
 *    ("captions" | "subtitles") and `forced`.
 *
 * When nothing is selected for a type the payload is exactly `{ "enabled": false }` — the spec
 * requires every other field be omitted in that case. No field is ever emitted as `null`, `""` or
 * `-1` ([Format.NO_VALUE]).
 */
@OptIn(UnstableApi::class)
internal object TrackSelectionReader {

    /** Payload for the currently selected audio track, or `{ "enabled": false }` when none is. */
    fun audioPayload(tracks: Tracks): JSONObject {
        val format = selectedFormat(tracks, C.TRACK_TYPE_AUDIO)
            ?: return JSONObject().put("enabled", false)
        return JSONObject().apply {
            put("enabled", true)
            putNonBlank("language", format.language)
            putNonBlank("label", format.label)
            putNonBlank("codec", format.codecs)
            if (format.channelCount != Format.NO_VALUE) put("channels", format.channelCount)
        }
    }

    /** Payload for the currently selected text track, or `{ "enabled": false }` when none is. */
    fun textPayload(tracks: Tracks): JSONObject {
        val format = selectedFormat(tracks, C.TRACK_TYPE_TEXT)
            ?: return JSONObject().put("enabled", false)
        val isCaptions = hasAnyFlag(
            format.roleFlags,
            C.ROLE_FLAG_CAPTION or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND
        )
        return JSONObject().apply {
            put("enabled", true)
            putNonBlank("language", format.language)
            putNonBlank("label", format.label)
            put("kind", if (isCaptions) "captions" else "subtitles")
            // Only emitted when actually forced; a non-forced track omits the field.
            if (hasAnyFlag(format.selectionFlags, C.SELECTION_FLAG_FORCED)) put("forced", true)
        }
    }

    /** The [Format] of the selected track of [trackType], or null when none is selected. */
    private fun selectedFormat(tracks: Tracks, trackType: Int): Format? {
        for (group in tracks.groups) {
            if (group.type != trackType) continue
            for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) return group.getTrackFormat(i)
            }
        }
        return null
    }

    private fun hasAnyFlag(flags: Int, mask: Int): Boolean = (flags and mask) != 0

    /** Put [value] under [key] only when it is non-null and non-blank (never "" per the spec). */
    private fun JSONObject.putNonBlank(key: String, value: String?) {
        if (!value.isNullOrBlank()) put(key, value)
    }
}
