package com.antigravity.smartremote

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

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
    private val epgCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<EpgEvent>>>()
    private val epgCacheTtlMs = 15 * 60_000L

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
        "VOL_UP" to 35,
        "VOL_DOWN" to 36,
        "LEFT" to 3,
        "RIGHT" to 4,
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
        "OK" to 5,
        "YOUTUBE" to 81
    )

    private fun formatPacket(payload: String): ByteArray = SenatorProtocol.formatPacket(payload)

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
        try {
            s.keepAlive = true
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(targetIp, 20000), 3000)
            val out = s.getOutputStream()
            out.write(formatPacket("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><Command request=\"998\" />"))
            out.flush()
            Thread.sleep(280)
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) {}
            throw e
        }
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
                    if (baos.size() > Reliability.MAX_BINARY_BYTES + SenatorProtocol.FRAME_HEADER_SIZE) {
                        throw java.io.IOException("Receiver reply too large")
                    }
                    lastRead = System.currentTimeMillis()
                    if (expectedTotal < 0 && baos.size() >= SenatorProtocol.FRAME_HEADER_SIZE) {
                        val total = SenatorProtocol.expectedTotal(baos.toByteArray())
                        if (total > 0) expectedTotal = total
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
            // Write-then-rename so an interrupted save cannot truncate the good cache.
            val tmp = java.io.File(cacheFile.parentFile, cacheFile.name + ".tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(cacheFile)) {
                cacheFile.writeText(root.toString())
                tmp.delete()
            }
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

    /** Drains leftover bytes (e.g. the login reply), bounded so a flooding peer cannot
     *  hold ioLock forever. */
    private fun drainLeftover(s: Socket) {
        try {
            val inp = s.getInputStream()
            val drain = ByteArray(1024)
            var drained = 0
            while (inp.available() > 0 && drained < 256 * 1024) {
                val n = inp.read(drain)
                if (n <= 0) break
                drained += n
            }
        } catch (_: Exception) {}
    }

    private fun sendJsonReqSyncLocked(payload: String, idleWaitMs: Long, maxWaitMs: Long): JSONArray? {
        val s = ensureConnected()
        drainLeftover(s)

        val out = s.getOutputStream()
        out.write(formatPacket(payload))
        out.flush()

        val raw = readFramedPacketSync(s, idleWaitMs, maxWaitMs)
        // Only a complete zlib stream counts as a reply; a truncated one is no answer,
        // not a partial success.
        val inflated = Reliability.inflateComplete(raw) ?: return null
        return JSONArray(String(inflated, Charsets.UTF_8))
    }

    /**
     * Whether a reply says the receiver carried the request out.
     *
     * Verified against G-MScreen captures on Senator BLACK AI:
     * - 1001 (rename), 1003 (lock), 1004 (fav), 1005 (move) reply with [{"Command":""}].
     * - 1056 (PIN) replies with [{"Data":"1"}] on match / [{"Data":"0"}] on wrong PIN.
     * - 1009 (stream) replies with [{"success":"1","url":"..."}].
     */
    private fun replySucceeded(arr: JSONArray?): Boolean {
        val obj = arr?.optJSONObject(0) ?: return false
        for (key in arrayOf("success", "Success", "Data")) {
            val v = obj.optString(key, "")
            if (v.isNotEmpty()) return v == "1" || v.equals("true", ignoreCase = true)
        }
        return obj.has("Command")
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

    fun toggleLockChannel(serviceId: String, pin: String, onResult: (Result<Unit>) -> Unit) {
        executor.execute {
            try {
                val pinReq = JSONObject().apply {
                    put("data", pin); put("request", "1056")
                }.toString()
                val pRes = sendJsonReqSync(pinReq, 300, 1200)
                if (pRes == null) {
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not answer the PIN check")))
                    return@execute
                }
                val ok = pRes.optJSONObject(0)?.optString("Data") == "1"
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
                val obj = arr?.optJSONObject(0)
                val ver = obj?.optString("SoftwareVersion", "") ?: ""
                val ch = obj?.optInt("ChannelNum", 0) ?: 0
                if (obj == null || (ver.isEmpty() && ch <= 0)) {
                    // No reply (or an empty one) is a failure, not "Connected": the status
                    // dot is driven by this result.
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not answer")))
                } else {
                    if (ch > 0) cachedTotal = ch
                    onResult(Result.success("v${ver.ifEmpty { "?" }} • $ch channels"))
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
                if (total <= 0 || total > 20_000) {
                    // A request 14 that never answered used to fall through here and report an
                    // empty list as a successful load. An implausible count is rejected too,
                    // so a corrupt reply cannot queue thousands of chunk requests.
                    onResult(Result.failure(Exception("Receiver did not report a channel count")))
                    return@execute
                }

                // 2. Satellites
                val satArr = sendJsonReqSync("{\"request\":\"22\"}", 220, 1200)
                if (satArr == null) {
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not answer the satellite list")))
                    return@execute
                }
                val satMap = mutableMapOf<Int, String>()
                run {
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
                        ?: run {
                            // One retry for transient Wi-Fi jitter before failing the whole load.
                            Thread.sleep(120)
                            sendJsonReqSync(req, 300, 2800)
                        }
                    if (chunk == null) {
                        // A skipped chunk used to be cached as if it were the whole list, and the
                        // short list then became the truth on the next launch.
                        closeSocket()
                        onResult(Result.failure(Exception(
                            "Channel list incomplete: receiver did not answer rows $from-$to")))
                        return@execute
                    }
                    val expectedRows = to - from + 1
                    if (chunk.length() != expectedRows) {
                        // A short chunk is an incomplete list; caching it would overwrite
                        // the good cache with a partial truth.
                        closeSocket()
                        onResult(Result.failure(Exception(
                            "Channel list incomplete: rows $from-$to returned ${chunk.length()} of $expectedRows")))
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
                if (list.size != total) {
                    closeSocket()
                    onResult(Result.failure(Exception(
                        "Channel list incomplete: ${list.size} of $total channels")))
                    return@execute
                }
                // Every chunk answered in full, so this is the whole list and safe to cache.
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

    /**
     * Sends [payload] and returns the validated binary payload, or null when the receiver
     * sent nothing usable: an empty reply, an incomplete GCDH frame, or a truncated zlib
     * stream are failures, never a file.
     */
    private fun sendBinaryReqSync(payload: String, idleWaitMs: Long = 600, maxWaitMs: Long = 3500): ByteArray? =
        synchronized(ioLock) { sendBinaryReqSyncLocked(payload, idleWaitMs, maxWaitMs) }

    private fun sendBinaryReqSyncLocked(payload: String, idleWaitMs: Long, maxWaitMs: Long): ByteArray? {
        val s = ensureConnected()
        drainLeftover(s)
        val out = s.getOutputStream()
        out.write(formatPacket(payload))
        out.flush()
        val raw = readFramedPacketSync(s, idleWaitMs, maxWaitMs)
        return Reliability.extractBinaryPayload(raw)
    }

    fun getScreenshot(onResult: (Result<ByteArray>) -> Unit) {
        executor.execute {
            try {
                val bmp = sendBinaryReqSync("{\"request\":\"10\"}", 600, 3000)
                if (bmp != null && Reliability.isPlausibleImage(bmp)) {
                    onResult(Result.success(bmp))
                } else {
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not return a valid screenshot")))
                }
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
                if (sdx != null && Reliability.isPlausibleBackup(sdx)) {
                    onResult(Result.success(sdx))
                } else {
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not return a valid channel backup")))
                }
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
                if (arr == null) {
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not answer the favourite groups")))
                    return@execute
                }
                val out = mutableListOf<String>()
                run {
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
                val known = listOf("PasswordLock", "InstallationLock", "EditChannelLock", "SettingsLock", "AgeRating", "PowerMode")
                if (o == null || known.none { o.has(it) }) {
                    closeSocket()
                    onResult(Result.failure(Exception("No lock settings")))
                    return@execute
                }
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
                    if (arr == null) closeSocket()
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
                if (o == null || o.length() == 0) {
                    closeSocket()
                    onResult(Result.failure(Exception("No signal info")))
                    return@execute
                }
                val txt = buildString {
                    val keys = o.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        appendLine("$k: ${o.opt(k)}")
                    }
                }.trim()
                onResult(Result.success(txt))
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
                if (arr == null) {
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not answer the transponders")))
                    return@execute
                }
                val out = mutableListOf<String>()
                run {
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
        val cached = epgCache[serviceId]
        if (cached != null && System.currentTimeMillis() - cached.first < epgCacheTtlMs) {
            onResult(Result.success(cached.second))
            return
        }
        bulkExecutor.execute {
            try {
                val req = "{\"request\":\"5\",\"ProgramId\":\"$serviceId\"}"
                val arr = sendJsonReqSync(req, 350, 2000)
                if (arr == null) {
                    // No answer is a failure; an answered empty list is "no EPG".
                    closeSocket()
                    onResult(Result.failure(Exception("Receiver did not answer the EPG request")))
                    return@execute
                }
                val obj = arr.optJSONObject(0)
                val daily = obj?.optJSONArray("daily_epg_list")
                val events = mutableListOf<EpgEvent>()
                if (daily != null) {
                    for (d in 0 until minOf(daily.length(), 7)) {
                        val evs = daily.optJSONObject(d)?.optJSONArray("event_list") ?: continue
                        for (e in 0 until minOf(evs.length(), 30)) {
                            val ev = evs.optJSONObject(e) ?: continue
                            val st = SenatorProtocol.parseEpgTime(ev.optString("event_start_time", ""))
                            val en = SenatorProtocol.parseEpgTime(ev.optString("event_end_time", ""))
                            val contentArr = ev.optJSONArray("event_content_list")
                            val content = contentArr?.optJSONObject(0)
                            val title = content?.optString("event_title", "")?.trim().orEmpty()
                                .ifEmpty { ev.optString("event_title", ev.optString("event_name", "Program")) }
                            events.add(EpgEvent(d, st, en, title))
                        }
                    }
                }
                if (events.isNotEmpty()) epgCache[serviceId] = System.currentTimeMillis() to events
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
