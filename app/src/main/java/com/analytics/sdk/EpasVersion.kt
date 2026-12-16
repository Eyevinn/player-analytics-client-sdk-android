package com.analytics.sdk

import org.json.JSONException
import org.json.JSONObject

/**
 * Reads the eventsink's advertised EPAS version from an `init` response and decides whether this
 * session may send the EPAS 0.8.0 QoS fields (heartbeat/stopped `droppedFrames`, `totalFrames`
 * and heartbeat `liveLatencyMs`) and the EPAS 0.9.0 `audio_track_changed` / `text_track_changed`
 * events.
 *
 * The web and Swift SDKs gate the same fields the same way — a semantic-version compare of the
 * init response's `epasVersion` against `0.8.0`. A missing, unparseable or older `epasVersion`
 * disables the fields, so the SDK stays byte-identical against a pre-0.8.0 eventsink that would
 * reject an unknown payload with HTTP 400.
 *
 * Kept free of ExoPlayer types so it is unit-testable with plain JUnit.
 */
internal object EpasVersion {

    // First EPAS version whose eventsink accepts the heartbeat/stopped QoS fields.
    private val QOS_MINIMUM = intArrayOf(0, 8, 0)

    // First EPAS version whose eventsink accepts the audio_track_changed / text_track_changed events.
    private val TRACKS_MINIMUM = intArrayOf(0, 9, 0)

    /**
     * True when [initResponseBody] is JSON advertising an `epasVersion` >= 0.8.0. Missing,
     * unparseable or older versions return false.
     */
    fun supportsQoS(initResponseBody: String?): Boolean {
        val version = parse(initResponseBody) ?: return false
        return compare(version, QOS_MINIMUM) >= 0
    }

    /**
     * True when [initResponseBody] is JSON advertising an `epasVersion` >= 0.9.0. Missing,
     * unparseable or older versions return false, so a pre-0.9.0 eventsink never receives the
     * track-changed events.
     */
    fun supportsTracks(initResponseBody: String?): Boolean {
        val version = parse(initResponseBody) ?: return false
        return compare(version, TRACKS_MINIMUM) >= 0
    }

    /**
     * Parse `epasVersion` ("MAJOR.MINOR.PATCH"; any pre-release/build suffix is ignored, missing
     * components default to 0) from a JSON body into `[major, minor, patch]`. Returns null when the
     * body is blank, is not JSON, carries no `epasVersion`, or the version is non-numeric.
     */
    internal fun parse(initResponseBody: String?): IntArray? {
        if (initResponseBody.isNullOrBlank()) return null
        val raw = try {
            JSONObject(initResponseBody).optString("epasVersion", "")
        } catch (e: JSONException) {
            return null
        }
        if (raw.isBlank()) return null
        val core = raw.trim().substringBefore('-').substringBefore('+')
        val parts = core.split('.')
        return try {
            intArrayOf(
                parts.getOrNull(0)?.takeIf { it.isNotBlank() }?.toInt() ?: 0,
                parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.toInt() ?: 0,
                parts.getOrNull(2)?.takeIf { it.isNotBlank() }?.toInt() ?: 0
            )
        } catch (e: NumberFormatException) {
            null
        }
    }

    private fun compare(a: IntArray, b: IntArray): Int {
        for (i in 0 until 3) {
            val c = a[i].compareTo(b[i])
            if (c != 0) return c
        }
        return 0
    }
}
