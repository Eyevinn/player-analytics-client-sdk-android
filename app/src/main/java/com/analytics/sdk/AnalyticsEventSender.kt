package com.analytics.sdk

import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Responsible for sending analytics events to a configured endpoint
 */
class AnalyticsEventSender internal constructor(
    private val eventSinkUrl: String,
    private val transport: (url: String, body: String) -> String?
) {
    constructor(eventSinkUrl: String = DEFAULT_EVENT_SINK_URL) : this(eventSinkUrl, ::postJson)

    private val sessionId: String = UUID.randomUUID().toString()
    private val TAG = "AnalyticsEventSender"

    // EPAS 0.8.0 QoS gate. Set from the `init` response's `epasVersion` (see [sendToEventSink]):
    // true only when the eventsink advertised >= 0.8.0. Written and read solely on the single
    // [sendQueue] thread, after `init` and before any later event, so no synchronisation is needed
    // and a pre-0.8.0 sink keeps getting byte-identical heartbeat/stopped events.
    private var sendsQoS: Boolean = false

    // EPAS 0.9.0 track-changed gate. Set from the `init` response's `epasVersion` alongside
    // [sendsQoS]: true only when the eventsink advertised >= 0.9.0. Written and read solely on the
    // single [sendQueue] thread, so a pre-0.9.0 sink never receives audio_track_changed /
    // text_track_changed.
    private var sendsTracks: Boolean = false

    // Last track-changed payload sent per type, as its JSON string, for de-duplication.
    // `onTracksChanged` fires on every timeline/period change, so only a payload that differs from
    // the last one sent for that type goes on the wire. Touched solely on the [sendQueue] thread.
    private var lastAudioTrackPayload: String? = null
    private var lastTextTrackPayload: String? = null

    // Events are posted one at a time, in the order they were sent, so the eventsink receives a
    // session's events in sequence (init first, buffered before loaded before playing). One thread
    // per event let them arrive in any order (#19).
    private val sendQueue: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "epas-event-sender").apply { isDaemon = true }
    }

    companion object {
        const val DEFAULT_EVENT_SINK_URL: String = "https://default.url"
        private const val TIMEOUT_MS = 10_000

        private fun postJson(url: String, body: String): String? {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            try {
                connection.outputStream.use { os -> os.write(body.toByteArray(Charsets.UTF_8)) }
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    Log.w("AnalyticsEventSender", "Event sink returned error code: $responseCode")
                }
                // Returned so the caller can read the init response's `epasVersion` (QoS gate).
                val stream = if (responseCode in 200..299) connection.inputStream else connection.errorStream
                return stream?.use { it.readBytes().toString(Charsets.UTF_8) }
            } finally {
                connection.disconnect()
            }
        }
    }

    /**
     * Send a generic event with provided parameters
     */
    fun sendEvent(
        eventType: AnalyticsEventType,
        timestamp: Long,
        playhead: Long,
        duration: Long,
        payload: JSONObject? = null
    ) {
        try {
            val eventJson = JSONObject().apply {
                put("event", eventType.value)
                put("sessionId", sessionId)
                put("timestamp", timestamp)
                put("playhead", playhead)
                put("duration", duration)
                payload?.let { put("payload", it) }
            }
            Log.d(TAG, "Sending event: $eventJson")
            sendToEventSink(eventJson)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending event", e)
        }
    }

    /**
     * Send initialization event
     */
    fun sendInitEvent(expectedStartTime: Long) {
        sendEvent(AnalyticsEventType.INIT, System.currentTimeMillis(), expectedStartTime, -1)
    }

    /**
     * Send metadata about the content being played.
     *
     * [timeZone] defaults to the device's current time zone id (e.g. "Europe/Stockholm"), which
     * lets the dashboard derive the viewer's country. The app can override it with any IANA zone id.
     */
    @Throws(JSONException::class)
    fun sendMetadataEvent(
        isLive: Boolean,
        contentTitle: String?,
        deviceType: String,
        deviceModel: String? = null,
        timeZone: String = TimeZone.getDefault().id,
        platform: String = PlatformInfo.PLATFORM_ANDROID,
        contentId: String? = null
    ) {
        val payload = JSONObject().apply {
            put("live", isLive)
            put("contentTitle", contentTitle)
            // Omitted from the payload when null (like deviceModel): never send an empty string.
            contentId?.let { put("contentId", it) }
            put("deviceType", deviceType)
            deviceModel?.let { put("deviceModel", it) }
            put("timeZone", timeZone)
            put("platform", platform)
        }
        sendEvent(AnalyticsEventType.METADATA, System.currentTimeMillis(), 0, 0, payload)
    }

    /**
     * Send heartbeat event indicating ongoing playback.
     *
     * [qosPayload] carries the optional EPAS 0.8.0 QoS fields (`droppedFrames`, `totalFrames`,
     * `liveLatencyMs`). It is attached only when the eventsink advertised `epasVersion` >= 0.8.0
     * (see the init gate) and is non-empty; otherwise the heartbeat is byte-identical to a
     * pre-0.8.0 heartbeat. The gate is evaluated on the send thread, after `init`.
     */
    fun sendHeartbeatEvent(playhead: Long, duration: Long, qosPayload: JSONObject? = null) {
        sendGatedEvent(AnalyticsEventType.HEARTBEAT, System.currentTimeMillis(), playhead, duration) { qosOpen ->
            if (qosOpen) qosPayload?.takeIf { it.length() > 0 } else null
        }
    }

    /**
     * Send event when content begins loading
     */
    fun sendLoadingEvent() {
        sendEvent(AnalyticsEventType.LOADING, System.currentTimeMillis(), 0, 0)
    }

    /**
     * Send event when content has loaded
     */
    fun sendLoadedEvent(playhead: Long, duration: Long) {
        sendEvent(AnalyticsEventType.LOADED, System.currentTimeMillis(), playhead, duration)
    }

    /**
     * Send event when content begins playing
     */
    fun sendPlayingEvent(playhead: Long, duration: Long) {
        sendEvent(AnalyticsEventType.PLAYING, System.currentTimeMillis(), playhead, duration)
    }

    /**
     * Send event when content is paused
     */
    fun sendPausedEvent(playhead: Long, duration: Long) {
        sendEvent(AnalyticsEventType.PAUSED, System.currentTimeMillis(), playhead, duration)
    }

    /**
     * Send event when content begins buffering
     */
    fun sendBufferingEvent(playhead: Long, duration: Long) {
        sendEvent(AnalyticsEventType.BUFFERING, System.currentTimeMillis(), playhead, duration)
    }

    /**
     * Send event when content finishes buffering
     */
    fun sendBufferedEvent(playhead: Long, duration: Long) {
        sendEvent(AnalyticsEventType.BUFFERED, System.currentTimeMillis(), playhead, duration)
    }

    /**
     * Send event when user begins seeking
     */
    fun sendSeekingEvent(playhead: Long, duration: Long) {
        sendEvent(AnalyticsEventType.SEEKING, System.currentTimeMillis(), playhead, duration)
    }

    /**
     * Send event when seeking is completed
     */
    fun sendSeekedEvent(playhead: Long, duration: Long) {
        sendEvent(AnalyticsEventType.SEEKED, System.currentTimeMillis(), playhead, duration)
    }

    /**
     * Send event when video bitrate changes
     */
    @Throws(JSONException::class)
    fun sendBitrateChangedEvent(
        playhead: Long,
        duration: Long,
        bitrate: Int,
        width: Int? = null,
        height: Int? = null,
        videoBitrate: Int? = null,
        audioBitrate: Int? = null
    ) {
        val payload = JSONObject().apply {
            put("bitrate", bitrate)
            width?.let { put("width", it) }
            height?.let { put("height", it) }
            videoBitrate?.let { put("videoBitrate", it) }
            audioBitrate?.let { put("audioBitrate", it) }
        }
        sendEvent(AnalyticsEventType.BITRATE_CHANGED, System.currentTimeMillis(), playhead, duration, payload)
    }

    /**
     * Send an EPAS 0.9.0 `audio_track_changed` event. [payload] is built by the caller (see
     * [TrackSelectionReader]) and carries `enabled` plus only the known optional fields. It is put
     * on the wire only when the eventsink advertised `epasVersion` >= 0.9.0 (the init gate) and the
     * selected audio track differs from the one last reported this session; otherwise this is a
     * no-op, so a pre-0.9.0 sink stays byte-identical.
     */
    fun sendAudioTrackChangedEvent(playhead: Long, duration: Long, payload: JSONObject) {
        sendTrackChangedEvent(AnalyticsEventType.AUDIO_TRACK_CHANGED, playhead, duration, payload)
    }

    /**
     * Send an EPAS 0.9.0 `text_track_changed` event. Same gate and per-type de-duplication as
     * [sendAudioTrackChangedEvent]; [payload] carries `enabled` plus only the known optional fields.
     */
    fun sendTextTrackChangedEvent(playhead: Long, duration: Long, payload: JSONObject) {
        sendTrackChangedEvent(AnalyticsEventType.TEXT_TRACK_CHANGED, playhead, duration, payload)
    }

    /**
     * Assemble and POST a track-changed event on the send thread, honouring the EPAS 0.9.0 gate and
     * de-duplicating against the last payload sent for the same type. The gate and the last-payload
     * state are read/written only here (on the single [sendQueue] thread), after `init` has set
     * [sendsTracks]. [timestamp] is captured now so it reflects when the change occurred.
     */
    private fun sendTrackChangedEvent(
        eventType: AnalyticsEventType,
        playhead: Long,
        duration: Long,
        payload: JSONObject
    ) {
        val timestamp = System.currentTimeMillis()
        val body = payload.toString()
        val isAudio = eventType == AnalyticsEventType.AUDIO_TRACK_CHANGED
        sendQueue.execute {
            try {
                // Gate closed (pre-0.9.0 sink, or missing/old epasVersion): send nothing.
                if (!sendsTracks) return@execute
                // Unchanged selection since the last event of this type: nothing to report.
                val last = if (isAudio) lastAudioTrackPayload else lastTextTrackPayload
                if (body == last) return@execute
                if (isAudio) lastAudioTrackPayload = body else lastTextTrackPayload = body

                val eventJson = JSONObject().apply {
                    put("event", eventType.value)
                    put("sessionId", sessionId)
                    put("timestamp", timestamp)
                    put("playhead", playhead)
                    put("duration", duration)
                    put("payload", payload)
                }
                Log.d(TAG, "Sending event: $eventJson")
                transport(eventSinkUrl, eventJson.toString())
            } catch (e: Exception) {
                Log.e(TAG, "Error sending event", e)
            }
        }
    }

    /**
     * Send event when playback stops.
     *
     * [reason] is always sent. [droppedFrames] and [totalFrames] are the optional EPAS 0.8.0 QoS
     * fields; each is added next to `reason` only when known (non-null) and the eventsink advertised
     * `epasVersion` >= 0.8.0. There is no live-latency field on `stopped`. When the gate is closed
     * the payload is byte-identical to a pre-0.8.0 `stopped` (just `reason`).
     */
    @Throws(JSONException::class)
    fun sendStoppedEvent(
        playhead: Long,
        duration: Long,
        reason: String?,
        droppedFrames: Long? = null,
        totalFrames: Long? = null
    ) {
        sendGatedEvent(AnalyticsEventType.STOPPED, System.currentTimeMillis(), playhead, duration) { qosOpen ->
            JSONObject().apply {
                put("reason", reason)
                if (qosOpen) {
                    droppedFrames?.let { put("droppedFrames", it) }
                    totalFrames?.let { put("totalFrames", it) }
                }
            }
        }
    }

    /**
     * Send event when an error occurs
     */
    @Throws(JSONException::class)
    fun sendErrorEvent(
        playhead: Long,
        duration: Long,
        category: String?,
        code: String?,
        message: String?
    ) {
        val payload = JSONObject().apply {
            put("category", category)
            put("code", code)
            put("message", message)
        }
        sendEvent(AnalyticsEventType.ERROR, System.currentTimeMillis(), playhead, duration, payload)
    }

    private fun sendToEventSink(eventJson: JSONObject) {
        val body = eventJson.toString()
        val isInit = eventJson.optString("event") == AnalyticsEventType.INIT.value
        sendQueue.execute {
            try {
                val response = transport(eventSinkUrl, body)
                // The eventsink advertises the spec version it accepts in the init response; that
                // opens the QoS gate for the rest of the session. Runs before any heartbeat/stopped
                // because [sendQueue] is single-threaded and init is enqueued first.
                if (isInit) {
                    sendsQoS = EpasVersion.supportsQoS(response)
                    sendsTracks = EpasVersion.supportsTracks(response)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send event to sink", e)
            }
        }
    }

    /**
     * Assemble and POST an event whose payload depends on the EPAS 0.8.0 QoS gate. [buildPayload]
     * runs on the send thread — after `init` has set [sendsQoS] — and receives the gate state,
     * returning the payload to attach (or null for no payload). This keeps the gate decision ordered
     * after the init response rather than racing it on the caller's thread.
     */
    private fun sendGatedEvent(
        eventType: AnalyticsEventType,
        timestamp: Long,
        playhead: Long,
        duration: Long,
        buildPayload: (qosOpen: Boolean) -> JSONObject?
    ) {
        sendQueue.execute {
            try {
                val payload = buildPayload(sendsQoS)
                val eventJson = JSONObject().apply {
                    put("event", eventType.value)
                    put("sessionId", sessionId)
                    put("timestamp", timestamp)
                    put("playhead", playhead)
                    put("duration", duration)
                    payload?.let { put("payload", it) }
                }
                Log.d(TAG, "Sending event: $eventJson")
                transport(eventSinkUrl, eventJson.toString())
            } catch (e: Exception) {
                Log.e(TAG, "Error sending event", e)
            }
        }
    }
}
