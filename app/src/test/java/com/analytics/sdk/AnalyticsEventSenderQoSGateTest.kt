package com.analytics.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies the EPAS 0.8.0 QoS gate in [AnalyticsEventSender]: the `droppedFrames`/`totalFrames`/
 * `liveLatencyMs` fields are sent only when the eventsink's `init` response advertised
 * `epasVersion` >= 0.8.0. Otherwise heartbeat and stopped are byte-identical to the pre-0.8.0 SDK.
 */
class AnalyticsEventSenderQoSGateTest {

    /** The candidate QoS payload a heartbeat would carry once the gate is open. */
    private fun qosPayload(): JSONObject = JSONObject().apply {
        put("droppedFrames", 7L)
        put("totalFrames", 1007L)
        put("liveLatencyMs", 8200L)
    }

    /**
     * Drive init -> heartbeat -> stopped through a sender whose transport returns [initResponse] for
     * the init POST, and return the captured (heartbeat, stopped) bodies. The single-threaded send
     * queue guarantees the init response (and therefore the gate) is processed before the later two.
     */
    private fun driveAndCapture(initResponse: String?): Pair<JSONObject, JSONObject> {
        val bodies = Collections.synchronizedList(mutableListOf<String>())
        val latch = CountDownLatch(3)
        val sender = AnalyticsEventSender("https://sink.test/") { _, body ->
            bodies += body
            latch.countDown()
            if (JSONObject(body).getString("event") == "init") initResponse else null
        }

        sender.sendInitEvent(0L)
        sender.sendHeartbeatEvent(1_000L, -1L, qosPayload())
        sender.sendStoppedEvent(2_000L, -1L, "ended", droppedFrames = 7L, totalFrames = 1007L)

        assertTrue("events were not all sent in time", latch.await(5, TimeUnit.SECONDS))
        val parsed = bodies.map { JSONObject(it) }
        val heartbeat = parsed.first { it.getString("event") == "heartbeat" }
        val stopped = parsed.first { it.getString("event") == "stopped" }
        return heartbeat to stopped
    }

    private fun assertByteIdenticalToPre080(heartbeat: JSONObject, stopped: JSONObject) {
        // Heartbeat: no payload key at all, exactly as the pre-0.8.0 SDK.
        assertFalse("heartbeat must carry no payload when the gate is closed", heartbeat.has("payload"))
        // Stopped: payload is exactly { "reason": ... } — reason stays, no QoS keys.
        val payload = stopped.getJSONObject("payload")
        assertEquals(setOf("reason"), payload.keys().asSequence().toSet())
        assertEquals("ended", payload.getString("reason"))
    }

    @Test
    fun `epasVersion 0_7_0 keeps heartbeat and stopped byte-identical to today`() {
        val (heartbeat, stopped) = driveAndCapture("""{"epasVersion":"0.7.0"}""")
        assertByteIdenticalToPre080(heartbeat, stopped)
    }

    @Test
    fun `missing epasVersion keeps heartbeat and stopped byte-identical to today`() {
        val (heartbeat, stopped) = driveAndCapture("""{"status":"ok"}""")
        assertByteIdenticalToPre080(heartbeat, stopped)
    }

    @Test
    fun `non-JSON init response keeps heartbeat and stopped byte-identical to today`() {
        val (heartbeat, stopped) = driveAndCapture("not json")
        assertByteIdenticalToPre080(heartbeat, stopped)
    }

    @Test
    fun `epasVersion 0_8_0 adds the QoS fields to heartbeat and stopped`() {
        val (heartbeat, stopped) = driveAndCapture("""{"epasVersion":"0.8.0"}""")

        val hb = heartbeat.getJSONObject("payload")
        assertEquals(7L, hb.getLong("droppedFrames"))
        assertEquals(1007L, hb.getLong("totalFrames"))
        assertEquals(8200L, hb.getLong("liveLatencyMs"))

        val st = stopped.getJSONObject("payload")
        assertEquals("ended", st.getString("reason"))
        assertEquals(7L, st.getLong("droppedFrames"))
        assertEquals(1007L, st.getLong("totalFrames"))
        // No live-latency field on stopped.
        assertFalse(st.has("liveLatencyMs"))
    }
}
