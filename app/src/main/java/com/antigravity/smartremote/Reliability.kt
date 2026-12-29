package com.antigravity.smartremote

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Pure reliability helpers shared by the TV and receiver clients: pending-request bookkeeping
 * with deadlines and generations, strict volume parsing, and validation of binary payloads
 * (receiver screenshot / channel-database backup). No Android APIs, so JVM tests cover them.
 */

/**
 * Registry of requests waiting for a connection. Each entry belongs to one connection
 * [Entry.generation], has a deadline, and can be completed exactly once; completing, expiring
 * or failing a generation removes entries atomically so a late event from a replaced
 * connection can neither run nor fail requests that belong to a newer one.
 */
class PendingRequests<T>(private val maxSize: Int = 32) {

    class Entry<T>(
        val generation: Long,
        val deadlineMs: Long,
        val payload: T,
        val onResult: (Result<Unit>) -> Unit
    ) {
        private val completed = AtomicBoolean(false)

        /** True only for the first completion attempt; later attempts are dropped. */
        fun tryComplete(): Boolean = completed.compareAndSet(false, true)
    }

    private val entries = mutableListOf<Entry<T>>()

    @Synchronized
    fun add(entry: Entry<T>): Boolean {
        if (entries.size >= maxSize) return false
        entries.add(entry)
        return true
    }

    /** Removes and returns every entry of [generation] (to run after a successful connect). */
    @Synchronized
    fun drainGeneration(generation: Long): List<Entry<T>> {
        val out = entries.filter { it.generation == generation }
        entries.removeAll(out)
        return out
    }

    /** Removes and returns every entry of [generation] (to fail after a disconnect). */
    @Synchronized
    fun failGeneration(generation: Long): List<Entry<T>> = drainGeneration(generation)

    /** Removes and returns every entry, whatever its generation (IP change / shutdown). */
    @Synchronized
    fun failAll(): List<Entry<T>> {
        val out = entries.toList()
        entries.clear()
        return out
    }

    /** Removes and returns entries whose deadline has passed at [nowMs]. */
    @Synchronized
    fun expire(nowMs: Long): List<Entry<T>> {
        val out = entries.filter { it.deadlineMs <= nowMs }
        entries.removeAll(out)
        return out
    }

    @Synchronized
    fun size(): Int = entries.size
}

object Reliability {

    const val MAX_BINARY_BYTES = 20_000_000

    /**
     * Parses a UPnP GetVolume reply. Returns the volume only when a plausible value is really
     * present; a missing tag, a SOAP fault or an out-of-range number is null (a failure),
     * never a fabricated zero. A genuine muted TV still parses as 0.
     */
    fun parseVolume(body: String): Int? {
        val m = Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(body) ?: return null
        val v = m.groupValues[1].toIntOrNull() ?: return null
        return if (v in 0..100) v else null
    }

    /** True when [cmf]/[flg] form a valid zlib header (CM=8, header checksum divisible by 31). */
    fun isZlibHeader(cmf: Int, flg: Int): Boolean =
        (cmf and 0x0F) == 8 && (cmf * 256 + flg) % 31 == 0

    /**
     * Inflates the first complete zlib stream found in [raw]. Returns null when there is no
     * zlib stream, when the stream is truncated or corrupt (the inflater never reaches its
     * end, so the Adler-32 check never passes), or when the output exceeds [maxOutBytes].
     */
    fun inflateComplete(raw: ByteArray, maxOutBytes: Int = MAX_BINARY_BYTES): ByteArray? {
        // Skip the 16-byte GCDH frame header when present so metadata bytes cannot masquerade
        // as a zlib header (e.g. a random CM=8 pair whose checksum happens to divide by 31).
        var scanFrom = 0
        for (i in 0..(raw.size - SenatorProtocol.FRAME_HEADER_SIZE)) {
            if (raw[i] == 'G'.code.toByte() && raw[i + 1] == 'C'.code.toByte() &&
                raw[i + 2] == 'D'.code.toByte() && raw[i + 3] == 'H'.code.toByte()
            ) {
                scanFrom = i + SenatorProtocol.FRAME_HEADER_SIZE
                break
            }
        }
        for (start in scanFrom until raw.size - 1) {
            if (!isZlibHeader(raw[start].toInt() and 0xFF, raw[start + 1].toInt() and 0xFF)) continue
            val inflater = Inflater()
            try {
                inflater.setInput(raw, start, raw.size - start)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var failed = false
                while (!inflater.finished()) {
                    val count = try {
                        inflater.inflate(buf)
                    } catch (_: DataFormatException) {
                        failed = true
                        break
                    }
                    if (count == 0) { failed = true; break }
                    out.write(buf, 0, count)
                    if (out.size() > maxOutBytes) return null
                }
                if (!failed) return out.toByteArray()
            } finally {
                inflater.end()
            }
        }
        return null
    }

    /**
     * Extracts a binary payload (screenshot / database backup) from a raw receiver reply.
     *
     * A reply framed with the GCDH header must be complete: fewer bytes than the announced
     * frame length means the transfer was cut short and is rejected. A zlib stream inside
     * must inflate completely. Anything empty is rejected. A non-empty unframed, uncompressed
     * payload is returned as-is; format-specific checks happen in [isPlausibleImage] /
     * [isPlausibleBackup].
     */
    fun extractBinaryPayload(raw: ByteArray): ByteArray? {
        if (raw.isEmpty()) return null
        var payload = raw
        val frameTotal = SenatorProtocol.expectedTotal(raw)
        if (frameTotal > 0) {
            if (raw.size < frameTotal) return null // announced frame never fully arrived
            val headerAt = indexOfGcdh(raw)
            if (headerAt < 0) return null
            payload = raw.copyOfRange(headerAt + SenatorProtocol.FRAME_HEADER_SIZE, frameTotal)
            if (payload.isEmpty()) return null
        }
        val inflated = inflateComplete(payload)
        if (inflated != null) return if (inflated.isEmpty()) null else inflated
        // No complete zlib stream. A payload that starts with a zlib header was meant to be
        // compressed and arrived corrupt/truncated, so it is rejected; other bytes are a
        // plain payload whose shape the caller validates.
        if (payload.size >= 2 &&
            isZlibHeader(payload[0].toInt() and 0xFF, payload[1].toInt() and 0xFF)
        ) return null
        return payload
    }

    private fun indexOfGcdh(raw: ByteArray): Int {
        for (i in 0..raw.size - 4) {
            if (raw[i] == 'G'.code.toByte() && raw[i + 1] == 'C'.code.toByte() &&
                raw[i + 2] == 'D'.code.toByte() && raw[i + 3] == 'H'.code.toByte()
            ) return i
        }
        return -1
    }

    /**
     * Structural check for a receiver screenshot: a recognised image signature whose declared
     * structure reaches the end of the data. BMP's file-size field must match the byte count,
     * PNG must end with IEND, JPEG with the EOI marker, GIF with the trailer byte.
     */
    fun isPlausibleImage(bytes: ByteArray): Boolean {
        if (bytes.size < 32) return false
        fun u8(i: Int) = bytes[i].toInt() and 0xFF
        return when {
            // BMP: "BM" + little-endian file size at offset 2
            u8(0) == 0x42 && u8(1) == 0x4D -> {
                val declared = u8(2) or (u8(3) shl 8) or (u8(4) shl 16) or (u8(5) shl 24)
                declared == bytes.size
            }
            // PNG signature + IEND trailer
            u8(0) == 0x89 && u8(1) == 0x50 && u8(2) == 0x4E && u8(3) == 0x47 ->
                bytes.size >= 45 &&
                    u8(bytes.size - 8) == 0x49 && u8(bytes.size - 7) == 0x45 &&
                    u8(bytes.size - 6) == 0x4E && u8(bytes.size - 5) == 0x44
            // JPEG SOI ... EOI
            u8(0) == 0xFF && u8(1) == 0xD8 ->
                u8(bytes.size - 2) == 0xFF && u8(bytes.size - 1) == 0xD9
            // GIF87a/GIF89a ... 0x3B trailer
            u8(0) == 0x47 && u8(1) == 0x49 && u8(2) == 0x46 ->
                u8(bytes.size - 1) == 0x3B
            else -> false
        }
    }

    /**
     * A channel-database backup has no documented magic in this repo, so the honest check is
     * that real data arrived: non-trivial size and not a leftover GCDH frame or a JSON error
     * reply dressed up as a file.
     */
    fun isPlausibleBackup(bytes: ByteArray): Boolean {
        if (bytes.size < 256) return false
        if (indexOfGcdh(bytes) == 0) return false
        val first = bytes.firstOrNull { it.toInt() > 0x20 } ?: return false
        if (first == '['.code.toByte() || first == '{'.code.toByte()) return false
        return true
    }
}
