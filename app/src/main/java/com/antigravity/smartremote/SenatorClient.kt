package com.antigravity.smartremote

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.zip.Inflater

data class ChannelItem(
    val index: Int,
    val num: Int,
    val id: String,
    val name: String,
    val satIndex: Int,
    val hd: Boolean,
    val scramble: Boolean,
    val favBit: Int,
    val epg: Boolean
)

data class SatelliteItem(val index: Int, val name: String)

data class EpgEvent(
    val dayIndex: Int,
    val start: String,
    val end: String,
    val title: String
)

class SenatorClient(context: Context) {
    private val appCtx = context.applicationContext
    private val cacheFile = java.io.File(appCtx.filesDir, "channels_cache.json")
    private val prefs = appCtx.getSharedPreferences("remote_prefs", Context.MODE_PRIVATE)
    // Commands (keys, zapping, edits) keep their own thread so a slow bulk read cannot queue
    // ahead of them; the channel list and the EPG get a second one. Both share the receiver's
    // single socket, so each request/response exchange is serialised by ioLock and the bulk
    // reader releases it between chunks.
    private val executor = Executors.newSingleThreadExecutor()
    private val bulkExecutor = Executors.newSingleThreadExecutor()
    private val ioLock = Any()
    @Volatile private var sharedSocket: Socket? = null
    @Volatile private var connectedIp: String? = null
    @Volatile private var cachedChannels: List<ChannelItem>? = null
    @Volatile private var cachedSatellites: Map<Int, String> = emptyMap()
    @Volatile private var cachedTotal: Int = 0

    var ip: String
        get() = prefs.getString("sen_ip", "192.168.1.3") ?: "192.168.1.3"
        set(value) {
            prefs.edit().putString("sen_ip", value).apply()
            closeSocket()
        }

    val keyMap = mapOf(
        "0" to 12, "1" to 13, "2" to 14, "3" to 15, "4" to 16,
        "5" to 17, "6" to 18, "7" to 19, "8" to 20, "9" to 21,
        "MUTE" to 23,
        "SAT" to 30,
        "SUBTITLE" to 31,
        "FAV" to 33,
        "VOL_UP" to 35, "RIGHT" to 35,
        "VOL_DOWN" to 36, "LEFT" to 36,
        "PAGE_DOWN" to 37,
        "PAGE_UP" to 38,
        "FIND" to 39,
        "POWER" to 42,
        "USB" to 43,
        "AUDIO" to 54,
        "PAUSE" to 55,
        "MENU" to 68,
        "UP" to 1,
        "DOWN" to 2,
        "CH_UP" to 69,
        "CH_DOWN" to 70,
        "EXIT" to 7,
        "APPS" to 76,
        "OK" to 77,
        "YOUTUBE" to 81
    )

    private fun formatPacket(payload: String): ByteArray {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val header = "Start%07dEnd".format(bytes.size).toByteArray(Charsets.UTF_8)
        return header + bytes
    }

    private fun closeSocket() {
        try { sharedSocket?.close() } catch (_: Exception) {}
        sharedSocket = null
        connectedIp = null
    }

    private fun ensureConnected(): Socket {
        val targetIp = ip
        val cur = sharedSocket
        if (cur != null && !cur.isClosed && cur.isConnected && connectedIp == targetIp) {
            return cur
        }
        closeSocket()
        val s = Socket()
        s.keepAlive = true
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(targetIp, 20000), 3000)
        val out = s.getOutputStream()
        out.write(formatPacket("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><Command request=\"998\" />"))
        out.flush()
        Thread.sleep(280)
        sharedSocket = s
        connectedIp = targetIp
        return s
    }

    private fun readFramedPacketSync(s: Socket, idleWaitMs: Long, maxWaitMs: Long): ByteArray {
        s.soTimeout = 200
        val inp = s.getInputStream()
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        val start = System.currentTimeMillis()
        var lastRead = start
        var expectedTotal = -1
        while (System.currentTimeMillis() - start < maxWaitMs) {
            try {
                val n = inp.read(buf)
                if (n > 0) {
                    baos.write(buf, 0, n)
                    lastRead = System.currentTimeMillis()
                    if (expectedTotal < 0 && baos.size() >= 16) {
                        val head = baos.toByteArray()
                        // STB -> PHONE frames start with "GCDH" + uint32 LE payload length + 8 bytes metadata
                        for (i in 0..(head.size - 16)) {
                            if (head[i] == 'G'.code.toByte() && head[i + 1] == 'C'.code.toByte() &&
                                head[i + 2] == 'D'.code.toByte() && head[i + 3] == 'H'.code.toByte()
                            ) {
                                val len = (head[i + 4].toInt() and 0xFF) or
                                    ((head[i + 5].toInt() and 0xFF) shl 8) or
                                    ((head[i + 6].toInt() and 0xFF) shl 16) or
                                    ((head[i + 7].toInt() and 0xFF) shl 24)
                                if (len in 0..20_000_000) expectedTotal = i + 16 + len
                                break
                            }
                        }
                    }
                    if (expectedTotal > 0 && baos.size() >= expectedTotal) break
                } else if (n < 0) {
                    break
                }
            } catch (_: Exception) {
                if (baos.size() > 0 && System.currentTimeMillis() - lastRead >= idleWaitMs) break
            }
        }
        return baos.toByteArray()
    }

    private fun saveCache(channels: List<ChannelItem>, sats: Map<Int, String>) {
        try {
            val root = JSONObject()
            val satObj = JSONObject()
            for ((k, v) in sats) satObj.put(k.toString(), v)
            root.put("sats", satObj)
            val chArr = JSONArray()
            for (c in channels) {
                chArr.put(JSONObject().apply {
                    put("i", c.index); put("n", c.num); put("id", c.id); put("nm", c.name)
                    put("s", c.satIndex); put("hd", c.hd); put("sc", c.scramble)
                    put("f", c.favBit); put("e", c.epg)
                })
            }
            root.put("channels", chArr)
            cacheFile.writeText(root.toString())
        } catch (_: Exception) {}
    }

    private fun loadCache(): Pair<List<ChannelItem>, Map<Int, String>>? {
        return try {
            if (!cacheFile.exists()) return null
            val root = JSONObject(cacheFile.readText())
            val satObj = root.optJSONObject("sats") ?: JSONObject()
            val sats = mutableMapOf<Int, String>()
            val keys = satObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                k.toIntOrNull()?.let { sats[it] = satObj.optString(k) }
            }
            val arr = root.optJSONArray("channels") ?: return null
            val list = ArrayList<ChannelItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(ChannelItem(
                    index = o.optInt("i"), num = o.optInt("n"), id = o.optString("id"),
                    name = o.optString("nm"), satIndex = o.optInt("s"),
                    hd = o.optBoolean("hd"), scramble = o.optBoolean("sc"),
                    favBit = o.optInt("f"), epg = o.optBoolean("e")
                ))
            }
            if (list.isEmpty()) null else (list to sats)
        } catch (_: Exception) { null }
    }

    /**
     * Sends [payload] and returns the receiver's JSON reply.
     *
     * Returns null only when the receiver sent nothing that looks like a reply inside the
     * timeouts. That is a failure, not an empty success: a rejected or ignored request looks
     * exactly the same on the wire. A reply that arrives but cannot be parsed throws instead.
     */
    private fun sendJsonReqSync(payload: String, idleWaitMs: Long = 220, maxWaitMs: Long = 1200): JSONArray? =
        synchronized(ioLock) { sendJsonReqSyncLocked(payload, idleWaitMs, maxWaitMs) }

    private fun sendJsonReqSyncLocked(payload: String, idleWaitMs: Long, maxWaitMs: Long): JSONArray? {
        val s = ensureConnected()
        val inp = s.getInputStream()
        // Drain any leftover bytes (e.g. login response)
        try {
            val drain = ByteArray(1024)
            while (inp.available() > 0) inp.read(drain)
        } catch (_: Exception) {}

        val out = s.getOutputStream()
        out.write(formatPacket(payload))
        out.flush()

        val raw = readFramedPacketSync(s, idleWaitMs, maxWaitMs)
        val idx = raw.indices.firstOrNull { i ->
            i + 1 < raw.size && raw[i] == 0x78.toByte() && raw[i + 1] == 0x9c.toByte()
        } ?: return null

        val inflater = Inflater()
        inflater.setInput(raw, idx, raw.size - idx)
        val outStream = ByteArrayOutputStream()
        val outBuf = ByteArray(8192)
        while (!inflater.finished()) {
            val count = inflater.inflate(outBuf)
            if (count == 0) break
            outStream.write(outBuf, 0, count)
        }
        inflater.end()
        return JSONArray(outStream.toString("UTF-8"))
    }

    /**
     * Whether a reply says the receiver carried the request out. The receiver reports that with
     * "success":"1" (as it does for request 1009) or with "Data":"1" (as it does for the PIN
     * check on 1056); a reply carrying neither flag is treated as a rejection.
     */
    private fun replySucceeded(arr: JSONArray?): Boolean {
        val obj = arr?.optJSONObject(0) ?: return false
        for (key in arrayOf("success", "Success", "Data")) {
            val v = obj.optString(key, "")
            if (v.isNotEmpty()) return v == "1" || v.equals("true", ignoreCase = true)
        }
        return false
    }

    fun sendKey(keyName: String, onResult: (Result<Unit>) -> Unit) {
        val code = keyMap[keyName] ?: keyName.toIntOrNull()
        if (code == null) {
            onResult(Result.failure(Exception("Unknown key: $keyName")))
            return
        }
        executor.execute {
            val json = JSONObject().apply {
                put("request", "1040")
                put("array", JSONArray().put(JSONObject().put("KeyValue", code.toString())))
            }.toString()
            val pkt = formatPacket(json)
            var lastErr: Exception? = null
            for (attempt in 1..2) {
                try {
                    synchronized(ioLock) {
                        val s = ensureConnected()
                        s.getOutputStream().apply { write(pkt); flush() }
                    }
                    onResult(Result.success(Unit))
                    return@execute
                } catch (e: Exception) {
                    lastErr = e
                    closeSocket()
                    if (attempt == 1) Thread.sleep(250)
                }
            }
            onResult(Result.failure(lastErr ?: Exception("Connection failed")))
        }
    }

    fun switchChannel(serviceId: String, onResult: (Result<Unit>) -> Unit) {
        executor.execute {
            val json = JSONObject().apply {
                put("request", "1000")
                put("array", JSONArray().put(JSONObject().apply {
                    put("TvState", "0")
                    put("ProgramId", serviceId)
                }))
            }.toString()
            val pkt = formatPacket(json)
            var lastErr: Exception? = null
            for (attempt in 1..2) {
                try {
                    synchronized(ioLock) {
                        val s = ensureConnected()
                        s.getOutputStream().apply { write(pkt); flush() }
                    }
                    onResult(Result.success(Unit))
                    return@execute
                } catch (e: Exception) {
                    lastErr = e
                    closeSocket()
                    if (attempt == 1) Thread.sleep(250)
                }
            }
            onResult(Result.failure(lastErr ?: Exception("Zap failed")))
        }
    }

    private fun sendEditReq(json: String, onResult: (Result<Unit>) -> Unit) {
        executor.execute {
            val reply = try {
                sendJsonReqSync(json, 350, 1500)
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
                return@execute
            }
            if (reply == null) {
                // Nothing came back, so the socket may be out of step with the receiver.
                closeSocket()
                onResult(Result.failure(Exception("Receiver did not answer the change request")))
                return@execute
            }
            if (!replySucceeded(reply)) {
                onResult(Result.failure(Exception("Receiver rejected the change")))
                return@execute
            }
            cachedChannels = null
            onResult(Result.success(Unit))
        }
    }

    fun renameChannel(serviceId: String, newName: String, onResult: (Result<Unit>) -> Unit) {
        val j = JSONObject().apply {
            put("request", "1001")
            put("array", JSONArray().put(JSONObject().apply {
                put("ProgramId", serviceId); put("ProgramName", newName); put("TvState", "0")
            }))
        }.toString()
        sendEditReq(j, onResult)
    }

    fun deleteChannel(serviceId: String, onResult: (Result<Unit>) -> Unit) {
        val j = JSONObject().apply {
            put("request", "1002"); put("TotalNum", "1"); put("TvState", "0")
            put("array", JSONArray().put(JSONObject().put("ProgramId", serviceId)))
        }.toString()
        sendEditReq(j, onResult)
    }

    fun toggleLockChannel(serviceId: String, pin: String = "0000", onResult: (Result<Unit>) -> Unit) {
        executor.execute {
            try {
                val pRes = sendJsonReqSync("{\"data\":\"$pin\",\"request\":\"1056\"}", 300, 1200)
                val ok = pRes?.optJSONObject(0)?.optString("Data") == "1"
                if (!ok) { onResult(Result.failure(Exception("Wrong PIN"))); return@execute }
                val j = JSONObject().apply {
                    put("request", "1003"); put("TotalNum", "1")
                    put("array", JSONArray().put(JSONObject().apply {
                        put("ProgramId", serviceId); put("TvState", "0")
                    }))
                }.toString()
                val reply = sendJsonReqSync(j, 350, 1500)
                if (reply == null) {
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not answer the lock request")))
                    return@execute
                }
                if (!replySucceeded(reply)) {
                    onResult(Result.failure(Exception("Receiver rejected the lock change")))
                    return@execute
                }
                onResult(Result.success(Unit))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun favoriteChannel(serviceId: String, favMark: String = "2", onResult: (Result<Unit>) -> Unit) {
        val j = JSONObject().apply {
            put("request", "1004"); put("FavMark", favMark); put("FavorGroupID", "")
            put("TotalNum", "1"); put("TvState", "0")
            put("array", JSONArray().put(JSONObject().put("ProgramId", serviceId)))
        }.toString()
        sendEditReq(j, onResult)
    }

    fun moveChannel(serviceId: String, moveToPositionId: String, onResult: (Result<Unit>) -> Unit) {
        val j = JSONObject().apply {
            put("request", "1005"); put("TotalNum", "1")
            put("array", JSONArray().put(JSONObject().apply {
                put("MoveToPosition", moveToPositionId); put("ProgramId", serviceId); put("TvState", "0")
            }))
        }.toString()
        sendEditReq(j, onResult)
    }

    fun getInfo(onResult: (Result<String>) -> Unit) {
        executor.execute {
            try {
                val arr = sendJsonReqSync("{\"request\":\"14\"}")
                val obj = arr?.getJSONObject(0)
                if (obj != null) {
                    val ver = obj.optString("SoftwareVersion", "?")
                    val ch = obj.optInt("ChannelNum", 0)
                    if (ch > 0) cachedTotal = ch
                    onResult(Result.success("v$ver • $ch channels"))
                } else {
                    onResult(Result.success("Connected"))
                }
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun loadChannelsAndSatellites(
        forceRefresh: Boolean,
        onResult: (Result<Triple<List<ChannelItem>, Map<Int, String>, String?>>) -> Unit
    ) {
        bulkExecutor.execute {
            try {
                if (!forceRefresh) {
                    val mem = cachedChannels ?: loadCache()?.also { (c, s) ->
                        cachedChannels = c
                        if (s.isNotEmpty()) cachedSatellites = s
                        cachedTotal = c.size
                    }?.first
                    if (mem != null && mem.isNotEmpty()) {
                        val curArr = try { sendJsonReqSync("{\"request\":\"3\"}", 180, 700) } catch (_: Exception) { null }
                        val curId = curArr?.optJSONObject(0)?.optString("Data")
                        onResult(Result.success(Triple(mem, cachedSatellites, curId)))
                        return@execute
                    }
                }

                // 1. Info for channel total
                var total = cachedTotal
                if (total <= 0 || forceRefresh) {
                    val infoArr = sendJsonReqSync("{\"request\":\"14\"}")
                    total = infoArr?.optJSONObject(0)?.optInt("ChannelNum", 0) ?: total
                    cachedTotal = total
                }
                if (total <= 0) {
                    // A request 14 that never answered used to fall through here and report an
                    // empty list as a successful load.
                    onResult(Result.failure(Exception("Receiver did not report a channel count")))
                    return@execute
                }

                // 2. Satellites
                val satArr = sendJsonReqSync("{\"request\":\"22\"}", 220, 1200)
                val satMap = mutableMapOf<Int, String>()
                if (satArr != null) {
                    for (i in 0 until satArr.length()) {
                        val o = satArr.getJSONObject(i)
                        satMap[o.optInt("SatIndex")] = o.optString("SatName")
                    }
                }
                if (satMap.isNotEmpty()) cachedSatellites = satMap

                // 3. Channels in chunks of 100
                val list = mutableListOf<ChannelItem>()
                val step = 100
                var from = 0
                while (from < total) {
                    val to = minOf(total - 1, from + step - 1)
                    val req = "{\"request\":\"0\",\"FromIndex\":\"$from\",\"ToIndex\":\"$to\"}"
                    val chunk = sendJsonReqSync(req, 200, 1600)
                    if (chunk == null) {
                        // A skipped chunk used to be cached as if it were the whole list, and the
                        // short list then became the truth on the next launch.
                        closeSocket()
                        onResult(Result.failure(Exception(
                            "Channel list incomplete: receiver did not answer rows $from-$to")))
                        return@execute
                    }
                    for (i in 0 until chunk.length()) {
                        val ch = chunk.getJSONObject(i)
                        val sid = ch.optString("ServiceID", "0000")
                        val satIdx = sid.take(4).toIntOrNull() ?: -1
                        val idx = ch.optInt("ServiceIndex", from + i)
                        list.add(
                            ChannelItem(
                                index = idx,
                                num = idx + 1,
                                id = sid,
                                name = ch.optString("ServiceName", "CH ${idx + 1}"),
                                satIndex = satIdx,
                                hd = ch.optInt("HD", 0) == 1,
                                scramble = ch.optInt("Scramble", 0) == 1,
                                favBit = ch.optInt("FavBit", 0),
                                epg = ch.optInt("EPG", 0) == 1
                            )
                        )
                    }
                    from += step
                }
                // Every chunk answered, so this is the whole list and safe to cache.
                cachedChannels = list
                if (list.isNotEmpty()) saveCache(list, satMap)

                // 4. Current playing channel
                val curArr = try { sendJsonReqSync("{\"request\":\"3\"}", 180, 700) } catch (_: Exception) { null }
                val curId = curArr?.optJSONObject(0)?.optString("Data")

                onResult(Result.success(Triple(list, satMap, curId)))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    private fun sendBinaryReqSync(payload: String, idleWaitMs: Long = 600, maxWaitMs: Long = 3500): ByteArray =
        synchronized(ioLock) { sendBinaryReqSyncLocked(payload, idleWaitMs, maxWaitMs) }

    private fun sendBinaryReqSyncLocked(payload: String, idleWaitMs: Long, maxWaitMs: Long): ByteArray {
        val s = ensureConnected()
        val inp = s.getInputStream()
        try {
            val drain = ByteArray(1024)
            while (inp.available() > 0) inp.read(drain)
        } catch (_: Exception) {}
        val out = s.getOutputStream()
        out.write(formatPacket(payload))
        out.flush()
        val raw = readFramedPacketSync(s, idleWaitMs, maxWaitMs)
        val idx = raw.indices.firstOrNull { i ->
            i + 1 < raw.size && raw[i] == 0x78.toByte() && raw[i + 1] == 0x9c.toByte()
        } ?: return raw
        val inflater = Inflater()
        inflater.setInput(raw, idx, raw.size - idx)
        val outStream = ByteArrayOutputStream()
        val outBuf = ByteArray(8192)
        while (!inflater.finished()) {
            val count = inflater.inflate(outBuf)
            if (count == 0) break
            outStream.write(outBuf, 0, count)
        }
        inflater.end()
        return outStream.toByteArray()
    }

    fun getScreenshot(onResult: (Result<ByteArray>) -> Unit) {
        executor.execute {
            try {
                val bmp = sendBinaryReqSync("{\"request\":\"10\"}", 600, 3000)
                onResult(Result.success(bmp))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getDatabaseBackup(onResult: (Result<ByteArray>) -> Unit) {
        executor.execute {
            try {
                val sdx = sendBinaryReqSync("{\"request\":\"7\"}", 800, 5000)
                onResult(Result.success(sdx))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getFavGroupNames(onResult: (Result<List<String>>) -> Unit) {
        executor.execute {
            try {
                val arr = sendJsonReqSync("{\"request\":\"12\"}", 300, 1200)
                val out = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val name = o.optString("FavorName", o.optString("Name", "Fav ${i + 1}")).trim()
                        out.add(name.ifEmpty { "Fav ${i + 1}" })
                    }
                }
                onResult(Result.success(out))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getLockSettings(onResult: (Result<String>) -> Unit) {
        executor.execute {
            try {
                val arr = sendJsonReqSync("{\"request\":\"20\"}", 300, 1200)
                val o = arr?.optJSONObject(0)
                if (o == null) { onResult(Result.failure(Exception("No lock settings"))); return@execute }
                val txt = buildString {
                    appendLine("Password Lock: ${if (o.optInt("PasswordLock") == 1) "ON" else "OFF"}")
                    appendLine("Installation Lock: ${if (o.optInt("InstallationLock") == 1) "ON" else "OFF"}")
                    appendLine("Edit Channel Lock: ${if (o.optInt("EditChannelLock") == 1) "ON" else "OFF"}")
                    appendLine("Settings Lock: ${if (o.optInt("SettingsLock") == 1) "ON" else "OFF"}")
                    appendLine("Age Rating: ${o.optInt("AgeRating")}")
                    appendLine("Power Mode: ${o.optInt("PowerMode")}")
                }.trim()
                onResult(Result.success(txt))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getStreamUrl(serviceId: String, onResult: (Result<String>) -> Unit) {
        executor.execute {
            try {
                val req = JSONObject().apply {
                    put("request", "1009")
                    put("array", JSONArray().put(JSONObject().apply {
                        put("ProgramId", serviceId); put("TvState", "0")
                    }))
                }.toString()
                val arr = sendJsonReqSync(req, 400, 1800)
                val obj = arr?.optJSONObject(0)
                val url = obj?.optString("url", "").orEmpty()
                if (url.isNotEmpty() && obj?.optString("success") == "1") {
                    onResult(Result.success(url))
                } else {
                    onResult(Result.failure(Exception("No stream URL returned")))
                }
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getCurrentSignal(onResult: (Result<String>) -> Unit) {
        executor.execute {
            try {
                val arr = sendJsonReqSync("{\"request\":\"30\"}", 300, 1200)
                val o = arr?.optJSONObject(0)
                if (o == null) { onResult(Result.failure(Exception("No signal info"))); return@execute }
                val txt = buildString {
                    val keys = o.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        appendLine("$k: ${o.opt(k)}")
                    }
                }.trim()
                onResult(Result.success(txt.ifEmpty { "No data" }))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getTransponders(onResult: (Result<List<String>>) -> Unit) {
        executor.execute {
            try {
                val arr = sendJsonReqSync("{\"request\":\"24\"}", 300, 2000)
                val out = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val pol = if (o.optInt("POL", 0) == 0) "H" else "V"
                        val sName = cachedSatellites[o.optInt("SatIndex")] ?: "Sat ${o.optInt("SatIndex")}"
                        out.add("${o.optInt("Freq")} $pol ${o.optInt("SR")}  •  $sName")
                    }
                }
                onResult(Result.success(out))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getEpgEvents(serviceId: String, onResult: (Result<List<EpgEvent>>) -> Unit) {
        bulkExecutor.execute {
            try {
                val req = "{\"request\":\"5\",\"ProgramId\":\"$serviceId\"}"
                val arr = sendJsonReqSync(req, 350, 2000)
                val obj = arr?.optJSONObject(0)
                val daily = obj?.optJSONArray("daily_epg_list")
                val events = mutableListOf<EpgEvent>()
                if (daily != null) {
                    for (d in 0 until minOf(daily.length(), 7)) {
                        val evs = daily.optJSONObject(d)?.optJSONArray("event_list") ?: continue
                        for (e in 0 until minOf(evs.length(), 30)) {
                            val ev = evs.optJSONObject(e) ?: continue
                            val rawSt = ev.optString("event_start_time", "")
                            val rawEn = ev.optString("event_end_time", "")
                            val st = if (rawSt.length == 4) "${rawSt.substring(0, 2)}:${rawSt.substring(2)}" else rawSt
                            val en = if (rawEn.length == 4) "${rawEn.substring(0, 2)}:${rawEn.substring(2)}" else rawEn
                            val contentArr = ev.optJSONArray("event_content_list")
                            val content = contentArr?.optJSONObject(0)
                            val title = content?.optString("event_title", "")?.trim().orEmpty()
                                .ifEmpty { ev.optString("event_title", ev.optString("event_name", "Program")) }
                            events.add(EpgEvent(d, st, en, title))
                        }
                    }
                }
                onResult(Result.success(events))
            } catch (e: Exception) {
                closeSocket()
                onResult(Result.failure(e))
            }
        }
    }

    fun getEpgText(serviceId: String, onResult: (Result<String>) -> Unit) {
        getEpgEvents(serviceId) { res ->
            onResult(res.map { list ->
                if (list.isEmpty()) "No EPG data for this channel"
                else list.joinToString("\n") { "${it.start}–${it.end}  ${it.title}" }
            })
        }
    }
}
