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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies the EPAS 0.9.0 track-changed gate and per-type de-duplication in [AnalyticsEventSender]:
 * `audio_track_changed` / `text_track_changed` are sent only when the `init` response advertised
 * `epasVersion` >= 0.9.0, the first selection after `loaded` sends both, and an unchanged selection
 * sends nothing. Payloads are built with [TrackSelectionReader], exercising the real flow.
 */
class AnalyticsEventSenderTrackGateTest {

    private fun group(format: Format, selected: Boolean): Tracks.Group =
        Tracks.Group(TrackGroup(format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected))

    /** Audio-only snapshot: an `sv` audio track selected, no text group. */
    private fun audioSvNoText(): Tracks = Tracks(
        listOf(
            group(
                Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setLanguage("sv").setChannelCount(2).build(),
                selected = true
            )
        )
    )

    /** `sv` audio plus a selected forced `en` subtitle. */
    private fun audioSvForcedEnSubtitle(): Tracks = Tracks(
        listOf(
            group(
                Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setLanguage("sv").setChannelCount(2).build(),
                selected = true
            ),
            group(
                Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT)
                    .setLanguage("en").setSelectionFlags(C.SELECTION_FLAG_FORCED).build(),
                selected = true
            )
        )
    )

    private fun sendTrackEvents(sender: AnalyticsEventSender, tracks: Tracks) {
        sender.sendAudioTrackChangedEvent(1_000L, -1L, TrackSelectionReader.audioPayload(tracks))
        sender.sendTextTrackChangedEvent(1_000L, -1L, TrackSelectionReader.textPayload(tracks))
    }

    /**
     * Drive `init` (returning [initResponse]) then [actions], and return every captured body. A
     * trailing `loading` event is enqueued as a drain marker: the single-threaded, FIFO send queue
     * guarantees all earlier work has run once its body is observed.
     */
    private fun driveAndCapture(
        initResponse: String?,
        actions: (AnalyticsEventSender) -> Unit
    ): List<JSONObject> {
        val bodies = Collections.synchronizedList(mutableListOf<String>())
        val drained = CountDownLatch(1)
        val sender = AnalyticsEventSender("https://sink.test/") { _, body ->
            bodies += body
            val event = JSONObject(body).getString("event")
            if (event == "loading") drained.countDown()
            if (event == "init") initResponse else null
        }

        sender.sendInitEvent(0L)
        actions(sender)
        sender.sendLoadingEvent() // drain marker

        assertTrue("send queue did not drain in time", drained.await(5, TimeUnit.SECONDS))
        return bodies.map { JSONObject(it) }
    }

    private fun List<JSONObject>.ofEvent(event: String) = filter { it.getString("event") == event }

    @Test
    fun `gate closed on 0_8_2 sends no track events`() {
        val bodies = driveAndCapture("""{"epasVersion":"0.8.2"}""") { sendTrackEvents(it, audioSvNoText()) }
        assertTrue(bodies.ofEvent("audio_track_changed").isEmpty())
        assertTrue(bodies.ofEvent("text_track_changed").isEmpty())
    }

    @Test
    fun `gate closed on missing epasVersion sends no track events`() {
        val bodies = driveAndCapture("""{"status":"ok"}""") { sendTrackEvents(it, audioSvNoText()) }
        assertTrue(bodies.ofEvent("audio_track_changed").isEmpty())
        assertTrue(bodies.ofEvent("text_track_changed").isEmpty())
    }

    @Test
    fun `gate open sends initial audio and text`() {
        val bodies = driveAndCapture("""{"epasVersion":"0.9.0"}""") { sendTrackEvents(it, audioSvNoText()) }

        val audio = bodies.ofEvent("audio_track_changed").single().getJSONObject("payload")
        assertTrue(audio.getBoolean("enabled"))
        assertEquals("sv", audio.getString("language"))
        assertEquals(2, audio.getInt("channels"))

        val text = bodies.ofEvent("text_track_changed").single().getJSONObject("payload")
        assertEquals(setOf("enabled"), text.keys().asSequence().toSet())
        assertFalse(text.getBoolean("enabled"))
    }

    @Test
    fun `gate open dedupes an unchanged selection`() {
        val bodies = driveAndCapture("""{"epasVersion":"0.9.0"}""") {
            val tracks = audioSvNoText()
            sendTrackEvents(it, tracks)
            sendTrackEvents(it, tracks) // identical snapshot -> nothing new
        }
        assertEquals(1, bodies.ofEvent("audio_track_changed").size)
        assertEquals(1, bodies.ofEvent("text_track_changed").size)
    }

    @Test
    fun `gate open reports a newly selected forced subtitle`() {
        val bodies = driveAndCapture("""{"epasVersion":"0.9.0"}""") {
            sendTrackEvents(it, audioSvNoText())        // initial: text disabled
            sendTrackEvents(it, audioSvForcedEnSubtitle()) // now a forced en subtitle is on
        }

        // Two text events: the initial {enabled:false} and the new forced subtitle.
        val text = bodies.ofEvent("text_track_changed")
        assertEquals(2, text.size)
        val latest = text.last().getJSONObject("payload")
        assertEquals(true, latest.getBoolean("enabled"))
        assertEquals("en", latest.getString("language"))
        assertEquals("subtitles", latest.getString("kind"))
        assertEquals(true, latest.getBoolean("forced"))

        // Audio selection did not change, so only the initial audio event was sent.
        assertEquals(1, bodies.ofEvent("audio_track_changed").size)
    }
}
