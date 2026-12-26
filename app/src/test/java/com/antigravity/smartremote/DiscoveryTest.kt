package com.antigravity.smartremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for fast discovery: SSDP classification and the resolution state machine that
 * lets discovery end the moment both devices are confirmed. No network, no Android.
 */
class DiscoveryTest {

    // --- Classification ------------------------------------------------------

    @Test
    fun `samsung reply is probed as TV only`() {
        val reply = "HTTP/1.1 200 OK\r\nSERVER: Samsung UPnP/1.0\r\nST: urn:samsung.com:device:RemoteControlReceiver:1"
        assertEquals(setOf(DeviceKind.TV), classifySsdpResponse(reply))
    }

    @Test
    fun `receiver hints are probed as receiver only`() {
        assertEquals(
            setOf(DeviceKind.RECEIVER),
            classifySsdpResponse("HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.3:49152/desc.xml")
        )
        assertEquals(
            setOf(DeviceKind.RECEIVER),
            classifySsdpResponse("HTTP/1.1 200 OK\r\nSERVER: Linux UPnP/1.0")
        )
    }

    @Test
    fun `unknown reply is probed as both instead of dropped`() {
        // The old classifier silently ignored a receiver whose reply had neither hint.
        assertEquals(
            setOf(DeviceKind.TV, DeviceKind.RECEIVER),
            classifySsdpResponse("HTTP/1.1 200 OK\r\nSERVER: SomeBox/2.0")
        )
    }

    // --- Resolution: saved address wins while alive --------------------------

    @Test
    fun `saved address alive resolves immediately and is kept`() {
        val res = DeviceResolution("192.168.1.2")
        assertEquals("192.168.1.2", res.onSavedProbe(true))
        assertTrue(res.isResolved)
        assertTrue(res.keptSaved)
    }

    @Test
    fun `fast candidate never replaces a saved device that answers later`() {
        val res = DeviceResolution("192.168.1.2")
        // Candidate confirms first but must be held until the saved probe answers.
        assertNull(res.onCandidateConfirmed("192.168.1.9"))
        assertFalse(res.isResolved)
        assertEquals("192.168.1.2", res.onSavedProbe(true))
        assertTrue(res.keptSaved)
    }

    @Test
    fun `held candidate is adopted once the saved address is dead`() {
        val res = DeviceResolution("192.168.1.2")
        assertNull(res.onCandidateConfirmed("192.168.1.9"))
        assertEquals("192.168.1.9", res.onSavedProbe(false))
        assertFalse(res.keptSaved)
    }

    @Test
    fun `candidate after saved death resolves at once and first one wins`() {
        val res = DeviceResolution("192.168.1.2")
        assertNull(res.onSavedProbe(false))
        assertEquals("192.168.1.9", res.onCandidateConfirmed("192.168.1.9"))
        // A later confirmation cannot steal the resolution.
        assertEquals("192.168.1.9", res.onCandidateConfirmed("192.168.1.10"))
    }

    @Test
    fun `candidate equal to saved address counts as saved alive`() {
        val res = DeviceResolution("192.168.1.3")
        assertEquals("192.168.1.3", res.onCandidateConfirmed("192.168.1.3"))
        assertTrue(res.keptSaved)
    }

    @Test
    fun `unresolved while saved dead and no candidate confirmed`() {
        val res = DeviceResolution("192.168.1.2")
        assertNull(res.onSavedProbe(false))
        assertFalse(res.isResolved)
        assertNull(res.resolvedHost)
    }

    // --- Session: early exit ---------------------------------------------------

    @Test
    fun `session completes the moment both devices resolve`() {
        val session = DiscoverySession("192.168.1.2", "192.168.1.3")
        assertFalse(session.isComplete)
        session.resolution(DeviceKind.TV).onSavedProbe(true)
        assertFalse(session.isComplete)
        assertEquals(listOf(DeviceKind.RECEIVER), session.unresolvedKinds())
        session.resolution(DeviceKind.RECEIVER).onSavedProbe(true)
        assertTrue(session.isComplete)
        assertTrue(session.unresolvedKinds().isEmpty())
    }

    @Test
    fun `one dead device does not block the other from resolving`() {
        val session = DiscoverySession("192.168.1.2", "192.168.1.3")
        session.resolution(DeviceKind.TV).onSavedProbe(false)
        session.resolution(DeviceKind.RECEIVER).onSavedProbe(true)
        assertFalse(session.isComplete)
        assertEquals(listOf(DeviceKind.TV), session.unresolvedKinds())
        session.resolution(DeviceKind.TV).onCandidateConfirmed("192.168.1.20")
        assertTrue(session.isComplete)
    }
}
