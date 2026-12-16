package com.analytics.sdk

/**
 * Enumeration of all possible video analytics event types
 */
enum class AnalyticsEventType(val value: String) {
    INIT("init"),
    METADATA("metadata"),
    LOADING("loading"),
    LOADED("loaded"),
    HEARTBEAT("heartbeat"),
    PLAYING("playing"),
    PAUSED("paused"),
    BUFFERING("buffering"),
    BUFFERED("buffered"),
    SEEKING("seeking"),
    SEEKED("seeked"),
    BITRATE_CHANGED("bitrate_changed"),
    AUDIO_TRACK_CHANGED("audio_track_changed"),
    TEXT_TRACK_CHANGED("text_track_changed"),
    STOPPED("stopped"),
    ERROR("error")
}