package com.antigravity.smartremote

import android.content.Context
import android.util.Base64
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * An action to run once the channel is connected. It must report its real outcome through
 * the supplied completion: success only when the socket accepted the message for sending.
 */
private typealias WsAction = (WebSocket, (Result<Unit>) -> Unit) -> Unit

class SamsungClient(
    private val context: Context,
    // Lets call-mute restore the exact TV it ducked even if the saved address changed
    // during the call. Null means the user's configured address.
    private val ipOverride: String? = null
) {
    private val prefs = context.getSharedPreferences("remote_prefs", Context.MODE_PRIVATE)
    private val secretStore = SecretStore(context)

    var ip: String
        get() = ipOverride ?: prefs.getString("tv_ip", "192.168.1.2") ?: "192.168.1.2"
        set(value) {
            if (ipOverride != null) return
            val changed = value != ip
            prefs.edit().putString("tv_ip", value).apply()
            // Pending keys were aimed at the old TV; fail them instead of replaying them
            // on the new one, and forget the old MAC so Wake-on-LAN cannot target it.
            closeWs(Exception("TV address changed"))
            if (changed) {
                mac = ""
                fetchMacIfMissing(force = true)
            }
        }

    var mac: String
        get() = secretStore.get("tv_mac")
        private set(value) { secretStore.put("tv_mac", value) }

    fun fetchMacIfMissing(force: Boolean = false) {
        val targetIp = ip
        Thread {
            if (!force && mac.isNotEmpty()) return@Thread
            try {
                val req = Request.Builder().url("http://$targetIp:8001/api/v2/").get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val dev = JSONObject(resp.body?.string() ?: "").optJSONObject("device") ?: return@Thread
                    val m = dev.optString("wifiMac", "").trim()
                    // A slow fetch for a previous address must not overwrite the current one.
                    if (ip == targetIp && m.matches(Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$"))) mac = m
                }
            } catch (_: Exception) {}
        }.start()
    }

    /** Proactively open the paired TV WebSocket on launch so the first button tap is instant. */
    fun prewarm() {
        Thread {
            if (token.isEmpty()) return@Thread
            withWebSocket({ _, done -> done(Result.success(Unit)) }, {})
        }.start()
    }

    private var token: String
        get() = secretStore.get("tv_token")
        set(value) { secretStore.put("tv_token", value) }

    // TOFU certificate pin, per TV address. The fingerprint itself is not a secret.
    private fun storedPin(targetIp: String): String? =
        prefs.getString("tv_cert_pin_$targetIp", null)

    /** Explicit re-pairing: forget the pinned certificate and the pairing token. */
    fun resetPairing() {
        prefs.edit().remove("tv_cert_pin_$ip").apply()
        token = ""
        closeWs(Exception("TV pairing reset"))
    }

    @Volatile private var connectingIp: String? = null
    @Volatile private var candidateFingerprint: String? = null

    private val client: OkHttpClient by lazy {
        // Samsung TVs present a self-signed certificate, so chain validation cannot work.
        // Instead the first successfully paired certificate is pinned (TOFU) and later
        // connections must present the same one; a different certificate is rejected with
        // a clear message and the user re-pairs explicitly from Settings.
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull()
                    ?: throw CertificateException("TV presented no certificate")
                val fingerprint = SecurityPolicy.fingerprint(leaf.encoded)
                val target = connectingIp ?: ip
                when (SecurityPolicy.certDecision(storedPin(target), fingerprint)) {
                    SecurityPolicy.CertDecision.REJECT_MISMATCH -> throw CertificateException(
                        "TV certificate changed. If you reset or replaced the TV, " +
                            "use Reset TV Pairing in Settings, then pair again."
                    )
                    else -> candidateFingerprint = fingerprint
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val ssl = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url
                if (!SecurityPolicy.isCleartextAllowed(url.scheme, url.host)) {
                    throw java.io.IOException(
                        "Cleartext HTTP is only allowed to LAN devices, not ${url.host}"
                    )
                }
                chain.proceed(chain.request())
            }
            .sslSocketFactory(ssl.socketFactory, trustAll[0] as X509TrustManager)
            .hostnameVerifier { hostname, _ -> hostname == (connectingIp ?: ip) }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    // Plain HTTP calls get real read/call timeouts. The WebSocket client above keeps
    // readTimeout 0 because it holds a long-lived socket; sharing it with HTTP meant a TV
    // that accepted a connection and never answered hung the callback forever.
    private val httpClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val dialClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private val wsLock = Any()
    private var sharedWs: WebSocket? = null
    private var wsConnected = false
    private var wsIp: String? = null
    private var wsGeneration = 0L
    private val pending = PendingRequests<WsAction>(maxSize = 32)
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "samsung-ws-timeouts").apply { isDaemon = true }
    }

    companion object {
        /** A key pressed longer ago than this must fail, not fire late on the TV. */
        const val PENDING_TIMEOUT_MS = 8_000L
        /** A connection attempt that never reaches ms.channel.connect is abandoned. */
        const val CONNECT_TIMEOUT_MS = 20_000L
    }

    private fun complete(entry: PendingRequests.Entry<WsAction>, result: Result<Unit>) {
        if (!entry.tryComplete()) return
        try {
            entry.onResult(result)
        } catch (_: Exception) {
            // A throwing callback must not stop the remaining entries from completing.
        }
    }

    private fun failEntries(entries: List<PendingRequests.Entry<WsAction>>, cause: Throwable) {
        for (entry in entries) complete(entry, Result.failure(cause))
    }

    /** Closes the current socket (if any) and fails every pending request. */
    private fun closeWs(cause: Throwable) {
        val toFail: List<PendingRequests.Entry<WsAction>>
        synchronized(wsLock) {
            try { sharedWs?.close(1000, "reset") } catch (_: Exception) {}
            sharedWs = null
            wsConnected = false
            wsIp = null
            wsGeneration++
            toFail = pending.failAll()
        }
        failEntries(toFail, cause)
    }

    /**
     * Invalidates [webSocket] if it is still the current one, failing its generation's
     * pending requests with [cause]. Events from an already-replaced socket are ignored,
     * so a late failure cannot kill a healthy newer connection.
     */
    private fun invalidateWs(webSocket: WebSocket, cause: Throwable) {
        val toFail: List<PendingRequests.Entry<WsAction>>
        synchronized(wsLock) {
            if (sharedWs !== webSocket) return
            try { webSocket.close(1000, "reset") } catch (_: Exception) {}
            sharedWs = null
            wsConnected = false
            wsIp = null
            toFail = pending.failGeneration(wsGeneration)
            wsGeneration++
        }
        failEntries(toFail, cause)
    }

    private fun withWebSocket(
        action: WsAction,
        onResult: (Result<Unit>) -> Unit,
        isRetry: Boolean = false
    ) {
        val targetIp = ip
        var immediate: Pair<WebSocket, PendingRequests.Entry<WsAction>>? = null
        synchronized(wsLock) {
            val cur = sharedWs
            if (cur != null && wsConnected && wsIp == targetIp) {
                immediate = cur to PendingRequests.Entry(wsGeneration, Long.MAX_VALUE, action, onResult)
            } else if (cur != null && wsIp == targetIp) {
                // A connection attempt for this address is already running: queue behind it.
                val entry = PendingRequests.Entry(
                    wsGeneration,
                    System.currentTimeMillis() + PENDING_TIMEOUT_MS,
                    action,
                    onResult
                )
                if (pending.add(entry)) {
                    schedulePendingTimeout(entry)
                } else {
                    scheduler.execute {
                        complete(entry, Result.failure(Exception("Too many TV commands waiting")))
                    }
                }
            } else {
                // No usable socket: retire the old one, fail requests queued for it, and
                // start a new generation so late events from it cannot touch new requests.
                val stale = pending.failAll()
                try { cur?.close(1000, "reset") } catch (_: Exception) {}
                sharedWs = null
                wsConnected = false
                wsGeneration++
                wsIp = targetIp
                if (stale.isNotEmpty()) {
                    scheduler.execute { failEntries(stale, Exception("TV connection replaced")) }
                }
                val entry = PendingRequests.Entry(
                    wsGeneration,
                    System.currentTimeMillis() + PENDING_TIMEOUT_MS,
                    action,
                    onResult
                )
                pending.add(entry)
                schedulePendingTimeout(entry)
                startConnectionLocked(targetIp, wsGeneration)
            }
        }
        val (ws, entry) = immediate ?: return
        runAction(ws, entry, isRetry)
    }

    /**
     * Builds the request and opens the socket. Caller holds [wsLock]. A malformed saved IP
     * fails the queued entries instead of throwing into the caller's thread.
     */
    private fun startConnectionLocked(targetIp: String, generation: Long) {
        val req = try {
            val nameB64 = Base64.encodeToString("Antigravity".toByteArray(), Base64.NO_WRAP)
            val tok = token
            val tokParam = if (tok.isNotEmpty()) "&token=$tok" else ""
            val url = "wss://$targetIp:8002/api/v2/channels/samsung.remote.control?name=$nameB64$tokParam"
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            val toFail = pending.failGeneration(generation)
            sharedWs = null
            wsConnected = false
            wsIp = null
            scheduler.execute { failEntries(toFail, e) }
            return
        }

        connectingIp = targetIp
        candidateFingerprint = null
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return // One malformed frame must not kill a healthy connection.
                }
                when (json.optString("event")) {
                    "ms.channel.connect" -> {
                        val newTok = json.optJSONObject("data")?.optString("token", "") ?: ""
                        if (newTok.isNotEmpty()) token = newTok
                        val toRun: List<PendingRequests.Entry<WsAction>>
                        synchronized(wsLock) {
                            if (sharedWs !== webSocket) return
                            // Pairing confirmed by the TV: pin the certificate it presented.
                            candidateFingerprint?.let { fp ->
                                if (storedPin(targetIp) == null) {
                                    prefs.edit().putString("tv_cert_pin_$targetIp", fp).apply()
                                }
                            }
                            wsConnected = true
                            toRun = pending.drainGeneration(generation)
                        }
                        for (entry in toRun) runAction(webSocket, entry, isRetry = false)
                    }
                    "ms.channel.unauthorized" ->
                        invalidateWs(webSocket, Exception("TV denied connection"))
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                invalidateWs(webSocket, Exception("TV closed the connection"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                invalidateWs(webSocket, Exception("TV closed the connection"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                invalidateWs(webSocket, t)
            }
        })
        sharedWs = ws

        // Pairing can legitimately wait for a person to accept on the TV screen, so the
        // connection attempt gets a generous cap; individual keys expire sooner (above)
        // without killing the attempt, and a later press succeeds once pairing completes.
        scheduler.schedule({
            var toFail: List<PendingRequests.Entry<WsAction>> = emptyList()
            synchronized(wsLock) {
                if (sharedWs === ws && !wsConnected) {
                    try { ws.close(1000, "connect timeout") } catch (_: Exception) {}
                    sharedWs = null
                    wsIp = null
                    toFail = pending.failGeneration(generation)
                    wsGeneration++
                }
            }
            failEntries(toFail, Exception("TV did not confirm the connection"))
        }, CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun schedulePendingTimeout(entry: PendingRequests.Entry<WsAction>) {
        val delay = (entry.deadlineMs - System.currentTimeMillis()).coerceAtLeast(0)
        scheduler.schedule({
            val expired = pending.expire(System.currentTimeMillis())
            failEntries(expired, Exception("TV did not answer in time"))
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun runAction(
        ws: WebSocket,
        entry: PendingRequests.Entry<WsAction>,
        isRetry: Boolean
    ) {
        val returned = java.util.concurrent.atomic.AtomicBoolean(false)
        var syncSendFailed = false
        try {
            entry.payload(ws) { result ->
                when {
                    result.isSuccess -> complete(entry, result)
                    // A failure reported after the action returned (sendText's closing
                    // message) is final: retrying would duplicate what already went out.
                    returned.get() -> complete(entry, result)
                    else -> syncSendFailed = true
                }
            }
        } catch (_: Exception) {
            syncSendFailed = true
        }
        returned.set(true)
        if (syncSendFailed) {
            if (isRetry) {
                complete(entry, Result.failure(Exception("TV connection lost")))
            } else {
                // The socket looked connected but refused the message: it is dead. Replace
                // it and retry this one action once on a fresh connection.
                invalidateWs(ws, Exception("TV connection lost"))
                withWebSocket(entry.payload, { result -> complete(entry, result) }, isRetry = true)
            }
        }
    }

    /** Sends [payload]; success means the socket accepted it, failure means it refused. */
    private fun sendOrFail(ws: WebSocket, payload: String, done: (Result<Unit>) -> Unit) {
        if (ws.send(payload)) done(Result.success(Unit))
        else done(Result.failure(Exception("TV connection lost")))
    }

    fun sendKey(key: String, onResult: (Result<Unit>) -> Unit) {
        withWebSocket({ ws, done ->
            val payload = JSONObject().apply {
                put("method", "ms.remote.control")
                put("params", JSONObject().apply {
                    put("Cmd", "Click")
                    put("DataOfCmd", key)
                    put("Option", "false")
                    put("TypeOfRemote", "SendRemoteKey")
                })
            }
            sendOrFail(ws, payload.toString(), done)
        }, onResult)
    }

    fun sendMouseMove(dx: Int, dy: Int) {
        // Pointer movement is worthless a moment later, so it is never queued behind a
        // connection attempt: send on the live socket or drop it silently. The next move
        // event (25 ms later) carries the fresh position.
        val ws: WebSocket?
        synchronized(wsLock) {
            ws = if (wsConnected) sharedWs else null
        }
        if (ws == null) return
        val payload = JSONObject().apply {
            put("method", "ms.remote.control")
            put("params", JSONObject().apply {
                put("Cmd", "Move")
                put("Position", JSONObject().apply {
                    put("x", dx)
                    put("y", dy)
                    put("Time", System.currentTimeMillis().toString())
                })
                put("TypeOfRemote", "ProcessMouseDevice")
            })
        }
        if (!ws.send(payload.toString())) {
            invalidateWs(ws, Exception("TV connection lost"))
        }
    }

    fun sendMouseClick(onResult: (Result<Unit>) -> Unit = {}) {
        withWebSocket({ ws, done ->
            val payload = JSONObject().apply {
                put("method", "ms.remote.control")
                put("params", JSONObject().apply {
                    put("Cmd", "LeftClick")
                    put("TypeOfRemote", "ProcessMouseDevice")
                })
            }
            sendOrFail(ws, payload.toString(), done)
        }, onResult)
    }

    fun sendText(text: String, onResult: (Result<Unit>) -> Unit) {
        val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        withWebSocket({ ws, done ->
            val first = JSONObject().apply {
                put("method", "ms.remote.control")
                put("params", JSONObject().apply {
                    put("Cmd", b64)
                    put("DataOfCmd", "base64")
                    put("TypeOfRemote", "SendInputString")
                })
            }.toString()
            if (!ws.send(first)) {
                done(Result.failure(Exception("TV connection lost")))
                return@withWebSocket
            }
            // Success is reported only after the closing message is also accepted.
            scheduler.schedule({
                val end = JSONObject().apply {
                    put("method", "ms.remote.control")
                    put("params", JSONObject().apply {
                        put("TypeOfRemote", "SendInputEnd")
                    })
                }.toString()
                sendOrFail(ws, end, done)
            }, 200, TimeUnit.MILLISECONDS)
        }, onResult)
    }

    fun launchApp(appId: String, onResult: (Result<Unit>) -> Unit) {
        val targetIp = ip
        Thread {
            val result = try {
                val req = Request.Builder()
                    .url("http://$targetIp:8001/api/v2/applications/$appId")
                    .post("".toRequestBody(null))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) Result.success(Unit)
                    else Result.failure(Exception("HTTP ${resp.code}"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
            onResult(result)
        }.start()
    }

    fun launchYouTubeVideo(videoId: String, onResult: (Result<Unit>) -> Unit) {
        val targetIp = ip
        Thread {
            val result = try {
                // Primary: DIAL on port 8080 (starts playback directly on supported Tizen versions)
                val dialReq = Request.Builder()
                    .url("http://$targetIp:8080/ws/apps/YouTube")
                    .post("v=$videoId".toRequestBody("text/plain; charset=utf-8".toMediaType()))
                    .build()
                val dialOk = try {
                    dialClient.newCall(dialReq).execute().use { it.isSuccessful }
                } catch (_: Exception) {
                    false
                }
                if (dialOk) {
                    Result.success(Unit)
                } else {
                    // Fallback: REST v2 on port 8001 with metaTag
                    val body = JSONObject().put("metaTag", "v=$videoId").toString()
                    val restReq = Request.Builder()
                        .url("http://$targetIp:8001/api/v2/applications/111299001912")
                        .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    httpClient.newCall(restReq).execute().use { resp ->
                        if (resp.isSuccessful) Result.success(Unit)
                        else Result.failure(Exception("HTTP ${resp.code}"))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
            onResult(result)
        }.start()
    }

    fun getVolume(onResult: (Result<Int>) -> Unit) {
        val targetIp = ip
        Thread { onResult(getVolumeBlocking(targetIp)) }.start()
    }

    fun setVolume(vol: Int, onResult: (Result<Int>) -> Unit) {
        val targetIp = ip
        Thread { onResult(setVolumeBlocking(targetIp, vol)) }.start()
    }

    /**
     * Blocking volume read for the call-mute controller, which serializes its work on
     * one thread. [timeoutMs] bounds the whole call so a dead TV cannot hold a
     * broadcast receiver open; the UI path keeps the normal HTTP timeouts.
     */
    fun getVolumeBlocking(targetIp: String = ip, timeoutMs: Long = 8_000): Result<Int> {
        val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:GetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
      <InstanceID>0</InstanceID><Channel>Master</Channel>
    </u:GetVolume>
  </s:Body>
</s:Envelope>"""
        return try {
            val (code, body) = volumeSoap(targetIp, "GetVolume", soap, timeoutMs)
            val volume = if (code in 200..299) Reliability.parseVolume(body) else null
            if (volume != null) Result.success(volume)
            else Result.failure(Exception("TV did not report a volume (HTTP $code)"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun setVolumeBlocking(targetIp: String = ip, vol: Int, timeoutMs: Long = 8_000): Result<Int> {
        val clamped = vol.coerceIn(0, 100)
        val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:SetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
      <InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$clamped</DesiredVolume>
    </u:SetVolume>
  </s:Body>
</s:Envelope>"""
        return try {
            val (code, _) = volumeSoap(targetIp, "SetVolume", soap, timeoutMs)
            if (code in 200..299) Result.success(clamped)
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun volumeSoap(
        targetIp: String, action: String, soap: String, timeoutMs: Long
    ): Pair<Int, String> {
        val callClient = httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder()
            .url("http://$targetIp:9197/upnp/control/RenderingControl1")
            .addHeader("SOAPACTION", "\"urn:schemas-upnp-org:service:RenderingControl:1#$action\"")
            .post(soap.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .build()
        return callClient.newCall(req).execute().use { resp ->
            resp.code to (resp.body?.string() ?: "")
        }
    }

    fun wakeOnLan(macStr: String = mac, onResult: (Result<Unit>) -> Unit) {
        Thread {
            val result = try {
                val macBytes = macStr.split(":", "-")
                    .filter { it.isNotEmpty() }
                    .map { it.toInt(16).toByte() }
                    .toByteArray()
                if (macBytes.size != 6) {
                    Result.failure(Exception("No TV MAC address saved yet"))
                } else {
                    val packet = ByteArray(6 + 16 * 6)
                    for (i in 0 until 6) packet[i] = 0xFF.toByte()
                    for (i in 0 until 16) System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6)

                    val targets = wolBroadcastAddresses()
                    if (targets.isEmpty()) {
                        Result.failure(Exception("No broadcast address on this network"))
                    } else {
                        var sent = 0
                        java.net.DatagramSocket().use { sock ->
                            sock.broadcast = true
                            for (addr in targets) {
                                try {
                                    sock.send(java.net.DatagramPacket(packet, packet.size, addr, 9))
                                    sent++
                                } catch (_: Exception) {}
                            }
                        }
                        if (sent > 0) Result.success(Unit)
                        else Result.failure(Exception("Wake packet could not be sent"))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
            onResult(result)
        }.start()
    }

    /**
     * The directed broadcast of every active IPv4 interface, plus the limited broadcast as a
     * fallback, instead of a hardcoded 192.168.1.255 that only matched one subnet.
     */
    private fun wolBroadcastAddresses(): List<java.net.InetAddress> {
        val out = LinkedHashSet<java.net.InetAddress>()
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val b = ia.broadcast ?: continue
                    if (b is java.net.Inet4Address) out.add(b)
                }
            }
        } catch (_: Exception) {}
        try {
            out.add(java.net.InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {}
        return out.toList()
    }
}
