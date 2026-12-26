package com.antigravity.smartremote

import java.net.URI
import java.security.MessageDigest

/**
 * Pure security policy helpers: certificate pinning decisions, stream URL validation and
 * the LAN-only cleartext rule. Kept free of Android APIs so every rule is JVM-testable.
 */
object SecurityPolicy {

    enum class CertDecision { ACCEPT_FIRST_USE, ACCEPT_MATCH, REJECT_MISMATCH }

    /** SHA-256 fingerprint of a certificate's DER encoding, lowercase hex. */
    fun fingerprint(encoded: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(encoded)
            .joinToString("") { "%02x".format(it) }

    fun normalizeFingerprint(value: String): String =
        value.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }

    /**
     * TOFU decision. No stored pin means first pairing: accept and pin once the TV confirms
     * the channel. A stored pin must match exactly; anything else is rejected so the user
     * can re-pair explicitly instead of silently trusting a different certificate.
     */
    fun certDecision(storedPin: String?, presentedFingerprint: String): CertDecision {
        val stored = normalizeFingerprint(storedPin ?: "")
        if (stored.isEmpty()) return CertDecision.ACCEPT_FIRST_USE
        return if (stored == normalizeFingerprint(presentedFingerprint)) {
            CertDecision.ACCEPT_MATCH
        } else {
            CertDecision.REJECT_MISMATCH
        }
    }

    private val streamSchemes = setOf("http", "https", "rtsp")

    /**
     * A stream URL comes from the receiver, i.e. from the network, so it is untrusted input
     * to an external Intent. Only media schemes with a real host are allowed; file, content,
     * javascript and friends are refused.
     */
    fun isAllowedStreamUrl(url: String): Boolean {
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme !in streamSchemes) return false
        val host = uri.host ?: return false
        return host.isNotBlank()
    }

    /**
     * Cleartext HTTP is only ever needed to talk to the TV/receiver on the home LAN
     * (REST 8001, DIAL 8080, UPnP 9197). Android's network security config cannot express
     * private IP ranges, so this rule is enforced in code on every HTTP path instead.
     */
    fun isPrivateLanHost(host: String): Boolean {
        val h = host.trim().lowercase().removeSurrounding("[", "]")
        if (h == "localhost" || h.endsWith(".local")) return true
        val v4 = h.split(".")
        if (v4.size == 4 && v4.all { part -> part.isNotEmpty() && part.all(Char::isDigit) }) {
            val octets = v4.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val (a, b) = octets
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                a == 127
        }
        if (h.contains(':')) {
            return h == "::1" || h.startsWith("fe8") || h.startsWith("fe9") ||
                h.startsWith("fea") || h.startsWith("feb") ||
                h.startsWith("fc") || h.startsWith("fd")
        }
        return false
    }

    fun isCleartextAllowed(scheme: String, host: String): Boolean =
        scheme.lowercase() != "http" || isPrivateLanHost(host)
}
