package com.analytics.sdk

/**
 * Accumulates the EPAS 0.8.0 QoS statistics for a single playback session: cumulative dropped
 * frames, a non-decreasing total frame count, and the current live-latency value.
 *
 * One instance is created per [VideoAnalyticsTracker], i.e. per session (one `sessionId`), so a
 * fresh instance already is the "reset on a new session" required by the spec — totals never
 * decrease within the life of one tracker.
 *
 * Every value follows the spec's "omit when unknown" rule: a field is only emitted when it can be
 * measured, never as `0`/`-1`/`null` standing in for "unknown". Kept free of ExoPlayer types so it
 * is unit-testable with plain JUnit (the live-latency sentinel mirrors
 * `androidx.media3.common.C.TIME_UNSET`, like [DurationNormalizer]).
 */
internal class QoSTracker {

    // Cumulative dropped video frames this session, from AnalyticsListener.onDroppedVideoFrames.
    private var droppedFrames: Long = 0L

    // Rendered-frame carry-forward. ExoPlayer resets videoDecoderCounters on each decoder re-init,
    // so a raw renderedOutputBufferCount can drop back to a small value; the pre-reset count is
    // added to a running base so the rendered total — and therefore totalFrames — never decreases.
    private var renderedBase: Long = 0L
    private var lastRendered: Long = 0L

    /** Add frames reported by `AnalyticsListener.onDroppedVideoFrames` (its count is never negative). */
    fun addDroppedFrames(count: Int) {
        if (count > 0) droppedFrames += count.toLong()
    }

    /** Cumulative dropped frames this session. */
    fun droppedFrames(): Long = droppedFrames

    /**
     * Total decoded frames (dropped + rendered) given the current decoder [rendered] count
     * (`renderedOutputBufferCount`), or null when the decoder counters are unavailable (so the
     * caller omits `totalFrames`). Carries the rendered count forward across decoder re-inits so the
     * result never decreases. Must be called at most once per reported value, as it advances the
     * carry-forward state.
     */
    fun totalFrames(rendered: Int?): Long? {
        if (rendered == null) return null
        val current = rendered.toLong().coerceAtLeast(0L)
        if (current < lastRendered) {
            // The decoder was re-initialised and its counter reset; keep the frames already counted.
            renderedBase += lastRendered
        }
        lastRendered = current
        return droppedFrames + renderedBase + current
    }

    companion object {
        /** Mirrors `androidx.media3.common.C.TIME_UNSET` so this class stays ExoPlayer-free. */
        const val TIME_UNSET: Long = Long.MIN_VALUE + 1

        /**
         * The live latency to report in a heartbeat, or null to omit it. Only live content carries
         * it; the value is [currentLiveOffset] in ms unless that is `C.TIME_UNSET` or negative, in
         * which case it is omitted (never sent as `0`/`-1`). Never reported on `stopped`.
         */
        fun liveLatencyMs(isLive: Boolean, currentLiveOffset: Long): Long? {
            if (!isLive) return null
            if (currentLiveOffset == TIME_UNSET || currentLiveOffset < 0) return null
            return currentLiveOffset
        }
    }
}
