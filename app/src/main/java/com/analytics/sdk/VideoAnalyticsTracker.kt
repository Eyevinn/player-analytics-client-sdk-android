package com.analytics.sdk

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AdOverlayInfo
import androidx.media3.common.AdPlaybackState
import androidx.media3.common.AdViewProvider
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaItem.AdsConfiguration
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsInterstitialsAdsLoader
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.TimeZone

/**
 * Unified tracker that monitors an ExoPlayer instance for both video analytics
 * and SGAI ad tracking events
 */
@OptIn(UnstableApi::class)
class VideoAnalyticsTracker private constructor(
    private val context: Context,
    private val player: ExoPlayer,
    private val eventSender: AnalyticsEventSender,
    private val config: Configuration
) {
    private val TAG = "VideoAnalyticsTracker"

    // Current content metadata. Seeded from the build-time config, but mutable so an app that
    // plays a second item in the same tracker can report the new title/id via [setContent].
    private var currentContentTitle: String? = config.contentTitle
    private var currentContentId: String? = config.contentId

    // Video analytics state
    private val sequencer = PlaybackEventSequencer()
    private val seekTracker = SeekEventTracker()
    private val stoppedOnce = StoppedOnce()

    // EPAS 0.8.0 QoS stats for this session (dropped/total frames, live latency). A fresh instance
    // per tracker already resets the totals for the new session; the sender only puts these fields
    // on the wire when the eventsink advertised epasVersion >= 0.8.0.
    private val qos = QoSTracker()

    // SGAI ad tracking state
    private var playerViewContainer: ViewGroup? = null
    private var adExtractor: SGAIAdTrackingUrlsExtractor? = SGAIAdTrackingUrlsExtractor()
    private val sentTrackingEvents: MutableMap<String, MutableSet<String>> = mutableMapOf()
    private var wasPlayingBeforePause = false
    private var isCurrentlyPaused = false
    private val activePods: MutableSet<String> = mutableSetOf()
    private val impressionSender = SGAIAdImpressionSender()
    private var currentAdKey: String? = null
    private var lastAdQuartile = 0
    private val processedAdIds = mutableSetOf<String>()

    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val adProgressHandler = Handler(Looper.getMainLooper())

    // SGAI ad components
    private val adsLoader: HlsInterstitialsAdsLoader = HlsInterstitialsAdsLoader(context)

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            eventSender.sendHeartbeatEvent(player.currentPosition, normalizedDuration(), buildQoSPayload())
            heartbeatHandler.postDelayed(this, config.heartbeatIntervalMs)
        }
    }

    /**
     * Current player duration mapped onto the EPAS wire contract. ExoPlayer reports
     * `C.TIME_UNSET` for unknown duration (the normal state for a live stream); the spec
     * expects `-1` for unknown, so every send site reads duration through this helper rather
     * than forwarding the raw sentinel. See [DurationNormalizer].
     */
    private fun normalizedDuration(): Long = DurationNormalizer.normalizeDuration(player.duration)

    /**
     * Build the EPAS 0.8.0 QoS payload for a heartbeat: cumulative `droppedFrames`, the
     * non-decreasing `totalFrames` (omitted when the decoder counters are unavailable), and
     * `liveLatencyMs` for live content (omitted for VOD or when unknown). Each field is omitted when
     * it cannot be measured — never sent as 0/-1. The sender attaches this payload only when the
     * eventsink advertised epasVersion >= 0.8.0, so building it unconditionally here is safe.
     */
    private fun buildQoSPayload(): JSONObject = JSONObject().apply {
        put("droppedFrames", qos.droppedFrames())
        qos.totalFrames(renderedFrameCount())?.let { put("totalFrames", it) }
        QoSTracker.liveLatencyMs(player.isCurrentMediaItemLive, player.currentLiveOffset)
            ?.let { put("liveLatencyMs", it) }
    }

    /**
     * `renderedOutputBufferCount` from the player's current video decoder counters, or null when the
     * counters are unavailable (so `totalFrames` is omitted). `ensureUpdated()` flushes any pending
     * counts before the read.
     */
    private fun renderedFrameCount(): Int? {
        val counters = player.videoDecoderCounters ?: return null
        counters.ensureUpdated()
        return counters.renderedOutputBufferCount
    }

    private val adProgressRunnable = object : Runnable {
        override fun run() {
            trackAdQuartiles()
            adProgressHandler.postDelayed(this, 250)
        }
    }

    /**
     * Configuration options for the tracker
     */
    data class Configuration(
        val contentTitle: String? = null,
        val contentId: String? = null,
        val isLive: Boolean = false,
        /**
         * Override for the reported device type. `null` (the default) means the SDK derives a device
         * class (`mobile` / `tablet` / `tv`) on the device via [DeviceClass.detect], matching the
         * web and iOS/Swift SDKs. Set a non-null value to report free text instead.
         */
        val deviceType: String? = null,
        val heartbeatIntervalMs: Long = 30_000L,
        val enableSGAITracking: Boolean = false,
        val timeZone: String = TimeZone.getDefault().id
    )

    init {
        setupPlayerListeners()
        if (config.enableSGAITracking) {
            setupSGAIAdTracking()
        }
        initializeTracking()
    }

    /**
     * Builder class for creating VideoAnalyticsTracker instances
     */
    class Builder(private val context: Context, private val player: ExoPlayer) {
        private var eventSinkUrl: String = AnalyticsEventSender.DEFAULT_EVENT_SINK_URL
        private var contentTitle: String? = null
        private var contentId: String? = null
        private var isLive: Boolean = false
        private var deviceType: String? = null
        private var heartbeatIntervalMs: Long = 30_000L
        private var enableSGAITracking: Boolean = false
        private var timeZone: String = TimeZone.getDefault().id

        fun setEventSinkUrl(url: String) = apply { this.eventSinkUrl = url }
        fun setContentTitle(title: String?) = apply { this.contentTitle = title }

        /**
         * Set the content id reported in metadata (EPAS `contentId`). Defaults to null, in which
         * case no `contentId` is sent. Lets plays be grouped by content when two items share a
         * title. Can be changed later for a new item via [setContent].
         */
        fun setContentId(id: String?) = apply { this.contentId = id }

        /**
         * Override the reported device type with free text. When not called, the SDK reports a
         * derived device class (`mobile` / `tablet` / `tv`) — see [Configuration.deviceType].
         */
        fun setDeviceType(deviceType: String) = apply { this.deviceType = deviceType }
        fun setHeartbeatInterval(intervalMs: Long) = apply { this.heartbeatIntervalMs = intervalMs }
        fun enableSGAIAdTracking(enable: Boolean) = apply { this.enableSGAITracking = enable }

        /**
         * Override the time zone id reported in metadata. Defaults to the device's current time
         * zone. Pass an IANA zone id (e.g. "Europe/Stockholm").
         */
        fun setTimeZone(timeZone: String) = apply { this.timeZone = timeZone }

        fun build(): VideoAnalyticsTracker {
            val eventSender = AnalyticsEventSender(eventSinkUrl)
            val config = Configuration(contentTitle, contentId, isLive, deviceType, heartbeatIntervalMs, enableSGAITracking, timeZone)
            return VideoAnalyticsTracker(context, player, eventSender, config)
        }
    }

    private fun setupPlayerListeners() {
        player.addListener(object : Player.Listener {
            private var lastAdIndex = -1
            private var lastAdGroupIndex = -1

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        // Buffering caused by an in-progress seek is part of the seek, not a
                        // separate `buffering`/`buffered` (EPAS), so it is suppressed here.
                        if ((!config.enableSGAITracking || !player.isPlayingAd) && !seekTracker.isSeeking) {
                            send(sequencer.onBuffering())
                        }
                    }
                    Player.STATE_READY -> {
                        // `playing` is sent only from onIsPlayingChanged (PlaybackEventSequencer).
                        if (!config.enableSGAITracking || !player.isPlayingAd) {
                            if (seekTracker.onReady()) {
                                // The seek has finished: `seeked` carries the new position. No
                                // `buffered` is sent for the seek's own buffering.
                                eventSender.sendSeekedEvent(player.currentPosition, normalizedDuration())
                            } else {
                                send(sequencer.onReady())
                            }
                        }
                    }
                    Player.STATE_ENDED -> {
                        if (!config.enableSGAITracking || !player.isPlayingAd) {
                            sendStoppedOnce(StopReason.ENDED)
                        }
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (config.enableSGAITracking && player.isPlayingAd) {
                    // Handle SGAI ad pause/resume
                    if (!isPlaying && wasPlayingBeforePause) {
                        handleAdPause()
                    } else if (isPlaying && isCurrentlyPaused) {
                        handleAdResume()
                    }
                    wasPlayingBeforePause = isPlaying
                } else if (!config.enableSGAITracking || !player.isPlayingAd) {
                    // Handle regular video playback
                    send(
                        sequencer.onIsPlayingChanged(
                            isPlaying,
                            bufferingState = player.playbackState == Player.STATE_BUFFERING,
                            ended = player.playbackState == Player.STATE_ENDED
                        )
                    )
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                // EPAS 0.9.0 audio_track_changed / text_track_changed. onTracksChanged fires on
                // every timeline/period change, including inserted ad periods; a change during an
                // ad must not report a content track switch, so it is skipped. The sender de-dupes
                // unchanged selections, so the first call after `loaded` sends both events (the
                // initial selection) and later identical snapshots send nothing. The sender also
                // gates on epasVersion >= 0.9.0, so building the payloads here is always safe.
                if (player.isPlayingAd) return
                val playhead = player.currentPosition
                val duration = normalizedDuration()
                eventSender.sendAudioTrackChangedEvent(playhead, duration, TrackSelectionReader.audioPayload(tracks))
                eventSender.sendTextTrackChangedEvent(playhead, duration, TrackSelectionReader.textPayload(tracks))
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val manifest = player.currentManifest
                if (manifest is HlsManifest) {
                    val isLive = manifest.mediaPlaylist.playlistType == HlsMediaPlaylist.PLAYLIST_TYPE_EVENT
                    val isVod = manifest.mediaPlaylist.playlistType == HlsMediaPlaylist.PLAYLIST_TYPE_VOD
                    Log.d(TAG, "HLS Manifest is Live? $isLive or VoD $isVod")

                    for (ad in manifest.mediaPlaylist.interstitials) {
                        Log.d(TAG, "Found interstitial ad: ${ad.id}")

                        // Skip if we've already processed this ad
                        if (processedAdIds.contains(ad.id)) {
                            Log.d(TAG, "Ad ${ad.id} already processed, skipping")
                            continue
                        }
                        processedAdIds.add(ad.id)

                        // Extract the asset URI or asset list URI
                        val assetUri = ad.assetUri
                        val assetListUri = ad.assetListUri

                        Log.d(TAG, "Ad tracking URLs: $assetUri or $assetListUri")

                        // Use the extractor to process the ad manifest
                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                val success = adExtractor?.extractTrackingUrls(assetListUri.toString(), ad.id)
                                if (success == true) {
                                    Log.d(TAG, "Successfully extracted tracking URLs for ad ${ad.id}")
                                    // Initialize sent events tracking for this ad
                                    val adIndex = manifest.mediaPlaylist.interstitials.indexOf(ad)
                                    val adKey = "${adExtractor?.currentAdsId}_0_${adIndex}"
                                    sentTrackingEvents[adKey] = mutableSetOf()
                                    Log.d(TAG, "Initialized tracking for ad key: $adKey")
                                } else {
                                    Log.w(TAG, "Failed to extract tracking URLs for ad ${ad.id}")
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error extracting tracking URLs for ad ${ad.id}: ${e.message}")
                            }
                        }
                    }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (config.enableSGAITracking && player.isPlayingAd) {
                    // Handle SGAI ad transitions (this is the KEY logic from original)
                    val adGroupIndex = player.currentAdGroupIndex
                    val adIndexInAdGroup = player.currentAdIndexInAdGroup

                    if (adGroupIndex != lastAdGroupIndex || adIndexInAdGroup != lastAdIndex) {
                        lastAdGroupIndex = adGroupIndex
                        lastAdIndex = adIndexInAdGroup
                        lastAdQuartile = 0
                        currentAdKey = "ad-session-1_${adGroupIndex}_${adIndexInAdGroup}"
                        isCurrentlyPaused = false

                        if (adIndexInAdGroup == 0) { // First ad in the pod
                            val podKey = "pod_ad-session-1_${adGroupIndex}"
                            activePods.add(podKey)
                            sendPodTrackingEvent(podKey, SGAIAdTrackingEvent.POD_START)
                        }

                        // Send ad start events
                        sendTrackingEvent(currentAdKey!!, SGAIAdTrackingEvent.IMPRESSION)
                        sendTrackingEvent(currentAdKey!!, SGAIAdTrackingEvent.START)
                        startAdProgressTracking()

                        Log.d(TAG, "Ad started via onPositionDiscontinuity: $currentAdKey")
                    }
                } else if (config.enableSGAITracking && lastAdGroupIndex != -1 || lastAdIndex != -1) {
                    lastAdGroupIndex = -1
                    lastAdIndex = -1
                    isCurrentlyPaused = false
                    stopAdProgressTracking()
                    Log.d(TAG, "Ad completed via onPositionDiscontinuity : adBreakId")
                } else if (!config.enableSGAITracking && reason == Player.DISCONTINUITY_REASON_SEEK) {
                    // EPAS: `seeking` carries the playhead *before* the seek. `oldPosition` holds
                    // the pre-seek position; `player.currentPosition` is already the target here.
                    // Scrubbing (a seek during a seek) keeps the first old position and emits a
                    // single `seeking`.
                    seekTracker.onSeek(oldPosition.positionMs)?.let { playhead ->
                        eventSender.sendSeekingEvent(playhead, normalizedDuration())
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                eventSender.sendErrorEvent(
                    player.currentPosition,
                    normalizedDuration(),
                    "playback",
                    error.errorCode.toString(),
                    error.message
                )
                // onPlayerError is fatal (the player stops), so the session ends here. EPAS: the
                // stopped after an error SHOULD carry reason "error".
                sendStoppedOnce(StopReason.ERROR)
            }
        })

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                // Cumulative over the session; reported as EPAS 0.8.0 `droppedFrames`.
                qos.addDroppedFrames(droppedFrames)
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?
            ) {
                if (!config.enableSGAITracking || !player.isPlayingAd) {
                    val bitrateKbps = format.bitrate / 1000
                    val width = format.width
                    val height = format.height

                    eventSender.sendBitrateChangedEvent(
                        player.currentPosition,
                        normalizedDuration(),
                        bitrateKbps,
                        width,
                        height
                    )
                }
            }

            override fun onPlayerStateChanged(
                eventTime: AnalyticsListener.EventTime,
                playWhenReady: Boolean,
                playbackState: Int
            ) {
                if (config.enableSGAITracking) {
                    when (playbackState) {
                        Player.STATE_READY -> {
                            if (player.isPlayingAd) {
                                val adGroupIndex = player.currentAdGroupIndex
                                val adIndexInAdGroup = player.currentAdIndexInAdGroup
                                val adKey = "ad-session-1_${adGroupIndex}_${adIndexInAdGroup}"

                                // Only send if this is a new ad
                                if (currentAdKey != adKey) {
                                    currentAdKey = adKey
                                }
                            }
                        }
                    }

                    // Handle ad pause/resume via AnalyticsListener
                    if (player.isPlayingAd) {
                        if (!playWhenReady && wasPlayingBeforePause) {
                            handleAdPause()
                        } else if (playWhenReady && isCurrentlyPaused) {
                            handleAdResume()
                        }
                    }
                    wasPlayingBeforePause = playWhenReady
                }
            }
        })
    }

    private fun send(events: List<PlaybackEventSequencer.Event>) {
        val playhead = player.currentPosition
        val duration = normalizedDuration()
        for (event in events) {
            when (event) {
                PlaybackEventSequencer.Event.BUFFERING -> eventSender.sendBufferingEvent(playhead, duration)
                PlaybackEventSequencer.Event.BUFFERED -> eventSender.sendBufferedEvent(playhead, duration)
                PlaybackEventSequencer.Event.LOADED -> eventSender.sendLoadedEvent(playhead, duration)
                PlaybackEventSequencer.Event.PLAYING -> eventSender.sendPlayingEvent(playhead, duration)
                PlaybackEventSequencer.Event.PAUSED -> eventSender.sendPausedEvent(playhead, duration)
            }
        }
    }

    private fun setupSGAIAdTracking() {
        adsLoader.addListener(object : HlsInterstitialsAdsLoader.Listener {

            override fun onStart(mediaItem: MediaItem, adsId: Any, adViewProvider: AdViewProvider) {
                Log.d(TAG, "Ad loader started - $adsId")
            }

            override fun onStop(mediaItem: MediaItem, adsId: Any, adPlaybackState: AdPlaybackState) {
                Log.d(TAG, "Ad loader stopped - $adsId")
            }

            override fun onContentTimelineChanged(
                mediaItem: MediaItem,
                adsId: Any,
                hlsContentTimeline: Timeline
            ) {
                Log.d(TAG, "Content timeline changed for $adsId: $hlsContentTimeline")
            }

            override fun onAdCompleted(
                mediaItem: MediaItem,
                adsId: Any,
                adGroupIndex: Int,
                adIndexInAdGroup: Int
            ) {
                Log.d(TAG, "AD COMPLETED for $adsId at group $adGroupIndex, index $adIndexInAdGroup")
                val adKey = "${adsId}_${adGroupIndex}_${adIndexInAdGroup}"

                sendTrackingEvent(adKey, SGAIAdTrackingEvent.COMPLETE)
                checkAndCompletePod(adGroupIndex)
            }

            override fun onPrepareCompleted(
                mediaItem: MediaItem,
                adsId: Any,
                adGroupIndex: Int,
                adIndexInAdGroup: Int
            ) {
                Log.d(TAG, "Ad prepared for $adsId at group $adGroupIndex, index $adIndexInAdGroup")
            }

            override fun onMetadata(
                mediaItem: MediaItem,
                adsId: Any,
                adGroupIndex: Int,
                adIndexInAdGroup: Int,
                metadata: Metadata
            ) {
                Log.d(TAG, "Ad metadata received for $adsId at group $adGroupIndex, index $adIndexInAdGroup: $metadata")
            }

            override fun onAssetListLoadStarted(
                mediaItem: MediaItem,
                adsId: Any,
                adGroupIndex: Int,
                adIndexInAdGroup: Int
            ) {
                Log.d(TAG, "Loading ad asset list for $adsId at group $adGroupIndex, index $adIndexInAdGroup")
            }

            override fun onAssetListLoadFailed(
                mediaItem: MediaItem,
                adsId: Any,
                adGroupIndex: Int,
                adIndexInAdGroup: Int,
                ioException: IOException?,
                cancelled: Boolean
            ) {
                val adKey = "${adsId}_${adGroupIndex}_${adIndexInAdGroup}"
                Log.e(TAG, "Failed to load ad asset list for $adKey", ioException)
            }

            override fun onAssetListLoadCompleted(
                mediaItem: MediaItem,
                adsId: Any,
                adGroupIndex: Int,
                adIndexInAdGroup: Int,
                assetList: HlsInterstitialsAdsLoader.AssetList
            ) {
                val adKey = "${adsId}_${adGroupIndex}_${adIndexInAdGroup}"
                Log.d(TAG, "Ad asset list loaded for ad $adKey - ${assetList.stringAttributes}")
            }
        })

        adsLoader.setPlayer(player)
    }

    private fun initializeTracking() {
        // Send initial video analytics events
        eventSender.sendInitEvent(0L)
        sendMetadata()
        eventSender.sendLoadingEvent()
    }

    /**
     * Send a `metadata` event for the current content, using the stable device fields. Shared by
     * [initializeTracking] and [setContent] so every metadata event reports the same
     * `deviceType`, `deviceModel`, `platform` and `timeZone`.
     */
    private fun sendMetadata() {
        eventSender.sendMetadataEvent(
            isLive = config.isLive,
            contentTitle = currentContentTitle,
            contentId = currentContentId,
            // No override set: report the derived device class, like the web and Swift SDKs.
            deviceType = config.deviceType ?: DeviceClass.detect(context).value,
            deviceModel = Build.MODEL,
            timeZone = config.timeZone,
            platform = PlatformInfo.platform(context)
        )
    }

    /**
     * Update the content id and title for a new item played by the same tracker, and send a fresh
     * `metadata` event reporting them. Use this when the app switches to a different item without
     * building a new tracker. A null [id] clears the reported content id (no `contentId` is sent).
     */
    fun setContent(id: String?, title: String?) {
        currentContentId = id
        currentContentTitle = title
        sendMetadata()
    }

    /**
     * Set the container for SGAI ad rendering (required for SGAI ad tracking)
     */
    fun setPlayerViewContainer(container: ViewGroup) {
        playerViewContainer = container
    }

    /**
     * Set main media item with optional SGAI ad support
     */
    fun setMainMediaItem(streamUrl: String) {
        if (config.enableSGAITracking) {
            val adViewProvider = object : AdViewProvider {
                override fun getAdViewGroup(): ViewGroup? = playerViewContainer
                override fun getAdOverlayInfos(): List<AdOverlayInfo> {
                    return playerViewContainer?.let {
                        listOf(AdOverlayInfo(it, AdOverlayInfo.PURPOSE_CONTROLS))
                    } ?: emptyList()
                }
            }

            val hlsMediaSourceFactory =
                HlsInterstitialsAdsLoader.AdsMediaSourceFactory(adsLoader, adViewProvider, context)

            // Create an media source from an HLS media item with ads configuration.
            val mediaSource =
                hlsMediaSourceFactory.createMediaSource(
                    MediaItem.Builder()
                        .setUri(streamUrl.toUri())
                        .setAdsConfiguration(
                            AdsConfiguration.Builder("hls://interstitials".toUri())
                                .setAdsId("playback-session-0")
                                .build()
                        )
                        .build()
                )

            player.setMediaSource(mediaSource)
        } else {
            val mediaItem = MediaItem.fromUri(streamUrl)
            player.setMediaItem(mediaItem)
        }

        player.prepare()
    }

    private fun handleAdPause() {
        currentAdKey?.let { adKey ->
            if (!isCurrentlyPaused) {
                isCurrentlyPaused = true
                sendTrackingEvent(adKey, SGAIAdTrackingEvent.PAUSE)
                Log.d(TAG, "Ad paused: $adKey")
            }
        }
    }

    private fun handleAdResume() {
        currentAdKey?.let { adKey ->
            if (isCurrentlyPaused) {
                isCurrentlyPaused = false
                sendTrackingEvent(adKey, SGAIAdTrackingEvent.RESUME)
                Log.d(TAG, "Ad resumed: $adKey")
            }
        }
    }

    private fun sendTrackingEvent(adKey: String, eventType: SGAIAdTrackingEvent) {
        val sentEvents = sentTrackingEvents.getOrPut(adKey) { mutableSetOf() }
        val eventTypeName = eventType.eventName

        val allPossibleKeys = listOf(
            eventTypeName,
            normalizeEventName(eventTypeName),
            mapEventName(eventTypeName),
            normalizeEventName(mapEventName(eventTypeName))
        ).distinct()

        val extractor = adExtractor ?: return
        val allTrackingUrls = extractor.getAllTrackingUrls()

        val mappedAdKey = allTrackingUrls.keys.find { it.contains(adKey) }
            ?: allTrackingUrls.keys.singleOrNull()
            ?: adKey

        val urls = allPossibleKeys
            .asSequence()
            .map { key ->
                extractor.getTrackingUrlsForAd(mappedAdKey)?.get(key) ?: emptyList()
            }
            .firstOrNull { it.isNotEmpty() } ?: emptyList()

        if (urls.isNotEmpty()) {
            Log.d(TAG, "Sending $eventType event for ad $adKey with ${urls.size} URLs")
            Log.d(TAG, "Event URLs: $urls")
            impressionSender.sendMultipleImpressions(urls, eventType, adKey)
            if (eventType != SGAIAdTrackingEvent.PAUSE && eventType != SGAIAdTrackingEvent.RESUME) {
                sentEvents.add(eventTypeName)
            }
        } else {
            Log.d(TAG, "Available keys in extractor: ${allTrackingUrls.keys}")
            Log.d(TAG, "Tried mapped key: $mappedAdKey")
        }
    }

    private fun sendPodTrackingEvent(podKey: String, eventType: SGAIAdTrackingEvent) {
        val extractor = adExtractor ?: return

        val allPossibleKeys = listOf(
            eventType.eventName,
            normalizeEventName(eventType.eventName),
            mapEventName(eventType.eventName),
            normalizeEventName(mapEventName(eventType.eventName))
        ).distinct()

        var urls: List<String> = emptyList()
        for (key in allPossibleKeys) {
            urls = extractor.getTrackingUrlsForAd(podKey)?.get(key) ?: emptyList()
            if (urls.isNotEmpty()) break
        }

        if (urls.isNotEmpty()) {
            Log.d(TAG, "Sending ${eventType.eventName} event for pod $podKey with ${urls.size} URLs")
            Log.d(TAG, "Pod Event URLs: $urls")
            impressionSender.sendMultipleImpressions(urls, eventType, podKey)
        } else {
            Log.d(TAG, "Available pod keys in extractor: ${extractor.getAllTrackingUrls().keys}")
        }
    }

    private fun checkAndCompletePod(adGroupIndex: Int) {
        val podKey = "pod_ad-session-1_${adGroupIndex}"
        if (activePods.contains(podKey)) {
            activePods.remove(podKey)
            sendPodTrackingEvent(podKey, SGAIAdTrackingEvent.POD_END)
            adExtractor?.sendPodEndTracking(podKey)
        }
    }

    private fun startAdProgressTracking() {
        adProgressHandler.post(adProgressRunnable)
    }

    private fun stopAdProgressTracking() {
        adProgressHandler.removeCallbacks(adProgressRunnable)
        lastAdQuartile = 0
    }

    private fun trackAdQuartiles() {
        if (!player.isPlayingAd || currentAdKey == null) {
            return
        }

        val duration = player.duration
        val position = player.currentPosition

        if (duration > 0 && position >= 0) {
            val progress = position.toFloat() / duration.toFloat()
            Log.d(TAG, "Ad progress: ${(progress * 100).toInt()}% ($position/$duration)")

            val quartile = when {
                progress >= 0.75f -> 3
                progress >= 0.5f -> 2
                progress >= 0.25f -> 1
                else -> 0
            }

            if (quartile > lastAdQuartile) {
                when (quartile) {
                    1 -> {
                        sendTrackingEvent(currentAdKey!!, SGAIAdTrackingEvent.FIRST_QUARTILE)
                        Log.d(TAG, "First quartile reached for $currentAdKey")
                    }
                    2 -> {
                        sendTrackingEvent(currentAdKey!!, SGAIAdTrackingEvent.MIDPOINT)
                        Log.d(TAG, "Midpoint reached for $currentAdKey")
                    }
                    3 -> {
                        sendTrackingEvent(currentAdKey!!, SGAIAdTrackingEvent.THIRD_QUARTILE)
                        Log.d(TAG, "Third quartile reached for $currentAdKey")
                    }
                }
                lastAdQuartile = quartile
            }
        }
    }

    /**
     * Start heartbeat monitoring
     */
    fun startTracking() {
        heartbeatHandler.post(heartbeatRunnable)
    }

    /**
     * Stop heartbeat monitoring and end the session. Sends `stopped` with [reason] (default
     * [StopReason.ABORTED]) unless the session has already ended, e.g. the item played to the end.
     */
    fun stopTracking(reason: StopReason = StopReason.ABORTED) {
        sendStoppedOnce(reason)
    }

    /**
     * Free-text variant kept for source compatibility. The text is not sent: EPAS only allows the
     * [StopReason] values, so it is mapped with [StopReason.fromLegacyText] (spec values are kept,
     * anything else becomes `aborted`).
     */
    @Deprecated(
        "Pass a StopReason; free text is not an EPAS stop reason",
        ReplaceWith("stopTracking(StopReason.ABORTED)")
    )
    fun stopTracking(reason: String) {
        stopTracking(StopReason.fromLegacyText(reason))
    }

    /** Sends `stopped` at most once per session and stops the periodic work that belongs to it. */
    private fun sendStoppedOnce(reason: StopReason) {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        stopAdProgressTracking()
        if (!stoppedOnce.tryMark()) return
        eventSender.sendStoppedEvent(
            player.currentPosition,
            normalizedDuration(),
            reason.value,
            qos.droppedFrames(),
            qos.totalFrames(renderedFrameCount())
        )
    }

    /**
     * Clean up resources. Should be called when the player is being released.
     */
    fun release() {
        // Releasing before the session ended counts as the viewer leaving.
        sendStoppedOnce(StopReason.ABORTED)
        processedAdIds.clear()
        sentTrackingEvents.clear()
        if (config.enableSGAITracking) {
            adExtractor?.release()
            adsLoader.release()
        }
    }

    /**
     * Manually send a custom event if needed
     */
    fun sendCustomEvent(
        eventType: String,
        payload: JSONObject? = null
    ) {
        eventSender.sendEvent(
            AnalyticsEventType.valueOf(eventType.uppercase()),
            System.currentTimeMillis(),
            player.currentPosition,
            normalizedDuration(),
            payload
        )
    }

    private fun normalizeEventName(eventName: String): String {
        return eventName.lowercase().replace("_", "")
    }
}