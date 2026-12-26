package com.antigravity.smartremote

/**
 * Pure discovery logic: SSDP response classification and the per-device resolution state
 * machine. No Android APIs and no sockets, so JVM tests cover the early-exit rules.
 *
 * The old discovery waited a fixed 2.5s for SSDP, then probed candidates one by one, then
 * re-probed the saved addresses — so even an instant answer took seconds. Here every probe
 * runs in parallel and a device is resolved the moment it is confirmed; discovery ends as
 * soon as both devices are resolved instead of when a timer expires.
 */

enum class DeviceKind { TV, RECEIVER }

/**
 * Which device kinds an SSDP responder is worth probing as. Classification is only a hint
 * to save probes: acceptance still requires a real answer on the device's own port (and,
 * for the TV, a Samsung identity in its REST reply), so an unknown responder is probed as
 * both kinds rather than dropped — the old code silently ignored any receiver whose reply
 * happened not to contain "49152" or "UPnP/1.0".
 */
fun classifySsdpResponse(response: String): Set<DeviceKind> = when {
    response.contains("Samsung", ignoreCase = true) -> setOf(DeviceKind.TV)
    response.contains("49152") || response.contains("UPnP/1.0", ignoreCase = true) ->
        setOf(DeviceKind.RECEIVER)
    else -> setOf(DeviceKind.TV, DeviceKind.RECEIVER)
}

/**
 * Resolution state for one device kind.
 *
 * The saved address is probed in parallel with SSDP candidates from the first moment. If
 * the saved address answers, it wins ("kept") even if another device also answers — the
 * behavior users already rely on. A confirmed candidate is adopted only once the saved
 * address is known dead, so a fast candidate never replaces a saved device that was merely
 * slower to answer. The first confirmed candidate wins; later confirmations are ignored.
 */
class DeviceResolution(private val savedHost: String) {

    private var savedAlive: Boolean? = null
    private var firstCandidate: String? = null

    /** The adopted host once resolved, or null while still searching. */
    var resolvedHost: String? = null
        private set

    val isResolved: Boolean get() = resolvedHost != null

    /** True when resolution kept the saved address instead of adopting a candidate. */
    val keptSaved: Boolean get() = resolvedHost == savedHost

    /**
     * Records the saved-address probe result. Returns the adopted host if this resolves
     * the device (saved alive, or saved dead with a candidate already confirmed).
     */
    @Synchronized
    fun onSavedProbe(alive: Boolean): String? {
        if (isResolved || savedAlive != null) return resolvedHost
        savedAlive = alive
        if (alive) resolvedHost = savedHost
        else firstCandidate?.let { resolvedHost = it }
        return resolvedHost
    }

    /**
     * Records a confirmed candidate. Returns the adopted host if this resolves the device
     * (saved already known dead); otherwise the candidate is held until the saved probe
     * answers. Only the first confirmed candidate is kept.
     */
    @Synchronized
    fun onCandidateConfirmed(host: String): String? {
        if (isResolved) return resolvedHost
        if (host == savedHost) return onSavedProbe(true)
        if (firstCandidate == null) firstCandidate = host
        if (savedAlive == false) resolvedHost = firstCandidate
        return resolvedHost
    }
}

/** Both devices' resolutions plus the overall discovery deadline. */
class DiscoverySession(savedTvHost: String, savedReceiverHost: String) {

    private val resolutions = mapOf(
        DeviceKind.TV to DeviceResolution(savedTvHost),
        DeviceKind.RECEIVER to DeviceResolution(savedReceiverHost)
    )

    fun resolution(kind: DeviceKind): DeviceResolution = resolutions.getValue(kind)

    /** True once both devices are resolved: discovery stops immediately, no fixed wait. */
    val isComplete: Boolean get() = resolutions.values.all { it.isResolved }

    fun unresolvedKinds(): List<DeviceKind> =
        resolutions.filterValues { !it.isResolved }.keys.toList()
}
