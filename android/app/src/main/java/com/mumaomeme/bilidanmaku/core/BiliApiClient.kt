package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class BiliApiError(
    val endpoint: String,
    val code: Any,
    val apiMessage: String = "",
) : RuntimeException("$endpoint failed: code=$code, message=$apiMessage")

class BiliApiClient(
    cookies: Map<String, String> = emptyMap(),
    val client: OkHttpClient = defaultApiClient(),
) {

    private val userCookies = LinkedHashMap<String, String>(cookies)
    @Volatile
    private var buvid3Val: String = userCookies["buvid3"].orEmpty()
    @Volatile
    private var buvid4Val: String = userCookies["buvid4"].orEmpty()
    @Volatile
    private var mixinKey: String = ""
    @Volatile
    private var wbiFetchedAtMs: Long = 0L
    @Volatile
    private var authUidVal: Long = extractCookieUid()

    private val authMutex = Mutex()

    val videoClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    val authUid: Long get() = authUidVal
    val buvid3: String get() = buvid3Val
    val hasLoginCookie: Boolean get() = !userCookies["SESSDATA"].isNullOrBlank()

    private fun extractCookieUid(): Long {
        return userCookies["DedeUserID"]?.toLongOrNull() ?: 0L
    }

    fun updateCookies(newCookies: Map<String, String>) {
        synchronized(userCookies) {
            userCookies.clear()
            userCookies.putAll(newCookies)
            buvid3Val = userCookies["buvid3"].orEmpty()
            buvid4Val = userCookies["buvid4"].orEmpty()
            authUidVal = extractCookieUid()
            mixinKey = ""
            wbiFetchedAtMs = 0L
        }
    }

    private fun buildCookieHeader(): String {
        val merged = LinkedHashMap<String, String>()
        synchronized(userCookies) {
            merged.putAll(userCookies)
        }
        if (buvid3Val.isNotEmpty() && !merged.containsKey("buvid3")) {
            merged["buvid3"] = buvid3Val
        }
        if (buvid4Val.isNotEmpty() && !merged.containsKey("buvid4")) {
            merged["buvid4"] = buvid4Val
        }
        return ConfigStore.formatCookieHeader(merged)
    }

    private suspend fun requestJson(
        method: String,
        url: String,
        jsonBody: JSONObject? = null,
        includeCookies: Boolean = true,
        referer: String = "https://live.bilibili.com/",
        origin: String = "https://live.bilibili.com",
    ): Pair<JSONObject, List<String>> {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Referer", referer)
            .header("Origin", origin)

        if (includeCookies) {
            val cookieHeader = buildCookieHeader()
            if (cookieHeader.isNotEmpty()) {
                builder.header("Cookie", cookieHeader)
            }
        }

        if (method.equals("POST", ignoreCase = true)) {
            val bodyStr = jsonBody?.toString() ?: "{}"
            builder.post(bodyStr.toRequestBody(JSON_MEDIA_TYPE))
        } else {
            builder.get()
        }

        return client.newCall(builder.build()).executeCancellable { call ->
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $url")
                val text = resp.body?.string() ?: "{}"
                Pair(JSONObject(text), resp.headers("Set-Cookie"))
            }
        }
    }

    suspend fun ensureBuvid(forceRefresh: Boolean = false): String {
        val existing = synchronized(userCookies) { userCookies["buvid3"].orEmpty() }
        if (existing.isNotEmpty() && !forceRefresh) {
            buvid3Val = existing
            return existing
        }
        if (buvid3Val.isNotEmpty() && !forceRefresh) {
            return buvid3Val
        }

        val (payload, _) = requestJson(
            "GET",
            "https://api.bilibili.com/x/frontend/finger/spi",
            includeCookies = false,
        )
        if (payload.optInt("code", -1) != 0) {
            throw BiliApiError("finger/spi", payload.opt("code") ?: -1, payload.optString("message", ""))
        }
        val data = payload.optJSONObject("data") ?: JSONObject()
        val b3 = data.optString("b_3", "")
        val b4 = data.optString("b_4", "")
        if (b3.isEmpty()) {
            throw BiliApiError("finger/spi", -1, "Missing b_3 in response")
        }
        buvid3Val = b3
        if (b4.isNotEmpty()) {
            buvid4Val = b4
        }
        return b3
    }

    suspend fun ensureWbi(forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (mixinKey.isNotEmpty() && !forceRefresh && (now - wbiFetchedAtMs) < 6L * 3600_000L) {
            return mixinKey
        }
        return authMutex.withLock {
            val innerNow = System.currentTimeMillis()
            if (mixinKey.isNotEmpty() && !forceRefresh && (innerNow - wbiFetchedAtMs) < 6L * 3600_000L) {
                return mixinKey
            }
            ensureBuvid(forceRefresh = forceRefresh)
            val (payload, _) = requestJson(
                "GET",
                "https://api.bilibili.com/x/web-interface/nav",
                includeCookies = true,
            )
            val data = payload.optJSONObject("data") ?: JSONObject()
            val wbiImg = data.optJSONObject("wbi_img") ?: JSONObject()
            val imgUrl = wbiImg.optString("img_url", "")
            val subUrl = wbiImg.optString("sub_url", "")
            if (imgUrl.isEmpty() || subUrl.isEmpty()) {
                throw BiliApiError("web-interface/nav", payload.opt("code") ?: -1, payload.optString("message", ""))
            }
            mixinKey = computeMixinKey(imgUrl, subUrl)
            wbiFetchedAtMs = System.currentTimeMillis()
            if (payload.optInt("code", -1) == 0 && data.optBoolean("isLogin", false) && data.optLong("mid", 0L) > 0L) {
                authUidVal = data.optLong("mid")
            } else if (!hasLoginCookie) {
                authUidVal = 0L
            } else if (authUidVal == 0L) {
                authUidVal = extractCookieUid()
            }
            mixinKey
        }
    }

    suspend fun roomInit(roomId: Int): JSONObject {
        val (payload, _) = requestJson(
            "GET",
            "https://api.live.bilibili.com/room/v1/Room/room_init?id=$roomId",
            includeCookies = true,
        )
        if (payload.optInt("code", -1) != 0) {
            throw BiliApiError("room_init", payload.opt("code") ?: -1, payload.optString("message", ""))
        }
        return payload.optJSONObject("data") ?: JSONObject()
    }

    suspend fun getRoomInfo(roomId: Int): JSONObject {
        val (payload, _) = requestJson(
            "GET",
            "https://api.live.bilibili.com/room/v1/Room/get_info?room_id=$roomId",
            includeCookies = true,
        )
        if (payload.optInt("code", -1) != 0) {
            throw BiliApiError("Room/get_info", payload.opt("code") ?: -1, payload.optString("message", ""))
        }
        return payload.optJSONObject("data") ?: JSONObject()
    }

    suspend fun getAnchorName(uid: Long): String {
        val (payload, _) = requestJson(
            "GET",
            "https://api.live.bilibili.com/live_user/v1/Master/info?uid=$uid",
            includeCookies = true,
        )
        if (payload.optInt("code", -1) != 0) {
            throw BiliApiError("Master/info", payload.opt("code") ?: -1, payload.optString("message", ""))
        }
        val info = payload.optJSONObject("data")?.optJSONObject("info")
        return info?.optString("uname", "").orEmpty()
    }

    suspend fun getRoomStatus(roomId: Int, fallbackUname: String = ""): RoomStatus {
        val data = getRoomInfo(roomId)
        val realRoomId = data.optInt("room_id", roomId).takeIf { it > 0 } ?: roomId
        val uid = data.optLong("uid", 0L)
        val liveStatus = data.optInt("live_status", -1)
        if (liveStatus !in 0..2) throw IOException("房间 $roomId 缺少有效直播状态")
        var uname = fallbackUname
        if (uname.isBlank() && uid > 0L) {
            uname = try {
                getAnchorName(uid)
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
                ""
            }
        }
        return RoomStatus(
            roomId = realRoomId,
            uid = uid,
            userName = uname.ifBlank { (if (uid > 0L) uid else realRoomId).toString() },
            title = data.optString("title", ""),
            area = data.optString("area_name", ""),
            parentArea = data.optString("parent_area_name", ""),
            liveStatus = liveStatus,
            liveStartTimeMs = parseLiveTime(data.opt("live_time")),
        )
    }

    suspend fun getStatusByUids(uids: List<Long>): Map<Long, RoomStatus> {
        val cleanUids = uids.filter { it > 0L }.distinct()
        if (cleanUids.isEmpty()) return emptyMap()
        val body = buildUidsRequestBody(cleanUids)
        val (payload, _) = requestJson(
            "POST",
            "https://api.live.bilibili.com/room/v1/Room/get_status_info_by_uids",
            jsonBody = body,
            includeCookies = true,
        )
        if (payload.optInt("code", -1) != 0) {
            throw BiliApiError(
                "get_status_info_by_uids",
                payload.opt("code") ?: -1,
                payload.optString("message", ""),
            )
        }
        val rawMap = payload.optJSONObject("data") ?: return emptyMap()
        val requestedUids = cleanUids.toSet()
        val result = LinkedHashMap<Long, RoomStatus>()
        val keys = rawMap.keys()
        while (keys.hasNext()) {
            val uidKey = keys.next()
            val info = rawMap.optJSONObject(uidKey) ?: continue
            val uid = info.optLong("uid", uidKey.toLongOrNull() ?: 0L)
            val liveStatus = info.optInt("live_status", -1)
            val roomId = info.optInt("room_id", 0)
            if (uid !in requestedUids || roomId <= 0 || liveStatus !in 0..2) continue
            result[uid] = RoomStatus(
                roomId = roomId,
                uid = uid,
                userName = info.optString("uname", uid.toString()),
                title = info.optString("title", ""),
                area = info.optString("area_v2_name", "").ifEmpty { info.optString("area_name", "") },
                parentArea = info.optString("area_v2_parent_name", ""),
                liveStatus = liveStatus,
                liveStartTimeMs = parseLiveTime(info.opt("live_time")),
            )
        }
        return result
    }

    private suspend fun getDanmuConfFallback(roomId: Int): DanmuInfo {
        val (payload, _) = requestJson(
            "GET",
            "https://api.live.bilibili.com/room/v1/Danmu/getConf?room_id=$roomId",
            includeCookies = true,
        )
        val code = payload.optInt("code", -1)
        if (code != 0) {
            throw BiliApiError("Danmu/getConf", code, payload.optString("message", ""))
        }
        val data = payload.optJSONObject("data") ?: JSONObject()
        val info = parseDanmuInfoData(data, listKey = "host_server_list", fallbackWssPort = 443)
        if (info.token.isEmpty()) {
            throw BiliApiError("Danmu/getConf", -1, "Missing token in getConf fallback response")
        }
        return info
    }

    suspend fun getDanmuInfo(roomId: Int): DanmuInfo {
        var lastErr: BiliApiError? = null
        for (attempt in 0 until 2) {
            val key = ensureWbi(forceRefresh = attempt > 0)
            val qs = signWbi(mapOf("id" to roomId, "type" to 0, "web_location" to "444.8"), key)
            val url = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?$qs"
            val (payload, _) = requestJson("GET", url, includeCookies = true)
            val code = payload.optInt("code", -1)
            if (code == 0) {
                val data = payload.optJSONObject("data") ?: JSONObject()
                return parseDanmuInfoData(data, listKey = "host_list", fallbackWssPort = 2245)
            }
            lastErr = BiliApiError("getDanmuInfo", code, payload.optString("message", ""))
            if ((code == -352 || code == -403) && attempt == 0) {
                continue
            }
            break
        }
        if (lastErr != null && (lastErr.code == -352 || lastErr.code == -403)) {
            val fallback = runCatching { getDanmuConfFallback(roomId) }.getOrNull()
            if (fallback != null) {
                return fallback
            }
        }
        throw lastErr ?: BiliApiError("getDanmuInfo", -1, "Unknown error")
    }

    suspend fun getPopularLiveRooms(limit: Int = 10): List<Pair<Int, String>> {
        ensureBuvid()
        val results = mutableListOf<Triple<Int, String, Int>>()
        val seen = HashSet<Int>()
        val (payload, _) = requestJson(
            "GET",
            "https://api.live.bilibili.com/xlive/web-interface/v1/webMain/getList?platform=web",
            includeCookies = true,
        )
        if (payload.optInt("code", -1) == 0) {
            val data = payload.optJSONObject("data") ?: JSONObject()
            for (bucket in listOf("recommend_room_list", "ranking_list")) {
                val arr = data.optJSONArray(bucket) ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val rid = item.optInt("roomid", 0)
                    if (rid > 0 && seen.add(rid)) {
                        results.add(
                            Triple(
                                rid,
                                item.optString("uname", rid.toString()),
                                item.optInt("online", 0),
                            )
                        )
                    }
                }
            }
        }
        if (results.isEmpty()) {
            val (rec, _) = requestJson(
                "GET",
                "https://api.live.bilibili.com/room/v1/room/get_user_recommend?page=1&page_size=${limit.coerceAtLeast(1)}",
                includeCookies = true,
            )
            if (rec.optInt("code", -1) == 0) {
                val arr = rec.optJSONArray("data")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val rid = item.optInt("roomid", 0)
                        if (rid > 0 && seen.add(rid)) {
                            results.add(
                                Triple(
                                    rid,
                                    item.optString("uname", rid.toString()),
                                    item.optInt("online", 0),
                                )
                            )
                        }
                    }
                }
            }
        }
        return results
            .sortedByDescending { it.third }
            .take(limit)
            .map { it.first to it.second }
    }

    suspend fun getRoomPlayInfo(roomId: Int, qn: Int = 10000, preferAvc: Boolean = true): VideoPlayInfo? {
        val (payload, _) = requestJson(
            "GET",
            "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
                "?room_id=$roomId&protocol=0,1&format=0,1,2&codec=0,1&qn=$qn&platform=web&ptype=8&dolby=5&panorama=1",
            includeCookies = true,
            referer = "https://live.bilibili.com/$roomId",
        )
        val code = payload.optInt("code", -1)
        if (code != 0) throw BiliApiError("getRoomPlayInfo", code, payload.optString("message"))
        return payload.optJSONObject("data")?.let { parseRoomPlayInfo(it, roomId, preferAvc) }
    }

    fun newVideoStreamCall(url: String, roomId: Int): Call = videoClient.newCall(
        Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Referer", "https://live.bilibili.com/$roomId")
            .header("Origin", "https://live.bilibili.com")
            .build()
    )

    fun openWebSocket(url: String, listener: WebSocketListener): WebSocket {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Origin", "https://live.bilibili.com")
            .build()
        return client.newWebSocket(req, listener)
    }

    // --- Official Web QR Code Login ---

    suspend fun generateQrCode(): QrGenerateResult {
        var b3 = ""
        var b4 = ""
        runCatching {
            val (spi, _) = requestJson(
                "GET",
                "https://api.bilibili.com/x/frontend/finger/spi",
                includeCookies = false,
                referer = "https://www.bilibili.com/",
                origin = "https://www.bilibili.com",
            )
            if (spi.optInt("code", -1) == 0) {
                val d = spi.optJSONObject("data")
                b3 = d?.optString("b_3", "").orEmpty()
                b4 = d?.optString("b_4", "").orEmpty()
            }
        }
        val (gen, _) = requestJson(
            "GET",
            "https://passport.bilibili.com/x/passport-login/web/qrcode/generate",
            includeCookies = false,
            referer = "https://www.bilibili.com/",
            origin = "https://www.bilibili.com",
        )
        if (gen.optInt("code", -1) != 0) {
            throw BiliApiError("qrcode/generate", gen.opt("code") ?: -1, gen.optString("message", ""))
        }
        val data = gen.optJSONObject("data") ?: JSONObject()
        val qrUrl = data.optString("url", "")
        val qrKey = data.optString("qrcode_key", "")
        if (qrUrl.isEmpty() || qrKey.isEmpty()) {
            throw BiliApiError("qrcode/generate", -1, "Missing url or qrcode_key")
        }
        return QrGenerateResult(qrUrl = qrUrl, qrcodeKey = qrKey, buvid3 = b3, buvid4 = b4)
    }

    suspend fun pollQrCode(session: QrGenerateResult): QrPollResult {
        val encodedKey = percentEncodeRfc3986(session.qrcodeKey)
        val (payload, setCookies) = requestJson(
            "GET",
            "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=$encodedKey",
            includeCookies = false,
            referer = "https://www.bilibili.com/",
            origin = "https://www.bilibili.com",
        )
        if (payload.optInt("code", -1) != 0) {
            throw BiliApiError("qrcode/poll", payload.opt("code") ?: -1, payload.optString("message", ""))
        }
        val data = payload.optJSONObject("data") ?: JSONObject()
        val scanCode = data.optInt("code", -1)
        val message = data.optString("message", "")
        if (scanCode != 0) {
            return QrPollResult(code = scanCode, message = message)
        }
        val redirectUrl = data.optString("url", "")
        var cookies = extractLoginCookies(setCookies, redirectUrl, session.buvid3, session.buvid4)
        if (cookies["SESSDATA"].isNullOrBlank() && isTrustedLoginRedirectUrl(redirectUrl)) {
            val extraSetCookies = runCatching { fetchLoginRedirectSetCookies(redirectUrl) }.getOrDefault(emptyList())
            if (extraSetCookies.isNotEmpty()) {
                cookies = extractLoginCookies(setCookies + extraSetCookies, redirectUrl, session.buvid3, session.buvid4)
            }
        }
        return QrPollResult(code = 0, message = message, cookies = cookies)
    }

    private suspend fun fetchLoginRedirectSetCookies(url: String): List<String> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Referer", "https://passport.bilibili.com/")
            .get()
            .build()
        return client.newCall(req).executeCancellable { call ->
            call.execute().use { resp ->
                val hops = ArrayList<okhttp3.Response>()
                var cur: okhttp3.Response? = resp
                while (cur != null) {
                    hops.add(cur)
                    cur = cur.priorResponse
                }
                hops.asReversed().flatMap { it.headers("Set-Cookie") }
            }
        }
    }

    suspend fun verifyCookieNav(cookies: Map<String, String>): CookieVerifyResult {
        val keys = cookies.keys.toList()
        if (cookies["SESSDATA"].isNullOrBlank()) {
            return CookieVerifyResult(
                configured = false,
                verified = false,
                isLogin = false,
                uname = "",
                mid = 0L,
                message = "未配置 Cookie（匿名模式可用，观众用户名脱敏）",
                cookieKeys = keys,
            )
        }
        val cookieHeader = ConfigStore.formatCookieHeader(cookies)
        val (payload, _) = withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/web-interface/nav")
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Referer", "https://www.bilibili.com/")
                .header("Origin", "https://www.bilibili.com")
                .header("Cookie", cookieHeader)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                Pair(JSONObject(resp.body?.string() ?: "{}"), resp.headers("Set-Cookie"))
            }
        }
        val code = payload.optInt("code", -1)
        val data = payload.optJSONObject("data") ?: JSONObject()
        val isLogin = code == 0 && data.optBoolean("isLogin", false)
        return CookieVerifyResult(
            configured = true,
            verified = true,
            isLogin = isLogin,
            uname = data.optString("uname", ""),
            mid = data.optLong("mid", 0L),
            message = if (isLogin) "登录凭证有效" else payload.optString("message", "Cookie 已失效或未登录"),
            cookieKeys = keys,
        )
    }

    fun close() {
        for (httpClient in listOf(client, videoClient)) {
            httpClient.dispatcher.cancelAll()
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun parseRoomPlayInfo(data: JSONObject, roomId: Int, preferAvc: Boolean = true): VideoPlayInfo? {
            val streams = data.optJSONObject("playurl_info")?.optJSONObject("playurl")
                ?.optJSONArray("stream") ?: return null
            val candidates = mutableListOf<VideoPlayInfo>()
            for (i in 0 until streams.length()) {
                val stream = streams.optJSONObject(i) ?: continue
                if (stream.optString("protocol_name") != "http_stream") continue
                val formats = stream.optJSONArray("format") ?: continue
                for (j in 0 until formats.length()) {
                    val format = formats.optJSONObject(j) ?: continue
                    if (format.optString("format_name") != "flv") continue
                    val codecs = format.optJSONArray("codec") ?: continue
                    for (k in 0 until codecs.length()) {
                        val codec = codecs.optJSONObject(k) ?: continue
                        val name = codec.optString("codec_name")
                        if (name != "avc" && name != "hevc") continue
                        val base = codec.optString("base_url").takeIf { it.startsWith("/") } ?: continue
                        val urlInfo = codec.optJSONArray("url_info") ?: continue
                        val urls = LinkedHashSet<String>()
                        for (n in 0 until urlInfo.length()) {
                            val entry = urlInfo.optJSONObject(n) ?: continue
                            val host = entry.optString("host")
                            if (host.toHttpUrlOrNull() == null) continue
                            val parsed = (host + base + entry.optString("extra")).toHttpUrlOrNull() ?: continue
                            if (parsed.username.isEmpty() && parsed.password.isEmpty()) urls.add(parsed.toString())
                        }
                        if (urls.isEmpty()) continue
                        val accepted = codec.optJSONArray("accept_qn")
                        val qualities = if (accepted == null) emptyList() else
                            (0 until accepted.length()).map { accepted.optInt(it) }.filter { it > 0 }.distinct()
                        candidates.add(VideoPlayInfo(roomId, codec.optInt("current_qn"), qualities, name, urls.toList()))
                    }
                }
            }
            val preferred = if (preferAvc) "avc" else "hevc"
            val selected = candidates.firstOrNull { it.codecName == preferred } ?: candidates.firstOrNull()
                ?: return null
            return selected.copy(
                urls = candidates.filter { it.codecName == selected.codecName && it.currentQn == selected.currentQn }
                    .flatMap { it.urls }.distinct(),
            )
        }

        fun buildUidsRequestBody(uids: List<Long>): JSONObject {
            val arr = JSONArray()
            for (uid in uids.filter { it > 0L }.distinct()) {
                arr.put(uid)
            }
            return JSONObject().put("uids", arr)
        }

        fun parseDanmuInfoData(
            data: JSONObject,
            listKey: String = "host_list",
            fallbackWssPort: Int = 2245,
        ): DanmuInfo {
            val token = data.optString("token", "")
            val altKey = if (listKey == "host_list") "host_server_list" else "host_list"
            val hostList = data.optJSONArray(listKey) ?: data.optJSONArray(altKey)
            val hosts = mutableListOf<DanmuHost>()
            val seen = HashSet<Pair<String, Int>>()
            if (hostList != null) {
                for (i in 0 until hostList.length()) {
                    val item = hostList.optJSONObject(i) ?: continue
                    val hostName = item.optString("host", "").trim()
                    if (hostName.isNotEmpty()) {
                        val wssPort = item.optInt("wss_port", fallbackWssPort)
                        if (seen.add(hostName to wssPort)) {
                            hosts.add(
                                DanmuHost(
                                    host = hostName,
                                    port = item.optInt("port", 2243),
                                    wssPort = wssPort,
                                    wsPort = item.optInt("ws_port", 2244),
                                )
                            )
                        }
                    }
                }
            }
            if (hosts.none { it.host == "broadcastlv.chat.bilibili.com" }) {
                hosts.add(
                    DanmuHost(
                        host = "broadcastlv.chat.bilibili.com",
                        port = 2243,
                        wssPort = fallbackWssPort,
                        wsPort = 2244,
                    )
                )
            }
            return DanmuInfo(token = token, hosts = hosts)
        }

        internal fun defaultApiClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val CST_TZ = TimeZone.getTimeZone("GMT+08:00")

        private val MIXIN_KEY_ENC_TAB = intArrayOf(
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
            33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40,
            61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11,
            36, 20, 34, 44, 52
        )

        private val COOKIE_KEY_ORDER = listOf(
            "SESSDATA",
            "bili_jct",
            "DedeUserID",
            "DedeUserID__ckMd5",
            "sid",
            "buvid3",
            "buvid4",
        )

        fun computeMixinKey(imgUrl: String, subUrl: String): String {
            val imgKey = imgUrl.substringAfterLast('/').substringBefore('.')
            val subKey = subUrl.substringAfterLast('/').substringBefore('.')
            val orig = imgKey + subKey
            require(orig.length >= 64) { "Invalid WBI key lengths from nav endpoint" }
            val sb = StringBuilder(32)
            for (i in 0 until 32) {
                sb.append(orig[MIXIN_KEY_ENC_TAB[i]])
            }
            return sb.toString()
        }

        /** RFC 3986 percent-encoding matching Python urllib.parse.quote (spaces -> %20, unreserved untouched). */
        fun percentEncodeRfc3986(value: String): String {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'A'.code..'Z'.code) ||
                    (c in 'a'.code..'z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                if (unreserved) {
                    sb.append(c.toChar())
                } else {
                    sb.append('%')
                    sb.append("0123456789ABCDEF"[c ushr 4])
                    sb.append("0123456789ABCDEF"[c and 0x0F])
                }
            }
            return sb.toString()
        }

        fun signWbi(params: Map<String, Any?>, mixinKey: String, wtsOverride: Long? = null): String {
            val signed = sortedMapOf<String, String>()
            for ((k, v) in params) {
                if (v == null) continue
                val cleaned = v.toString().filter { it !in "!'()*" }
                signed[k] = cleaned
            }
            val wts = wtsOverride ?: (System.currentTimeMillis() / 1000L)
            signed["wts"] = wts.toString()
            val qs = signed.entries.joinToString("&") { (k, v) ->
                "${percentEncodeRfc3986(k)}=${percentEncodeRfc3986(v)}"
            }
            val md5Hex = md5Hex(qs + mixinKey)
            return "$qs&w_rid=$md5Hex"
        }

        private fun md5Hex(input: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append("0123456789abcdef"[v ushr 4])
                sb.append("0123456789abcdef"[v and 0x0F])
            }
            return sb.toString()
        }

        fun parseLiveTime(value: Any?): Long? {
            if (value == null || value === JSONObject.NULL) return null
            if (value is Number) {
                val d = value.toDouble()
                return if (d > 1_000_000_000.0) {
                    if (d > 10_000_000_000.0) d.toLong() else (d * 1000.0).toLong()
                } else null
            }
            val text = value.toString().trim()
            if (text.isEmpty() || text.startsWith("0000-00-00")) return null
            text.toLongOrNull()?.let { num ->
                return when {
                    num > 10_000_000_000L -> num
                    num > 1_000_000_000L -> num * 1000L
                    else -> null
                }
            }
            return try {
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                    timeZone = CST_TZ
                    isLenient = false
                }
                fmt.parse(text)?.time
            } catch (_: Exception) {
                null
            }
        }

        fun extractLoginCookies(
            setCookieHeaders: List<String>,
            redirectUrl: String,
            buvid3: String = "",
            buvid4: String = "",
        ): LinkedHashMap<String, String> {
            val raw = LinkedHashMap<String, String>()
            for (header in setCookieHeaders) {
                val firstPart = header.substringBefore(';').trim()
                val eq = firstPart.indexOf('=')
                if (eq > 0) {
                    val k = firstPart.substring(0, eq).trim()
                    val v = firstPart.substring(eq + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) {
                        raw[k] = v
                    }
                }
            }
            if (redirectUrl.isNotBlank()) {
                runCatching {
                    val query = URI(redirectUrl).rawQuery.orEmpty()
                    for (pair in query.split('&')) {
                        val eq = pair.indexOf('=')
                        if (eq > 0) {
                            val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                            val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                            if (k in COOKIE_KEY_ORDER && !raw.containsKey(k) && v.isNotBlank()) {
                                raw[k] = v
                            }
                        }
                    }
                }
            }
            if (buvid3.isNotBlank() && !raw.containsKey("buvid3")) raw["buvid3"] = buvid3
            if (buvid4.isNotBlank() && !raw.containsKey("buvid4")) raw["buvid4"] = buvid4

            val ordered = LinkedHashMap<String, String>()
            for (k in COOKIE_KEY_ORDER) {
                raw[k]?.let { if (it.isNotBlank()) ordered[k] = it }
            }
            for ((k, v) in raw) {
                if (!ordered.containsKey(k) && v.isNotBlank()) {
                    ordered[k] = v
                }
            }
            return ordered
        }

        fun isTrustedLoginRedirectUrl(rawUrl: String): Boolean {
            val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
            if (!parsed.scheme.equals("https", ignoreCase = true)) return false
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
            val host = parsed.host.lowercase(Locale.US)
            return host == "bilibili.com" ||
                host == "biligame.com" ||
                host.endsWith(".bilibili.com") ||
                host.endsWith(".biligame.com")
        }
    }
}

/** Cancel the socket as soon as the waiter is cancelled, before the scope joins the blocking IO. */
internal suspend fun <T> Call.executeCancellable(block: (Call) -> T): T = coroutineScope {
    val call = this@executeCancellable
    val result = async(Dispatchers.IO) { block(call) }
    try {
        result.await()
    } finally {
        call.cancel()
    }
}
