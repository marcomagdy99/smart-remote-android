package com.antigravity.smartremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the security batch policy rules. No network, no Android. */
class SecurityTest {

    // --- Certificate pinning (TOFU) -------------------------------------------

    @Test
    fun `first pairing accepts and pins`() {
        assertEquals(
            SecurityPolicy.CertDecision.ACCEPT_FIRST_USE,
            SecurityPolicy.certDecision(null, "ab12")
        )
        assertEquals(
            SecurityPolicy.CertDecision.ACCEPT_FIRST_USE,
            SecurityPolicy.certDecision("", "ab12")
        )
    }

    @Test
    fun `matching certificate is accepted regardless of formatting`() {
        assertEquals(
            SecurityPolicy.CertDecision.ACCEPT_MATCH,
            SecurityPolicy.certDecision("AB:12:CD", "ab12cd")
        )
    }

    @Test
    fun `different certificate is rejected`() {
        assertEquals(
            SecurityPolicy.CertDecision.REJECT_MISMATCH,
            SecurityPolicy.certDecision("ab12cd", "998877")
        )
    }

    @Test
    fun `fingerprint is stable sha256 hex`() {
        val fp = SecurityPolicy.fingerprint("cert".toByteArray())
        assertEquals(64, fp.length)
        assertEquals(fp, SecurityPolicy.fingerprint("cert".toByteArray()))
        assertTrue(fp.all { it in '0'..'9' || it in 'a'..'f' })
    }

    // --- Stream URL validation --------------------------------------------------

    @Test
    fun `media stream urls are allowed`() {
        assertTrue(SecurityPolicy.isAllowedStreamUrl("http://192.168.1.3:8080/live.ts"))
        assertTrue(SecurityPolicy.isAllowedStreamUrl("https://example.com/live.m3u8"))
        assertTrue(SecurityPolicy.isAllowedStreamUrl("rtsp://192.168.1.3:554/stream"))
    }

    @Test
    fun `dangerous stream urls are refused`() {
        assertFalse(SecurityPolicy.isAllowedStreamUrl("file:///etc/passwd"))
        assertFalse(SecurityPolicy.isAllowedStreamUrl("content://com.example/data"))
        assertFalse(SecurityPolicy.isAllowedStreamUrl("javascript:alert(1)"))
        assertFalse(SecurityPolicy.isAllowedStreamUrl("intent://scan#Intent;scheme=zxing;end"))
        assertFalse(SecurityPolicy.isAllowedStreamUrl("http:///no-host"))
        assertFalse(SecurityPolicy.isAllowedStreamUrl("not a url"))
        assertFalse(SecurityPolicy.isAllowedStreamUrl(""))
    }

    // --- LAN-only cleartext -------------------------------------------------------

    @Test
    fun `private lan hosts are recognised`() {
        assertTrue(SecurityPolicy.isPrivateLanHost("192.168.1.2"))
        assertTrue(SecurityPolicy.isPrivateLanHost("10.0.0.5"))
        assertTrue(SecurityPolicy.isPrivateLanHost("172.16.0.9"))
        assertTrue(SecurityPolicy.isPrivateLanHost("172.31.255.1"))
        assertTrue(SecurityPolicy.isPrivateLanHost("169.254.1.1"))
        assertTrue(SecurityPolicy.isPrivateLanHost("127.0.0.1"))
        assertTrue(SecurityPolicy.isPrivateLanHost("tv.local"))
        assertTrue(SecurityPolicy.isPrivateLanHost("fe80::1"))
        assertTrue(SecurityPolicy.isPrivateLanHost("fd00::2"))
    }

    @Test
    fun `public hosts are not lan`() {
        assertFalse(SecurityPolicy.isPrivateLanHost("8.8.8.8"))
        assertFalse(SecurityPolicy.isPrivateLanHost("172.32.0.1"))
        assertFalse(SecurityPolicy.isPrivateLanHost("192.169.1.1"))
        assertFalse(SecurityPolicy.isPrivateLanHost("example.com"))
        assertFalse(SecurityPolicy.isPrivateLanHost("999.168.1.1"))
        assertFalse(SecurityPolicy.isPrivateLanHost(""))
    }

    @Test
    fun `cleartext only to lan, https anywhere`() {
        assertTrue(SecurityPolicy.isCleartextAllowed("http", "192.168.1.2"))
        assertFalse(SecurityPolicy.isCleartextAllowed("http", "example.com"))
        assertTrue(SecurityPolicy.isCleartextAllowed("https", "example.com"))
    }
}
