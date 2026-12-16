package com.analytics.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [EpasVersion], the init-response QoS gate. Mirrors the web/Swift SDKs' semantic
 * compare of `epasVersion` against 0.8.0.
 */
class EpasVersionTest {

    @Test
    fun `0_8_0 and newer open the QoS gate`() {
        assertEquals(true, EpasVersion.supportsQoS("""{"epasVersion":"0.8.0"}"""))
        assertEquals(true, EpasVersion.supportsQoS("""{"epasVersion":"0.8.1"}"""))
        assertEquals(true, EpasVersion.supportsQoS("""{"epasVersion":"0.9.0"}"""))
        assertEquals(true, EpasVersion.supportsQoS("""{"epasVersion":"1.0.0"}"""))
        // Extra fields in the response are ignored.
        assertEquals(true, EpasVersion.supportsQoS("""{"message":"ok","epasVersion":"0.8.0"}"""))
    }

    @Test
    fun `older versions keep the QoS gate closed`() {
        assertEquals(false, EpasVersion.supportsQoS("""{"epasVersion":"0.7.0"}"""))
        assertEquals(false, EpasVersion.supportsQoS("""{"epasVersion":"0.7.9"}"""))
        assertEquals(false, EpasVersion.supportsQoS("""{"epasVersion":"0.0.1"}"""))
    }

    @Test
    fun `missing, non-JSON or malformed versions keep the gate closed`() {
        assertEquals(false, EpasVersion.supportsQoS(null))
        assertEquals(false, EpasVersion.supportsQoS(""))
        assertEquals(false, EpasVersion.supportsQoS("not json at all"))
        assertEquals(false, EpasVersion.supportsQoS("""{"other":"0.8.0"}"""))
        assertEquals(false, EpasVersion.supportsQoS("""{"epasVersion":"abc"}"""))
    }

    @Test
    fun `pre-release and build suffixes are ignored when comparing`() {
        assertEquals(true, EpasVersion.supportsQoS("""{"epasVersion":"0.8.0-rc.1"}"""))
        assertEquals(true, EpasVersion.supportsQoS("""{"epasVersion":"0.8.0+build.5"}"""))
    }

    @Test
    fun `0_9_0 and newer open the tracks gate`() {
        assertEquals(true, EpasVersion.supportsTracks("""{"epasVersion":"0.9.0"}"""))
        assertEquals(true, EpasVersion.supportsTracks("""{"epasVersion":"0.9.1"}"""))
        assertEquals(true, EpasVersion.supportsTracks("""{"epasVersion":"1.0.0"}"""))
        assertEquals(true, EpasVersion.supportsTracks("""{"epasVersion":"0.9.0-rc.1"}"""))
    }

    @Test
    fun `older versions keep the tracks gate closed`() {
        // 0.8.x opened the QoS gate but is still below the 0.9.0 tracks gate.
        assertEquals(false, EpasVersion.supportsTracks("""{"epasVersion":"0.8.0"}"""))
        assertEquals(false, EpasVersion.supportsTracks("""{"epasVersion":"0.8.2"}"""))
        assertEquals(false, EpasVersion.supportsTracks("""{"epasVersion":"0.7.0"}"""))
    }

    @Test
    fun `missing, non-JSON or malformed versions keep the tracks gate closed`() {
        assertEquals(false, EpasVersion.supportsTracks(null))
        assertEquals(false, EpasVersion.supportsTracks(""))
        assertEquals(false, EpasVersion.supportsTracks("not json at all"))
        assertEquals(false, EpasVersion.supportsTracks("""{"other":"0.9.0"}"""))
        assertEquals(false, EpasVersion.supportsTracks("""{"epasVersion":"abc"}"""))
    }
}
