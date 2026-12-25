package com.antigravity.smartremote

import android.content.Context
import android.util.Base64
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class SamsungClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("remote_prefs", Context.MODE_PRIVATE)

    var ip: String
        get() = prefs.getString("tv_ip", "192.168.1.2") ?: "192.168.1.2"
        set(value) {
            val changed = value != ip
            prefs.edit().putString("tv_ip", value).apply()
            closeWs()
            if (changed) fetchMacIfMissing(force = true)
        }

    var mac: String
        get() = prefs.getString("tv_mac", "") ?: ""
        private set(value) = prefs.edit().putString("tv_mac", value).apply()

    fun fetchMacIfMissing(force: Boolean = false) {
        if (!force && prefs.contains("tv_mac")) return
        Thread {
            try {
                val req = Request.Builder().url("http://$ip:8001/api/v2/").get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val dev = JSONObject(resp.body?.string() ?: "").optJSONObject("device") ?: return@Thread
                    val m = dev.optString("wifiMac", "").trim()
                    if (m.matches(Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$"))) mac = m
                }
            } catch (_: Exception) {}
        }.start()
    }

    private var token: String
        get() = prefs.getString("tv_token", "") ?: ""
        set(value) = prefs.edit().putString("tv_token", value).apply()

    private val client: OkHttpClient by lazy {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val ssl = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustAll[0] as X509TrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private val wsLock = Any()
    private var sharedWs: WebSocket? = null
    private var wsConnected = false
    private var wsIp: String? = null
    private val pendingActions = mutableListOf<Pair<(WebSocket) -> Unit, (Result<Unit>) -> Unit>>()

    private fun closeWs() {
        synchronized(wsLock) {
            try { sharedWs?.close(1000, "reset") } catch (_: Exception) {}
            sharedWs = null
            wsConnected = false
            wsIp = null
        }
    }

    private fun withWebSocket(
        onConnected: (WebSocket) -> Unit,
        onResult: (Result<Unit>) -> Unit,
        isRetry: Boolean = false
    ) {
        val targetIp = ip
        synchronized(wsLock) {
            val cur = sharedWs
            if (cur != null && wsConnected && wsIp == targetIp) {
                val ok = try {
                    onConnected(cur)
                    true
                } catch (_: Exception) {
                    false
                }
                if (ok) {
                    onResult(Result.success(Unit))
                    return
                } else {
                    closeWs()
                    if (!isRetry) {
                        withWebSocket(onConnected, onResult, isRetry = true)
                        return
                    }
                }
            }

            pendingActions.add(onConnected to onResult)
            if (cur != null && wsIp == targetIp) return // Already connecting
            closeWs()
            wsIp = targetIp

            val nameB64 = Base64.encodeToString("Antigravity".toByteArray(), Base64.NO_WRAP)
            val tok = token
            val tokParam = if (tok.isNotEmpty()) "&token=$tok" else ""
            val url = "wss://$targetIp:8002/api/v2/channels/samsung.remote.control?name=$nameB64$tokParam"
            val req = Request.Builder().url(url).build()

            sharedWs = client.newWebSocket(req, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val json = JSONObject(text)
                        val ev = json.optString("event")
                        if (ev == "ms.channel.connect") {
                            val newTok = json.optJSONObject("data")?.optString("token", "") ?: ""
                            if (newTok.isNotEmpty()) token = newTok
                            val toRun: List<Pair<(WebSocket) -> Unit, (Result<Unit>) -> Unit>>
                            synchronized(wsLock) {
                                wsConnected = true
                                toRun = pendingActions.toList()
                                pendingActions.clear()
                            }
                            for ((act, cb) in toRun) {
                                try {
                                    act(webSocket)
                                    cb(Result.success(Unit))
                                } catch (e: Exception) {
                                    cb(Result.failure(e))
                                }
                            }
                        } else if (ev == "ms.channel.unauthorized") {
                            failAll(Exception("TV denied connection"))
                        }
                    } catch (e: Exception) {
                        failAll(e)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    synchronized(wsLock) {
                        if (sharedWs === webSocket) {
                            sharedWs = null
                            wsConnected = false
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    synchronized(wsLock) {
                        if (sharedWs === webSocket) {
                            sharedWs = null
                            wsConnected = false
                        }
                    }
                    failAll(t)
                }

                private fun failAll(t: Throwable) {
                    val toFail: List<Pair<(WebSocket) -> Unit, (Result<Unit>) -> Unit>>
                    synchronized(wsLock) {
                        sharedWs = null
                        wsConnected = false
                        toFail = pendingActions.toList()
                        pendingActions.clear()
                    }
                    for ((_, cb) in toFail) cb(Result.failure(t))
                }
            })
        }
    }

    fun sendKey(key: String, onResult: (Result<Unit>) -> Unit) {
        withWebSocket({ ws ->
            val payload = JSONObject().apply {
                put("method", "ms.remote.control")
                put("params", JSONObject().apply {
                    put("Cmd", "Click")
                    put("DataOfCmd", key)
                    put("Option", "false")
                    put("TypeOfRemote", "SendRemoteKey")
                })
            }
            ws.send(payload.toString())
        }, onResult)
    }

    fun sendMouseMove(dx: Int, dy: Int) {
        withWebSocket({ ws ->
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
            ws.send(payload.toString())
        }, {})
    }

    fun sendMouseClick() {
        withWebSocket({ ws ->
            val payload = JSONObject().apply {
                put("method", "ms.remote.control")
                put("params", JSONObject().apply {
                    put("Cmd", "LeftClick")
                    put("TypeOfRemote", "ProcessMouseDevice")
                })
            }
            ws.send(payload.toString())
        }, {})
    }

    fun sendText(text: String, onResult: (Result<Unit>) -> Unit) {
        val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        withWebSocket({ ws ->
            ws.send(JSONObject().apply {
                put("method", "ms.remote.control")
                put("params", JSONObject().apply {
                    put("Cmd", b64)
                    put("DataOfCmd", "base64")
                    put("TypeOfRemote", "SendInputString")
                })
            }.toString())
            Thread {
                Thread.sleep(200)
                ws.send(JSONObject().apply {
                    put("method", "ms.remote.control")
                    put("params", JSONObject().apply {
                        put("TypeOfRemote", "SendInputEnd")
                    })
                }.toString())
            }.start()
        }, onResult)
    }

    fun launchApp(appId: String, onResult: (Result<Unit>) -> Unit) {
        Thread {
            try {
                val req = Request.Builder()
                    .url("http://$ip:8001/api/v2/applications/$appId")
                    .post("".toRequestBody(null))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) onResult(Result.success(Unit))
                    else onResult(Result.failure(Exception("HTTP ${resp.code}")))
                }
            } catch (e: Exception) {
                onResult(Result.failure(e))
            }
        }.start()
    }

    fun launchYouTubeVideo(videoId: String, onResult: (Result<Unit>) -> Unit) {
        Thread {
            try {
                // Primary: DIAL on port 8080 (starts playback directly on supported Tizen versions)
                val dialReq = Request.Builder()
                    .url("http://$ip:8080/ws/apps/YouTube")
                    .post("v=$videoId".toRequestBody("text/plain; charset=utf-8".toMediaType()))
                    .build()
                try {
                    client.newCall(dialReq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            onResult(Result.success(Unit))
                            return@Thread
                        }
                    }
                } catch (_: Exception) {}

                // Fallback: REST v2 on port 8001 with metaTag
                val body = JSONObject().put("metaTag", "v=$videoId").toString()
                val restReq = Request.Builder()
                    .url("http://$ip:8001/api/v2/applications/111299001912")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(restReq).execute().use { resp ->
                    if (resp.isSuccessful) onResult(Result.success(Unit))
                    else onResult(Result.failure(Exception("HTTP ${resp.code}")))
                }
            } catch (e: Exception) {
                onResult(Result.failure(e))
            }
        }.start()
    }

    fun getVolume(onResult: (Result<Int>) -> Unit) {
        Thread {
            try {
                val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:GetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
      <InstanceID>0</InstanceID><Channel>Master</Channel>
    </u:GetVolume>
  </s:Body>
</s:Envelope>"""
                val req = Request.Builder()
                    .url("http://$ip:9197/upnp/control/RenderingControl1")
                    .addHeader("SOAPACTION", "\"urn:schemas-upnp-org:service:RenderingControl:1#GetVolume\"")
                    .post(soap.toRequestBody("text/xml; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string() ?: ""
                    val m = Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(body)
                    val v = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    onResult(Result.success(v))
                }
            } catch (e: Exception) {
                onResult(Result.failure(e))
            }
        }.start()
    }

    fun setVolume(vol: Int, onResult: (Result<Int>) -> Unit) {
        Thread {
            try {
                val clamped = vol.coerceIn(0, 100)
                val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:SetVolume xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
      <InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$clamped</DesiredVolume>
    </u:SetVolume>
  </s:Body>
</s:Envelope>"""
                val req = Request.Builder()
                    .url("http://$ip:9197/upnp/control/RenderingControl1")
                    .addHeader("SOAPACTION", "\"urn:schemas-upnp-org:service:RenderingControl:1#SetVolume\"")
                    .post(soap.toRequestBody("text/xml; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) onResult(Result.success(clamped))
                    else onResult(Result.failure(Exception("HTTP ${resp.code}")))
                }
            } catch (e: Exception) {
                onResult(Result.failure(e))
            }
        }.start()
    }

    fun wakeOnLan(macStr: String = mac, onResult: (Result<Unit>) -> Unit) {
        Thread {
            try {
                val macBytes = macStr.split(":", "-")
                    .filter { it.isNotEmpty() }
                    .map { it.toInt(16).toByte() }
                    .toByteArray()
                if (macBytes.size != 6) {
                    onResult(Result.failure(Exception("No TV MAC address saved yet")))
                    return@Thread
                }
                val packet = ByteArray(6 + 16 * 6)
                for (i in 0 until 6) packet[i] = 0xFF.toByte()
                for (i in 0 until 16) System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6)

                val targets = wolBroadcastAddresses()
                if (targets.isEmpty()) {
                    onResult(Result.failure(Exception("No broadcast address on this network")))
                    return@Thread
                }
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
                if (sent > 0) onResult(Result.success(Unit))
                else onResult(Result.failure(Exception("Wake packet could not be sent")))
            } catch (e: Exception) {
                onResult(Result.failure(e))
            }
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
