package com.antigravity.smartremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/**
 * JVM tests for the reliability fixes: pending-request deadlines/generations, strict volume
 * parsing, and binary payload validation. No socket, no device, no Android framework.
 */
class ReliabilityTest {

    // --- PendingRequests -----------------------------------------------------

    private fun entry(
        gen: Long,
        deadline: Long,
        results: MutableList<Result<Unit>>
    ) = PendingRequests.Entry<String>(gen, deadline, "key") { results.add(it) }

    @Test
    fun `expiry removes only overdue entries`() {
        val pending = PendingRequests<String>()
        val results = mutableListOf<Result<Unit>>()
        pending.add(entry(1, deadline = 1_000, results))
        pending.add(entry(1, deadline = 5_000, results))
        val expired = pending.expire(nowMs = 2_000)
        assertEquals(1, expired.size)
        assertEquals(1, pending.size())
    }

    @Test
    fun `failing one generation leaves newer requests untouched`() {
        val pending = PendingRequests<String>()
        val results = mutableListOf<Result<Unit>>()
        pending.add(entry(1, deadline = 9_999, results))
        pending.add(entry(2, deadline = 9_999, results))
        val failed = pending.failGeneration(1)
        assertEquals(1, failed.size)
        assertEquals(1, pending.size())
        assertEquals(2L, pending.drainGeneration(2).single().generation)
    }

    @Test
    fun `an entry completes exactly once`() {
        val pending = PendingRequests<String>()
        val results = mutableListOf<Result<Unit>>()
        val e = entry(1, deadline = 9_999, results)
        pending.add(e)
        assertTrue(e.tryComplete())
        assertFalse(e.tryComplete())
    }

    @Test
    fun `the queue is bounded`() {
        val pending = PendingRequests<String>(maxSize = 2)
        val results = mutableListOf<Result<Unit>>()
        assertTrue(pending.add(entry(1, 9_999, results)))
        assertTrue(pending.add(entry(1, 9_999, results)))
        assertFalse(pending.add(entry(1, 9_999, results)))
    }

    // --- Volume parsing --------------------------------------------------------

    @Test
    fun `a real volume parses, including a genuine zero`() {
        assertEquals(22, Reliability.parseVolume("<CurrentVolume>22</CurrentVolume>"))
        assertEquals(0, Reliability.parseVolume("<CurrentVolume>0</CurrentVolume>"))
        assertEquals(100, Reliability.parseVolume("<CurrentVolume>100</CurrentVolume>"))
    }

    @Test
    fun `a missing or implausible volume is a failure, not zero`() {
        assertNull(Reliability.parseVolume(""))
        assertNull(Reliability.parseVolume("<s:Fault>error</s:Fault>"))
        assertNull(Reliability.parseVolume("<CurrentVolume>101</CurrentVolume>"))
        assertNull(Reliability.parseVolume("<CurrentVolume>-1</CurrentVolume>"))
    }

    // --- zlib / binary payloads --------------------------------------------------

    private fun zlib(data: ByteArray, level: Int = Deflater.DEFAULT_COMPRESSION): ByteArray {
        val deflater = Deflater(level)
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun gcdhFrame(payload: ByteArray): ByteArray {
        val header = ByteArray(SenatorProtocol.FRAME_HEADER_SIZE)
        header[0] = 'G'.code.toByte(); header[1] = 'C'.code.toByte()
        header[2] = 'D'.code.toByte(); header[3] = 'H'.code.toByte()
        header[4] = (payload.size and 0xFF).toByte()
        header[5] = ((payload.size shr 8) and 0xFF).toByte()
        header[6] = ((payload.size shr 16) and 0xFF).toByte()
        header[7] = ((payload.size shr 24) and 0xFF).toByte()
        return header + payload
    }

    @Test
    fun `a complete zlib stream inflates at any compression level`() {
        val data = "channel-data".repeat(50).toByteArray()
        for (level in listOf(Deflater.BEST_SPEED, Deflater.DEFAULT_COMPRESSION, Deflater.BEST_COMPRESSION)) {
            val inflated = Reliability.inflateComplete(zlib(data, level))
            assertTrue(inflated != null && inflated.contentEquals(data))
        }
    }

    @Test
    fun `a truncated zlib stream is rejected`() {
        val compressed = zlib("x".repeat(5_000).toByteArray())
        assertNull(Reliability.inflateComplete(compressed.copyOf(compressed.size / 2)))
        assertNull(Reliability.extractBinaryPayload(compressed.copyOf(compressed.size - 3)))
    }

    @Test
    fun `empty and junk payloads are rejected`() {
        assertNull(Reliability.extractBinaryPayload(ByteArray(0)))
        assertNull(Reliability.extractBinaryPayload(gcdhFrame(ByteArray(0))))
    }

    @Test
    fun `an incomplete GCDH frame is rejected and a complete one unwraps`() {
        val payload = zlib("backup-bytes".repeat(100).toByteArray())
        val frame = gcdhFrame(payload)
        assertNull(Reliability.extractBinaryPayload(frame.copyOf(frame.size - 5)))
        val extracted = Reliability.extractBinaryPayload(frame)
        assertTrue(extracted != null && extracted.contentEquals("backup-bytes".repeat(100).toByteArray()))
    }

    @Test
    fun `an uncompressed payload passes through`() {
        val raw = ByteArray(512) { (it % 251).toByte() }
        val extracted = Reliability.extractBinaryPayload(raw)
        assertTrue(extracted != null && extracted.contentEquals(raw))
    }

    // --- Screenshot / backup shape ------------------------------------------------

    private fun bmp(size: Int): ByteArray {
        val b = ByteArray(size)
        b[0] = 'B'.code.toByte(); b[1] = 'M'.code.toByte()
        b[2] = (size and 0xFF).toByte()
        b[3] = ((size shr 8) and 0xFF).toByte()
        b[4] = ((size shr 16) and 0xFF).toByte()
        b[5] = ((size shr 24) and 0xFF).toByte()
        return b
    }

    @Test
    fun `screenshot validation checks structure, not just presence`() {
        assertTrue(Reliability.isPlausibleImage(bmp(1_024)))
        assertFalse(Reliability.isPlausibleImage(bmp(1_024).copyOf(512))) // truncated BMP
        assertFalse(Reliability.isPlausibleImage(ByteArray(0)))
        assertFalse(Reliability.isPlausibleImage("not an image at all, honestly".toByteArray()))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(64) +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        assertTrue(Reliability.isPlausibleImage(jpeg))
        assertFalse(Reliability.isPlausibleImage(jpeg.copyOf(jpeg.size - 2)))
    }

    @Test
    fun `backup validation rejects empty, tiny and disguised replies`() {
        assertFalse(Reliability.isPlausibleBackup(ByteArray(0)))
        assertFalse(Reliability.isPlausibleBackup(ByteArray(64) { 1 }))
        assertFalse(Reliability.isPlausibleBackup(gcdhFrame(ByteArray(512) { 1 })))
        assertFalse(Reliability.isPlausibleBackup("[{\"success\":\"0\"}]".repeat(40).toByteArray()))
        assertTrue(Reliability.isPlausibleBackup(ByteArray(4_096) { (it % 253).toByte() }))
    }
}
