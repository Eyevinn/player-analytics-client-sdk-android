package com.analytics.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [QoSTracker], the EPAS 0.8.0 QoS accumulator. Pure JVM JUnit — no ExoPlayer
 * runtime. [QoSTracker.TIME_UNSET] mirrors `androidx.media3.common.C.TIME_UNSET`.
 */
class QoSTrackerTest {

    @Test
    fun `dropped frames accumulate across callbacks`() {
        val qos = QoSTracker()

        // Two onDroppedVideoFrames callbacks reporting 3 then 4 frames.
        qos.addDroppedFrames(3)
        qos.addDroppedFrames(4)

        assertEquals(7L, qos.droppedFrames())
    }

    @Test
    fun `totalFrames stays non-decreasing when the decoder counter resets`() {
        val qos = QoSTracker()
        qos.addDroppedFrames(7)

        // First read: 7 dropped + 100 rendered.
        val first = qos.totalFrames(100)
        assertEquals(107L, first)

        // Decoder re-init: renderedOutputBufferCount resets to a small value. The carried-forward
        // rendered count must keep totalFrames from decreasing.
        val afterReset = qos.totalFrames(5)
        assertEquals(112L, afterReset) // 7 dropped + 100 carried + 5 new
        assertTrue("totalFrames must never decrease", (afterReset ?: 0L) >= (first ?: 0L))
    }

    @Test
    fun `totalFrames is omitted when the decoder counters are unavailable`() {
        val qos = QoSTracker()
        qos.addDroppedFrames(2)

        assertNull(qos.totalFrames(null))
    }

    @Test
    fun `live latency is the current live offset for a live item`() {
        assertEquals(8200L, QoSTracker.liveLatencyMs(isLive = true, currentLiveOffset = 8200L))
    }

    @Test
    fun `live latency is omitted for an unknown offset or VOD`() {
        // C.TIME_UNSET -> omitted.
        assertNull(QoSTracker.liveLatencyMs(isLive = true, currentLiveOffset = QoSTracker.TIME_UNSET))
        // Negative offset -> omitted (never sent as -1).
        assertNull(QoSTracker.liveLatencyMs(isLive = true, currentLiveOffset = -1L))
        // VOD -> omitted even with a real offset value.
        assertNull(QoSTracker.liveLatencyMs(isLive = false, currentLiveOffset = 8200L))
    }
}
