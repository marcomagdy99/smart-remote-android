package com.antigravity.smartremote

/**
 * The pure parts of the GCDH wire protocol: request framing, the length parse for a reply frame
 * and the EPG time stamps. Kept free of sockets and Android APIs so they can be unit-tested on
 * the JVM.
 */
object SenatorProtocol {

    /** STB -> PHONE frames start with "GCDH", a uint32 LE payload length and 8 metadata bytes. */
    const val FRAME_HEADER_SIZE = 16

    private const val MAX_PAYLOAD = 20_000_000

    /** PHONE -> STB frame: "Start%07dEnd" with the payload's byte count, then the payload. */
    fun formatPacket(payload: String): ByteArray {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val header = "Start%07dEnd".format(bytes.size).toByteArray(Charsets.UTF_8)
        return header + bytes
    }

    /**
     * Total size of the frame announced by the first "GCDH" header in [buf], or -1 when the
     * buffer holds no complete header yet or the announced length is not plausible.
     */
    fun expectedTotal(buf: ByteArray): Int {
        if (buf.size < FRAME_HEADER_SIZE) return -1
        for (i in 0..(buf.size - FRAME_HEADER_SIZE)) {
            if (buf[i] == 'G'.code.toByte() && buf[i + 1] == 'C'.code.toByte() &&
                buf[i + 2] == 'D'.code.toByte() && buf[i + 3] == 'H'.code.toByte()
            ) {
                val len = (buf[i + 4].toInt() and 0xFF) or
                    ((buf[i + 5].toInt() and 0xFF) shl 8) or
                    ((buf[i + 6].toInt() and 0xFF) shl 16) or
                    ((buf[i + 7].toInt() and 0xFF) shl 24)
                return if (len in 0..MAX_PAYLOAD) i + FRAME_HEADER_SIZE + len else -1
            }
        }
        return -1
    }

    /** EPG timestamps arrive as "HHmm"; anything else is passed through untouched. */
    fun parseEpgTime(raw: String): String =
        if (raw.length == 4) "${raw.substring(0, 2)}:${raw.substring(2)}" else raw
}
