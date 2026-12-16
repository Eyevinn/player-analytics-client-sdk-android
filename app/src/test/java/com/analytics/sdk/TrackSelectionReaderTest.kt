package com.analytics.sdk

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [TrackSelectionReader] maps a media3 [Tracks] snapshot onto the EPAS 0.9.0
 * `audio_track_changed` / `text_track_changed` payloads: the real spec field names
 * (`channels`/`codec`, `kind`/`forced`), `{ enabled: false }` when nothing is selected, and that no
 * field is ever emitted as null, "" or -1 ([Format.NO_VALUE]).
 */
class TrackSelectionReaderTest {

    private fun group(format: Format, selected: Boolean): Tracks.Group =
        Tracks.Group(TrackGroup(format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected))

    private fun tracksOf(vararg groups: Tracks.Group): Tracks = Tracks(groups.toList())

    private fun audioFormat(
        language: String? = null,
        label: String? = null,
        codecs: String? = null,
        channels: Int = Format.NO_VALUE
    ): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_AAC)
        .setLanguage(language)
        .setLabel(label)
        .setCodecs(codecs)
        .setChannelCount(channels)
        .build()

    private fun textFormat(
        language: String? = null,
        label: String? = null,
        roleFlags: Int = 0,
        selectionFlags: Int = 0
    ): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.TEXT_VTT)
        .setLanguage(language)
        .setLabel(label)
        .setRoleFlags(roleFlags)
        .setSelectionFlags(selectionFlags)
        .build()

    /** No key in [payload] may hold null, the empty string, or -1. */
    private fun assertNoForbiddenValues(payload: JSONObject) {
        for (key in payload.keys()) {
            val v = payload.get(key)
            assertFalse("$key must not be \"\"", v == "")
            assertFalse("$key must not be -1", v == -1)
            assertFalse("$key must not be JSON null", v == JSONObject.NULL)
        }
    }

    @Test
    fun `selected audio maps to real spec fields`() {
        val tracks = tracksOf(
            group(audioFormat(language = "sv", label = "Svenska", codecs = "mp4a.40.2", channels = 2), selected = true)
        )
        val p = TrackSelectionReader.audioPayload(tracks)
        assertTrue(p.getBoolean("enabled"))
        assertEquals("sv", p.getString("language"))
        assertEquals("Svenska", p.getString("label"))
        assertEquals("mp4a.40.2", p.getString("codec"))
        assertEquals(2, p.getInt("channels"))
        assertNoForbiddenValues(p)
    }

    @Test
    fun `audio omits unknown optional fields - no null empty or NO_VALUE`() {
        // language null, label null, codecs null, channelCount NO_VALUE -> only `enabled`.
        val tracks = tracksOf(group(audioFormat(), selected = true))
        val p = TrackSelectionReader.audioPayload(tracks)
        assertEquals(setOf("enabled"), p.keys().asSequence().toSet())
        assertTrue(p.getBoolean("enabled"))
        assertNoForbiddenValues(p)
    }

    @Test
    fun `no audio group means enabled false`() {
        val tracks = tracksOf(group(textFormat(language = "en"), selected = true))
        val p = TrackSelectionReader.audioPayload(tracks)
        assertEquals(setOf("enabled"), p.keys().asSequence().toSet())
        assertFalse(p.getBoolean("enabled"))
    }

    @Test
    fun `audio group with nothing selected means enabled false`() {
        val tracks = tracksOf(group(audioFormat(language = "sv"), selected = false))
        val p = TrackSelectionReader.audioPayload(tracks)
        assertEquals(setOf("enabled"), p.keys().asSequence().toSet())
        assertFalse(p.getBoolean("enabled"))
    }

    @Test
    fun `selected subtitle maps to kind subtitles and omits forced when not forced`() {
        val tracks = tracksOf(group(textFormat(language = "en"), selected = true))
        val p = TrackSelectionReader.textPayload(tracks)
        assertTrue(p.getBoolean("enabled"))
        assertEquals("en", p.getString("language"))
        assertEquals("subtitles", p.getString("kind"))
        assertFalse("forced omitted when not a forced track", p.has("forced"))
        assertNoForbiddenValues(p)
    }

    @Test
    fun `forced subtitle sets forced true`() {
        val tracks = tracksOf(
            group(textFormat(language = "en", selectionFlags = C.SELECTION_FLAG_FORCED), selected = true)
        )
        val p = TrackSelectionReader.textPayload(tracks)
        assertEquals(true, p.getBoolean("enabled"))
        assertEquals("en", p.getString("language"))
        assertEquals("subtitles", p.getString("kind"))
        assertEquals(true, p.getBoolean("forced"))
        assertNoForbiddenValues(p)
    }

    @Test
    fun `caption role flag maps to kind captions`() {
        val tracks = tracksOf(
            group(textFormat(language = "en", roleFlags = C.ROLE_FLAG_CAPTION), selected = true)
        )
        assertEquals("captions", TrackSelectionReader.textPayload(tracks).getString("kind"))
    }

    @Test
    fun `describes music and sound role flag maps to kind captions`() {
        val tracks = tracksOf(
            group(textFormat(language = "en", roleFlags = C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND), selected = true)
        )
        assertEquals("captions", TrackSelectionReader.textPayload(tracks).getString("kind"))
    }

    @Test
    fun `no text group means enabled false`() {
        val tracks = tracksOf(group(audioFormat(language = "sv"), selected = true))
        val p = TrackSelectionReader.textPayload(tracks)
        assertEquals(setOf("enabled"), p.keys().asSequence().toSet())
        assertFalse(p.getBoolean("enabled"))
    }
}
