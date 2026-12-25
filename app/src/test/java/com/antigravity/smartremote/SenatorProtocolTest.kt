package com.antigravity.smartremote

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for the pure protocol pieces: the Start/GCDH framing and the EPG time stamp
 * conversion. No socket, no device and no Android framework involved.
 */
class SenatorProtocolTest {

    // --- PHONE -> STB framing -------------------------------------------------

    @Test
    fun `formatPacket prefixes a zero padded byte count`() {
        val pkt = SenatorProtocol.formatPacket("abc")
        assertEquals("Start0000003End", String(pkt, 0, 15, Charsets.UTF_8))
        assertEquals(15 + 3, pkt.size)
        assertEquals("abc", String(pkt, 15, 3, Charsets.UTF_8))
    }

    @Test
    fun `formatPacket handles an empty and a four digit payload`() {
        val empty = SenatorProtocol.formatPacket("")
        assertEquals("Start0000000End", String(empty, 0, 15, Charsets.UTF_8))
        assertEquals(15, empty.size)

        val longer = SenatorProtocol.formatPacket("x".repeat(1234))
        assertEquals("Start0001234End", String(longer, 0, 15, Charsets.UTF_8))
        assertEquals(15 + 1234, longer.size)
    }

    @Test
    fun `formatPacket counts UTF-8 bytes rather than characters`() {
        // "é" is one character but two bytes, so the header must announce 2.
        val pkt = SenatorProtocol.formatPacket("é")
        assertEquals("Start0000002End", String(pkt, 0, 15, Charsets.UTF_8))
        assertEquals(15 + 2, pkt.size)
    }

    // --- STB -> PHONE framing -------------------------------------------------

    private fun headerOf(payloadSize: Int): ByteArray = byteArrayOf(
        'G'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte(), 'H'.code.toByte(),
        (payloadSize and 0xFF).toByte(),
        ((payloadSize shr 8) and 0xFF).toByte(),
        ((payloadSize shr 16) and 0xFF).toByte(),
        ((payloadSize shr 24) and 0xFF).toByte()
    ) + ByteArray(8)

    private fun frame(payloadSize: Int, leadingJunk: Int = 0): ByteArray =
        ByteArray(leadingJunk) + headerOf(payloadSize) + ByteArray(payloadSize)

    @Test
    fun `expectedTotal is the header plus the metadata plus the payload`() {
        // 16 bytes of GCDH header (signature, length, metadata) plus the announced payload.
        assertEquals(16 + 100, SenatorProtocol.expectedTotal(frame(100)))
    }

    @Test
    fun `expectedTotal accepts an empty payload`() {
        assertEquals(16, SenatorProtocol.expectedTotal(frame(0)))
    }

    @Test
    fun `expectedTotal waits for a header split across two reads`() {
        val full = frame(100)
        // First read: "GCDH" plus half of the little endian length.
        assertEquals(-1, SenatorProtocol.expectedTotal(full.copyOfRange(0, 8)))
        // Second read: the rest of the header has arrived.
        assertEquals(16 + 100, SenatorProtocol.expectedTotal(full.copyOfRange(0, 16)))
    }

    @Test
    fun `expectedTotal rejects a buffer shorter than a header`() {
        assertEquals(-1, SenatorProtocol.expectedTotal(ByteArray(0)))
        assertEquals(-1, SenatorProtocol.expectedTotal("GCD".toByteArray()))
        assertEquals(-1, SenatorProtocol.expectedTotal("GCDH".toByteArray()))
        assertEquals(-1, SenatorProtocol.expectedTotal(ByteArray(15)))
    }

    @Test
    fun `expectedTotal finds the header after leading junk`() {
        assertEquals(7 + 16 + 10, SenatorProtocol.expectedTotal(frame(10, leadingJunk = 7)))
    }

    @Test
    fun `expectedTotal reports the first frame when two are buffered`() {
        assertEquals(16 + 10, SenatorProtocol.expectedTotal(frame(10) + frame(20)))
    }

    @Test
    fun `expectedTotal rejects an implausible length`() {
        val header = headerOf(0)
        // 0x7FFFFFFF little endian, far past the 20 MB sanity limit.
        header[4] = 0xFF.toByte()
        header[5] = 0xFF.toByte()
        header[6] = 0xFF.toByte()
        header[7] = 0x7F
        assertEquals(-1, SenatorProtocol.expectedTotal(header))
    }

    @Test
    fun `expectedTotal keeps a length at the sanity limit`() {
        assertEquals(16 + 20_000_000, SenatorProtocol.expectedTotal(headerOf(20_000_000)))
    }

    // --- EPG time stamps ------------------------------------------------------

    @Test
    fun `parseEpgTime splits a four digit stamp`() {
        assertEquals("09:30", SenatorProtocol.parseEpgTime("0930"))
        assertEquals("00:00", SenatorProtocol.parseEpgTime("0000"))
        assertEquals("23:59", SenatorProtocol.parseEpgTime("2359"))
    }

    @Test
    fun `parseEpgTime leaves an already formatted stamp alone`() {
        assertEquals("09:30", SenatorProtocol.parseEpgTime("09:30"))
    }

    @Test
    fun `parseEpgTime passes malformed stamps through unchanged`() {
        assertEquals("", SenatorProtocol.parseEpgTime(""))
        assertEquals("930", SenatorProtocol.parseEpgTime("930"))
        assertEquals("09300", SenatorProtocol.parseEpgTime("09300"))
        assertEquals("--:--", SenatorProtocol.parseEpgTime("--:--"))
    }

    @Test
    fun `parseEpgTime does not validate the clock value`() {
        // Current behaviour: four digits are always split, even when out of range.
        assertEquals("23:60", SenatorProtocol.parseEpgTime("2360"))
        assertEquals("99:99", SenatorProtocol.parseEpgTime("9999"))
    }
}
