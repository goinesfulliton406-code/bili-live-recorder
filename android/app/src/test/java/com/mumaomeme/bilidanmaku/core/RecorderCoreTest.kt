package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol as HttpProtocol
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.Deflater
import javax.xml.parsers.DocumentBuilderFactory

class RecorderCoreTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder.builder().assureDeletion().build()

    @Test
    fun wbiMatchesPythonVector() {
        val img = "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png"
        val sub = "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
        val mk = BiliApiClient.computeMixinKey(img, sub)
        assertEquals("ea1db124af3c7062474693fa704f4ff8", mk)

        val qs = BiliApiClient.signWbi(
            mapOf("id" to 1967212929, "type" to 0, "note" to "a b!"),
            mk,
            wtsOverride = 1733333333L,
        )
        assertEquals("id=1967212929&note=a%20b&type=0&wts=1733333333&w_rid=a142f4cc7551e65bf9f52b55f4a248dc", qs)
    }

    @Test
    fun protocolUnpacksJsonZlibBrotliAndAuthPiggyback() {
        val innerJson = JSONObject().put("cmd", "DANMU_MSG").put("info", JSONArray().put(JSONArray()).put("zlib hi").put(JSONArray()))
        val innerPkt = Protocol.packPacket(innerJson.toString().toByteArray(StandardCharsets.UTF_8), Protocol.OP_SEND_MSG_REPLY, Protocol.PROTO_JSON)

        val deflater = Deflater()
        deflater.setInput(innerPkt)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            out.write(buf, 0, deflater.deflate(buf))
        }
        deflater.end()
        val zlibOuter = Protocol.packPacket(out.toByteArray(), Protocol.OP_SEND_MSG_REPLY, Protocol.PROTO_ZLIB)
        val zlibPackets = Protocol.unpackPackets(zlibOuter)
        assertEquals(1, zlibPackets.size)
        assertTrue(zlibPackets[0] is WsPacket.Command)
        assertEquals("zlib hi", (zlibPackets[0] as WsPacket.Command).payload.getJSONArray("info").getString(1))

        // Real Brotli packet from Python brotli.compress
        val brotliBytes = Base64.getDecoder().decode(
            "AAAAiQAQAAMAAAAFAAAAAQs6gAAAAHUAEAAAAAAABQAAAAF7ImNtZCI6ICJEQU5NVV9NU0ciLCAiaW5mbyI6IFtbMCwgMSwgMjUsIDE2Nzc3MjE1LCAxNzMzMzMzMzQwMDAwXSwgImhlbGxvIGJyb3RsaSIsIFsxMjMsICLop4LkvJdBIl1dfQM="
        )
        val brotliPackets = Protocol.unpackPackets(brotliBytes)
        assertEquals(1, brotliPackets.size)
        val brotliCmd = brotliPackets[0] as WsPacket.Command
        assertEquals("hello brotli", brotliCmd.payload.getJSONArray("info").getString(1))

        // Auth piggyback frame: AuthReply + Command concatenated
        val authPkt = Protocol.packPacket("""{"code":0}""".toByteArray(), Protocol.OP_AUTH_REPLY, Protocol.PROTO_JSON)
        val combined = authPkt + zlibOuter
        val all = Protocol.unpackPackets(combined)
        assertEquals(2, all.size)
        assertTrue(all[0] is WsPacket.AuthReply)
        assertEquals(0, (all[0] as WsPacket.AuthReply).code)
        assertTrue(all[1] is WsPacket.Command)
    }

    @Test
    fun parserFormatsEmotesEscapesAndIsolatesMalformedEvents() {
        val emotePayload = JSONObject(
            """
            {
              "cmd": "DANMU_MSG:4:0:2:2:2:0",
              "info": [
                [0, 1, 25, 16777215, 1733333340123, 99, 0, "", 0, 0, 0, "", 0, {"url": "http://i0.hdslb.com/bfs/live/test_emote.png"}],
                "哈哈<script>&\u0007\n",
                [1848752274, "沐毛\"粉丝'&<1>"]
              ]
            }
            """.trimIndent()
        )
        val ev = DanmakuParser.parseLiveCommand(emotePayload) as ParsedEvent.Danmaku
        assertEquals("[https://i0.hdslb.com/bfs/live/test_emote.png]", ev.body)
        val xmlLine = ev.toXmlLine(1733333330000L)
        assertTrue(xmlLine.contains("p=\"10.123,1,25,16777215,1733333340123,0,,-1\""))
        assertTrue(xmlLine.contains("&quot;粉丝&apos;&amp;&lt;1&gt;"))

        // Malformed payload should safely return null without throwing
        val bad = JSONObject("""{"cmd": "DANMU_MSG", "info": "not_an_array"}""")
        assertEquals(null, DanmakuParser.parseLiveCommand(bad))

        // Timestamp normalization handles both seconds and milliseconds for SC and Gift
        assertEquals(1733333340000L, DanmakuParser.normalizeTimestampMs(1733333340))
        assertEquals(1733333340123L, DanmakuParser.normalizeTimestampMs(1733333340123L))
    }

    @Test
    fun utf8FilenameFitsAndroidByteLimit() {
        val longAnchor = "沐毛Meme超级长主播名称测试".repeat(4)
        val longTitle = "今天也是打瓦和做饭的一天啊超长直播间标题测试O..o".repeat(5)
        val name = DanmakuParser.buildXmlFilename(longAnchor, 1848752274L, 1733333330000L, longTitle)
        assertTrue(name.endsWith(".xml"))
        assertTrue(name.toByteArray(StandardCharsets.UTF_8).size + "_99.xml.assembling".length <= 245)
        // Verify valid UTF-8 roundtrip (no split surrogate/multi-byte)
        assertEquals(name, String(name.toByteArray(StandardCharsets.UTF_8), StandardCharsets.UTF_8))
    }

    @Test
    fun writerCalibratesProvisionalStartFlushesEvery2sAndRecoversTruncatedTail() = runBlocking {
        val outDir = tempFolder.newFolder("out")
        val provisionalStart = 1733333390000L
        val realStart = 1733333330000L // 60s earlier

        val writer = XmlSessionWriter.openOrResume(
            outputDir = outDir,
            roomId = 1967212929,
            uid = 1848752274L,
            userName = "沐毛Meme",
            roomTitle = "测试<title>&O..o",
            area = "APEX",
            parentArea = "网游",
            liveStartMs = provisionalStart,
            liveStartProvisional = true,
            flushIntervalMs = 200L,
        )

        writer.writeEvent(
            ParsedEvent.Danmaku(
                tsMs = realStart + 45_500L,
                color = 16777215,
                uid = "1001",
                user = "Alice<1>",
                body = "hello & <world>",
                dedupKey = "k1",
            )
        )
        writer.writeEvent(
            ParsedEvent.SuperChat(
                scId = "sc100",
                tsMs = realStart + 70_250L,
                uid = "1002",
                user = "Bob",
                price = "30",
                message = "加油",
            )
        )
        // Duplicate SC (like SUPER_CHAT_MESSAGE_JPN) should dedup
        assertFalse(
            writer.writeEvent(
                ParsedEvent.SuperChat(
                    scId = "sc100",
                    tsMs = realStart + 70_250L,
                    uid = "1002",
                    user = "Bob",
                    price = "30",
                    message = "加油",
                )
            )
        )

        // Wait for independent flush ticker without calling flushEvents manually
        delay(450L)
        val stagingFile = File(File(outDir, XmlSessionWriter.STAGING_DIR_NAME), "${writer.meta.sessionKey}.events.jsonl")
        assertTrue(stagingFile.length() > 0L)

        // Calibrate start time before finalize
        assertTrue(writer.calibrateLiveStartTime(realStart))
        val xmlFile = writer.finalizeSession(realStart + 120_000L)
        assertTrue(xmlFile.isFile)
        val xmlText = xmlFile.readText(StandardCharsets.UTF_8)
        assertTrue(xmlText.contains("p=\"45.500,1,25,16777215,"))
        assertTrue(xmlText.contains("<sc ts=\"70.250\""))

        // Parse via strict DOM XML parser
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        assertEquals("i", doc.documentElement.tagName)
        assertEquals(1, doc.getElementsByTagName("d").length)
        assertEquals(1, doc.getElementsByTagName("sc").length)

        // Test crash recovery with truncated tail JSONL + statusQuerySucceeded=false guard
        val crashDir = tempFolder.newFolder("crash")
        val staging = File(crashDir, XmlSessionWriter.STAGING_DIR_NAME).apply { mkdirs() }
        val key = XmlSessionWriter.makeSessionKey(1967212929, realStart)
        val meta = SessionMetadata(
            sessionKey = key,
            userName = "沐毛Meme",
            uid = 1848752274L,
            roomId = 1967212929,
            roomTitle = "异常中断测试",
            area = "网游",
            parentArea = "网游",
            liveStartTimeMs = realStart,
            broadcastStartProvisional = false,
            recordStartTimeMs = realStart,
            lastEventTimeMs = realStart + 10_000L,
            danmakuCount = 1,
        )
        File(staging, "$key.meta.json").writeText(meta.toJson().toString(2), StandardCharsets.UTF_8)
        File(staging, "$key.events.jsonl").writeText(
            """{"t":"d","ts_ms":${realStart + 5000},"color":16777215,"uid":"1","user":"u","body":"ok","dedup":"d1"}""" + "\n" +
                """{"t":"d","ts_ms":12345,"broken_truncated""",
            StandardCharsets.UTF_8,
        )
        // Must defer if initial status query failed!
        assertEquals(0, XmlSessionWriter.recoverOrphanedSessions(crashDir, statusQuerySucceeded = false).size)
        // Must recover cleanly and ignore broken trailing line when statusQuerySucceeded=true
        val recovered = XmlSessionWriter.recoverOrphanedSessions(crashDir, statusQuerySucceeded = true)
        assertEquals(1, recovered.size)
        val recDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(recovered[0])
        assertEquals(1, recDoc.getElementsByTagName("d").length)
    }

    @Test
    fun configStoreMigratesWakeLockDefaultAndPersistsDesiredRunning() {
        val freshDir = tempFolder.newFolder("cfg_fresh")
        val freshStore = ConfigStore(freshDir)
        assertTrue(freshStore.loadConfig().wakeLockWhileWaiting)
        assertFalse(freshStore.isDesiredRunning())
        freshStore.setDesiredRunning(true)
        assertTrue(freshStore.isDesiredRunning())
        freshStore.setDesiredRunning(false)
        assertFalse(freshStore.isDesiredRunning())

        // Legacy v1 config without config_version should migrate wakeLockWhileWaiting -> true and stamp config_version=2
        val legacyDir = tempFolder.newFolder("cfg_legacy")
        File(legacyDir, "config.json").writeText(
            """
            {
              "rooms": [
                {"room_id": 1967212929, "uid": 1848752274, "alias": "沐毛Meme", "enabled": true}
              ],
              "wake_lock_while_waiting": false
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val legacyStore = ConfigStore(legacyDir)
        val migrated = legacyStore.loadConfig()
        assertTrue(migrated.wakeLockWhileWaiting)
        val savedJson = JSONObject(File(legacyDir, "config.json").readText(StandardCharsets.UTF_8))
        assertEquals(ConfigStore.CURRENT_CONFIG_VERSION, savedJson.getInt("config_version"))

        // Explicit v2 opt-out must stay false across reloads
        legacyStore.saveConfig(migrated.copy(wakeLockWhileWaiting = false))
        assertFalse(legacyStore.loadConfig().wakeLockWhileWaiting)
    }

    @Test
    fun uidsRequestBodySerializesAsJsonArray() {
        val body = BiliApiClient.buildUidsRequestBody(listOf(1848752274L, 0L, -5L, 1848752274L, 12345L))
        val arr = body.optJSONArray("uids")
        assertNotNull("Expected 'uids' to serialize as JSONArray", arr)
        assertEquals(2, arr!!.length())
        assertEquals(1848752274L, arr.getLong(0))
        assertEquals(12345L, arr.getLong(1))
    }

    @Test
    fun writerResumesProvisionalCalibratedSessionWithoutSplitting() {
        val outDir = tempFolder.newFolder("resume_provisional")
        val realStart = 1733333330000L
        val provisionalStart = realStart + 90_000L

        val firstWriter = XmlSessionWriter.openOrResume(
            outputDir = outDir,
            roomId = 1967212929,
            uid = 1848752274L,
            userName = "沐毛Meme",
            roomTitle = "测试开播校准",
            area = "APEX",
            parentArea = "网游",
            liveStartMs = provisionalStart,
            liveStartProvisional = true,
            flushIntervalMs = 5000L,
        )
        firstWriter.writeEvent(
            ParsedEvent.Danmaku(
                tsMs = realStart + 10_000L,
                color = 16777215,
                uid = "1001",
                user = "Alice",
                body = "before_restart",
                dedupKey = "k_before",
            )
        )
        firstWriter.flushEvents()
        assertTrue(firstWriter.calibrateLiveStartTime(realStart))
        val stagedKey = firstWriter.meta.sessionKey

        // Simulate restart where initial batch status returns room live with realStart:
        // orphan recovery must skip this active room's matching session...
        val recoveredWhileLive = XmlSessionWriter.recoverOrphanedSessions(
            outputDir = outDir,
            activeSessionKeys = setOf(XmlSessionWriter.makeSessionKey(1967212929, realStart)),
            activeRoomIds = setOf(1967212929),
            activeRoomLiveStartMs = mapOf(1967212929 to realStart),
            statusQuerySucceeded = true,
        )
        assertEquals(0, recoveredWhileLive.size)

        // ...and openOrResume(realStart) must resume the provisional staging session instead of creating a second file
        val resumedWriter = XmlSessionWriter.openOrResume(
            outputDir = outDir,
            roomId = 1967212929,
            uid = 1848752274L,
            userName = "沐毛Meme",
            roomTitle = "测试开播校准",
            area = "APEX",
            parentArea = "网游",
            liveStartMs = realStart,
            liveStartProvisional = false,
            flushIntervalMs = 5000L,
        )
        assertEquals(stagedKey, resumedWriter.meta.sessionKey)
        assertFalse(resumedWriter.isBroadcastStartProvisional)
        assertEquals(1, resumedWriter.meta.danmakuCount)

        resumedWriter.writeEvent(
            ParsedEvent.Danmaku(
                tsMs = realStart + 120_000L,
                color = 16777215,
                uid = "1002",
                user = "Bob",
                body = "after_restart",
                dedupKey = "k_after",
            )
        )
        val xmlFile = resumedWriter.finalizeSession(realStart + 180_000L)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        assertEquals(2, doc.getElementsByTagName("d").length)
        val xmlFiles = outDir.listFiles { _, name -> name.endsWith(".xml") } ?: emptyArray()
        assertEquals(1, xmlFiles.size)
    }

    @Test
    fun writerSanitizesTruncatedJsonlTailBeforeAppendingNewEvents() {
        val outDir = tempFolder.newFolder("sanitize_tail")
        val staging = File(outDir, XmlSessionWriter.STAGING_DIR_NAME).apply { mkdirs() }
        val realStart = 1733333330000L
        val key = XmlSessionWriter.makeSessionKey(1967212929, realStart)
        val meta = SessionMetadata(
            sessionKey = key,
            userName = "沐毛Meme",
            uid = 1848752274L,
            roomId = 1967212929,
            roomTitle = "半行修复测试",
            area = "网游",
            parentArea = "网游",
            liveStartTimeMs = realStart,
            broadcastStartProvisional = false,
            recordStartTimeMs = realStart,
            lastEventTimeMs = realStart + 10_000L,
            danmakuCount = 99, // intentionally stale count; sanitize must recount to 1
        )
        File(staging, "$key.meta.json").writeText(meta.toJson().toString(2), StandardCharsets.UTF_8)
        File(staging, "$key.events.jsonl").writeText(
            """{"t":"d","ts_ms":${realStart + 5000},"color":16777215,"uid":"1","user":"u1","body":"first","dedup":"d1"}""" + "\n" +
                """{"t":"d","ts_ms":12345,"broken_half_line""",
            StandardCharsets.UTF_8,
        )

        val writer = XmlSessionWriter.openOrResume(
            outputDir = outDir,
            roomId = 1967212929,
            uid = 1848752274L,
            userName = "沐毛Meme",
            roomTitle = "半行修复测试",
            area = "网游",
            parentArea = "网游",
            liveStartMs = realStart,
            liveStartProvisional = false,
            flushIntervalMs = 5000L,
        )
        assertEquals(1, writer.meta.danmakuCount)
        assertTrue(
            writer.writeEvent(
                ParsedEvent.Danmaku(
                    tsMs = realStart + 8000L,
                    color = 16777215,
                    uid = "2",
                    user = "u2",
                    body = "second",
                    dedupKey = "d2",
                )
            )
        )
        assertTrue(
            writer.writeEvent(
                ParsedEvent.Danmaku(
                    tsMs = realStart + 9000L,
                    color = 16777215,
                    uid = "3",
                    user = "u3",
                    body = "third",
                    dedupKey = "d3",
                )
            )
        )
        val xmlFile = writer.finalizeSession(realStart + 15_000L)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val dNodes = doc.getElementsByTagName("d")
        assertEquals(3, dNodes.length)
        assertEquals("first", dNodes.item(0).textContent)
        assertEquals("second", dNodes.item(1).textContent)
        assertEquals("third", dNodes.item(2).textContent)
    }

    @Test
    fun writerAvoidsDuplicatePublishIfTargetXmlAlreadyExists() {
        val outDir = tempFolder.newFolder("dup_publish")
        val staging = File(outDir, XmlSessionWriter.STAGING_DIR_NAME).apply { mkdirs() }
        val realStart = 1733333330000L
        val key = XmlSessionWriter.makeSessionKey(1967212929, realStart)
        val expectedName = DanmakuParser.buildXmlFilename("沐毛Meme", 1848752274L, realStart, "防重复发布")
        val existingXml = File(outDir, expectedName)
        existingXml.writeText("<i>\n  <d p=\"1.000,1,25,16777215,${realStart + 1000},0,,-1\" uid=\"1\" user=\"u\">ok</d>\n</i>\n", StandardCharsets.UTF_8)

        val meta = SessionMetadata(
            sessionKey = key,
            userName = "沐毛Meme",
            uid = 1848752274L,
            roomId = 1967212929,
            roomTitle = "防重复发布",
            area = "网游",
            parentArea = "网游",
            liveStartTimeMs = realStart,
            broadcastStartProvisional = false,
            recordStartTimeMs = realStart,
            lastEventTimeMs = realStart + 5000L,
            danmakuCount = 1,
            published = false, // simulated crash before meta.published=true persisted
            targetFileName = expectedName,
        )
        val metaFile = File(staging, "$key.meta.json")
        val eventsFile = File(staging, "$key.events.jsonl")
        metaFile.writeText(meta.toJson().toString(2), StandardCharsets.UTF_8)
        eventsFile.writeText(
            """{"t":"d","ts_ms":${realStart + 1000},"color":16777215,"uid":"1","user":"u","body":"ok","dedup":"d1"}""" + "\n",
            StandardCharsets.UTF_8,
        )

        val recovered = XmlSessionWriter.recoverOrphanedSessions(outDir, statusQuerySucceeded = true)
        assertEquals(1, recovered.size)
        assertEquals(existingXml.absolutePath, recovered[0].absolutePath)
        assertFalse(metaFile.exists())
        assertFalse(eventsFile.exists())
        val xmlFiles = outDir.listFiles { _, name -> name.endsWith(".xml") } ?: emptyArray()
        assertEquals(1, xmlFiles.size)
    }

    @Test
    fun parseDanmuInfoDataDeduplicatesHostsAndParsesGetConf() {
        val rawConf = JSONObject(
            """
            {
              "token": "tok_fallback_443",
              "host_server_list": [
                {"host": "zj-cn-live-comet.chat.bilibili.com", "port": 2243, "wss_port": 443, "ws_port": 2244},
                {"host": "zj-cn-live-comet.chat.bilibili.com", "port": 2243, "wss_port": 443, "ws_port": 2244},
                {"host": "bd-bj-live-comet-13.chat.bilibili.com", "port": 2243, "wss_port": 443, "ws_port": 2244}
              ]
            }
            """.trimIndent()
        )
        val parsed = BiliApiClient.parseDanmuInfoData(rawConf, listKey = "host_server_list", fallbackWssPort = 443)
        assertEquals("tok_fallback_443", parsed.token)
        // 2 deduplicated hosts + auto-appended broadcastlv fallback = 3
        assertEquals(3, parsed.hosts.size)
        assertEquals("wss://zj-cn-live-comet.chat.bilibili.com:443/sub", parsed.hosts[0].wssUrl())
        assertEquals("wss://bd-bj-live-comet-13.chat.bilibili.com:443/sub", parsed.hosts[1].wssUrl())
        assertEquals("wss://broadcastlv.chat.bilibili.com:443/sub", parsed.hosts[2].wssUrl())
    }

    @Test
    fun parseRoomPlayInfoPrioritizesFlvAvcAndDeduplicatesUrls() {
        val avc = playCodec("avc", "https://video.example", "https://video.example", "https://alternate.example")
        val hevc = playCodec("hevc", "https://hevc.example")
        val data = playData(hevc, avc)
        val parsed = BiliApiClient.parseRoomPlayInfo(data, 52)!!
        assertEquals(VideoPlayInfo(52, 250, listOf(10000, 250), "avc",
            listOf("https://video.example/live.flv?key=abc", "https://alternate.example/live.flv?key=abc")), parsed)
        assertEquals("hevc", BiliApiClient.parseRoomPlayInfo(data, 52, preferAvc = false)?.codecName)
        assertEquals("hevc", BiliApiClient.parseRoomPlayInfo(playData(hevc, playCodec("avc")), 52)?.codecName)
        assertEquals(null, BiliApiClient.parseRoomPlayInfo(playData(playCodec("avc")), 52))
    }

    private fun playCodec(codec: String, vararg hosts: String): JSONObject = JSONObject()
        .put("codec_name", codec)
        .put("current_qn", 250)
        .put("accept_qn", JSONArray(listOf(10000, 250)))
        .put("base_url", "/live.flv?")
        .put("url_info", JSONArray(hosts.map { JSONObject().put("host", it).put("extra", "key=abc") }))

    private fun playData(vararg codecs: JSONObject): JSONObject {
        fun stream(protocol: String, format: String, variants: List<JSONObject>) = JSONObject()
            .put("protocol_name", protocol)
            .put("format", JSONArray().put(JSONObject().put("format_name", format).put("codec", JSONArray(variants))))
        val wrong = listOf(playCodec("avc", "https://wrong.example"))
        val streams = JSONArray()
            .put(stream("http_hls", "flv", wrong))
            .put(stream("http_stream", "ts", wrong))
            .put(stream("http_stream", "flv", codecs.toList()))
        return JSONObject().put("playurl_info", JSONObject().put("playurl", JSONObject().put("stream", streams)))
    }

    @Test
    fun configStorePersistsDecoupledDanmakuAndVideoSettings() {
        val dir = tempFolder.newFolder()
        val store = ConfigStore(dir)
        File(dir, "config.json").writeText(
            """{"config_version":2,"wake_lock_while_waiting":false,"rooms":[{"room_id":42}]}"""
        )
        val original = store.loadConfig()
        assertFalse(original.wakeLockWhileWaiting)
        assertTrue(original.recordDanmaku)
        assertFalse(original.recordVideo)
        assertTrue(original.rooms.single().recordDanmaku)
        assertTrue(original.rooms.single().recordVideo)
        assertTrue(store.videoDir.isDirectory)
        val updated = original.copy(
            recordDanmaku = false, recordVideo = true, videoQualityQn = 150, videoWifiOnly = false,
            videoMinFreeMb = 99, videoSplitSizeMb = 20_000, videoPreferAvc = false,
            rooms = listOf(RoomConfig(42, recordDanmaku = false), RoomConfig(43, recordVideo = false)),
        )
        store.saveConfig(updated)
        assertEquals(updated.copy(videoMinFreeMb = 256, videoSplitSizeMb = 16_384), store.loadConfig())
        assertEquals(2, JSONObject(File(dir, "config.json").readText()).getInt("config_version"))
    }

    @Test
    fun danmakuParserVideoFilenameFitsAndroidByteLimit() {
        val name = DanmakuParser.buildVideoFilename("主播😀/".repeat(80), 42, 1733333330000L, "标题:<🌈>".repeat(100), 99)
        assertTrue(name.endsWith("_p99.flv"))
        assertTrue((name + ".recording").toByteArray(StandardCharsets.UTF_8).size <= 240)
        assertTrue(name.contains("_42_20241205-012850_"))
        assertFalse(name.any { it in "/:<>\\" })
        val next = DanmakuParser.buildVideoFilename("主播😀/".repeat(80), 42, 1733333330000L, "标题:<🌈>".repeat(100), 100)
        assertEquals(name.substringBeforeLast("_p"), next.substringBeforeLast("_p"))
    }

    @Test
    fun liveVideoRecorderRecoversOrphanedFlvAndDeletesInvalidStaging() {
        val dir = tempFolder.newFolder()
        val staging = File(dir, ".recording").apply { mkdir() }
        val bytes = "FLV".toByteArray() + ByteArray(8192) { 4 }
        val original = File(dir, "room_p01.flv").apply { writeBytes("original".toByteArray()) }
        File(staging, "room_p01.flv.recording").writeBytes(bytes)
        File(staging, "invalid.flv.recording").writeBytes(ByteArray(8192))
        File(staging, "tiny.flv.recording").writeText("FLV")
        val recovered = LiveVideoRecorder.recoverOrphanedVideos(dir).single()
        assertEquals("room_p01_2.flv", recovered.name)
        assertTrue(recovered.readBytes().contentEquals(bytes))
        assertEquals("original", original.readText())
        assertTrue(staging.listFiles().orEmpty().isEmpty())
        assertEquals(2, LiveVideoRecorder.listRecordedVideos(dir).size)
    }

    @Test
    fun roomWorkerRunsDecoupledDanmakuOnlyAndVideoOnlyWithoutCrossFailure() = runBlocking {
        val scenarios = listOf("danmaku-only", "video-only", "video-error", "danmaku-error")
        for (scenario in scenarios) {
            val dir = tempFolder.newFolder(scenario)
            val videoDir = File(dir, "video").apply { mkdirs() }
            val xmlDir = File(dir, "output")
            if (scenario == "danmaku-error") xmlDir.writeText("block XML directory creation") else xmlDir.mkdirs()
            val wifi = AtomicBoolean(scenario != "video-only")
            val videoRequests = AtomicInteger()
            val danmakuRequests = AtomicInteger()
            val allowXml = scenario != "video-only"
            val allowVideo = scenario != "danmaku-only"
            val complete = syntheticFlvHeader() + syntheticFlvTag() + syntheticFlvTag()
            val syntheticFlv = complete + syntheticFlvTag().copyOf(181)
            val liveStatus = """{"room_id":42,"uid":99,"live_status":1,"live_time":1733333330,"title":"test"}"""
            val offline = AtomicBoolean(false)
            localStreamServer { request, socket ->
                assertFalse("CDN must never get user cookie", request.contains("Cookie:", ignoreCase = true))
                assertTrue(request.contains("Referer: https://live.bilibili.com/42", ignoreCase = true))
                val output = socket.getOutputStream()
                output.write("HTTP/1.1 200 OK\r\nContent-Length: 9999999\r\n\r\n".toByteArray())
                output.write(syntheticFlv, 0, 1)
                output.flush()
                Thread.sleep(25)
                output.write(syntheticFlv, 1, syntheticFlv.size - 1)
                output.flush()
                while (socket.getInputStream().read() != -1) Unit
            }.use { cdn ->
                localStreamServer { request, socket -> sendSyntheticDanmaku(request, socket) }.use { ws ->
                    val http = OkHttpClient.Builder().addInterceptor { chain ->
                        val request = chain.request()
                        val data = when (request.url.encodedPath) {
                            "/sub" -> return@addInterceptor chain.proceed(request.newBuilder()
                                .url("http://127.0.0.1:${ws.localPort}/sub").build())
                            "/room/v1/Room/room_init", "/room/v1/Room/get_info" ->
                                JSONObject(if (offline.get()) liveStatus.replace("\"live_status\":1", "\"live_status\":0") else liveStatus)
                            "/x/web-interface/nav" -> JSONObject("""{"wbi_img":{"img_url":"https://i.example/${"a".repeat(32)}.png","sub_url":"https://i.example/${"b".repeat(32)}.png"}}""")
                            "/xlive/web-room/v1/index/getDanmuInfo" -> {
                                danmakuRequests.incrementAndGet()
                                JSONObject("""{"token":"token","host_list":[{"host":"test.example","wss_port":443}]}""")
                            }
                            "/xlive/web-room/v2/index/getRoomPlayInfo" -> {
                                assertTrue(request.header("Cookie").orEmpty().contains("SESSDATA=local-test"))
                                videoRequests.incrementAndGet()
                                if (scenario == "video-error") JSONObject()
                                else playData(playCodec("avc", "http://127.0.0.1:${cdn.localPort}"))
                            }
                            else -> error("Unexpected API path: ${request.url.encodedPath}")
                        }
                        val body = JSONObject().put("code", 0).put("data", data).toString()
                        Response.Builder().request(request).protocol(HttpProtocol.HTTP_1_1).code(200)
                            .message("OK").body(body.toResponseBody()).build()
                    }.build()
                    val api = BiliApiClient(mapOf("buvid3" to "test", "SESSDATA" to "local-test"), http)
                    try {
                        val room = RoomConfig(42, alias = "anchor", recordDanmaku = allowXml, recordVideo = allowVideo)
                        val worker = RoomWorker(room, AppConfig(
                            recordVideo = true, videoMinFreeMb = 256, liveCheckIntervalSec = 1, offlineGraceChecks = 1,
                        ), api, xmlDir, RecorderLogger(File(dir, "logs")), useBatchPoller = false,
                            videoDir = videoDir, isUnmeteredWifi = wifi::get, freeBytesProvider = { Long.MAX_VALUE })
                        val job = launch { worker.run() }
                        try {
                            if (scenario == "video-only") {
                                awaitCondition { worker.activeSessionSnapshot()?.videoStateText?.startsWith("等待 Wi-Fi") == true }
                                assertEquals(0, videoRequests.get())
                                wifi.set(true)
                                worker.notifyNetworkChanged()
                            }
                            if (allowXml && scenario != "danmaku-error") {
                                awaitCondition { worker.activeSessionSnapshot()?.danmakuCount == 1 }
                            }
                            if (allowVideo && scenario != "video-error") {
                                awaitCondition { worker.activeSessionSnapshot()?.videoBytesWritten == syntheticFlv.size.toLong() }
                            }
                            val snapshot = worker.activeSessionSnapshot()!!
                            assertEquals(allowXml, snapshot.danmakuEnabled)
                            assertEquals(allowVideo, snapshot.videoEnabled)
                            if (scenario == "video-error") awaitCondition { videoRequests.get() > 0 }
                            if (scenario == "video-only") {
                                wifi.set(false)
                                worker.notifyNetworkChanged()
                                awaitCondition { worker.activeSessionSnapshot()?.videoStateText?.startsWith("等待 Wi-Fi") == true }
                                assertEquals(1, LiveVideoRecorder.listRecordedVideos(videoDir).size)
                            }
                            if (!allowVideo) assertEquals(0, videoRequests.get())
                            if (!allowXml) assertEquals(0, danmakuRequests.get())
                            offline.set(true)
                            withTimeout(5_000L) { job.join() }
                        } finally {
                            withContext(NonCancellable) { withTimeout(2_000L) { job.cancelAndJoin() } }
                        }

                        val videos = LiveVideoRecorder.listRecordedVideos(videoDir)
                        val xmls = xmlDir.listFiles { file -> file.extension == "xml" }.orEmpty()
                        if (allowVideo && scenario != "video-error") {
                            assertTrue(File(videos.single().absolutePath).readBytes().contentEquals(complete))
                        } else assertTrue(videos.isEmpty())
                        if (allowXml && scenario != "danmaku-error") {
                            assertTrue(xmls.single().readText().contains("local danmaku"))
                        } else assertTrue(xmls.isEmpty())
                        assertTrue(File(videoDir, ".recording").listFiles().orEmpty().isEmpty())
                    } finally {
                        api.close()
                    }
                }
            }
        }
    }

    @Test
    fun liveVideoRecorderRotatesCdnAndRollsUnusedPartsAfterStorageWakeup() = runBlocking {
        val dir = tempFolder.newFolder()
        val startedAt = 1733333330000L
        val status = RoomStatus(42, 99, "anchor", "split", "", "", 1, startedAt)
        fun filename(part: Int) = DanmakuParser.buildVideoFilename("anchor", 99, startedAt, "split", part)
        File(dir, filename(1)).writeText("existing")
        val staging = File(dir, ".recording").apply { mkdir() }
        val reserved = File(staging, "${filename(2)}.recording").apply { writeText("existing staging") }
        val tag = syntheticFlvTag()
        val header = syntheticFlvHeader()
        val payload = ByteArrayOutputStream().apply {
            write(header)
            repeat(14) { write(tag) }
        }.toByteArray()
        val apiCalls = AtomicInteger()
        val rejected = AtomicInteger()
        val freeSpace = AtomicBoolean(false)
        val wakeup = Channel<Unit>(Channel.CONFLATED)

        localStreamServer { _, socket ->
            rejected.incrementAndGet()
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nBAD".toByteArray())
        }.use { invalid ->
            localStreamServer { _, socket ->
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n\r\n".toByteArray())
                out.write(payload)
            }.use { valid ->
                val http = OkHttpClient.Builder().addInterceptor { chain ->
                    apiCalls.incrementAndGet()
                    val data = playData(playCodec("avc",
                        "http://127.0.0.1:${invalid.localPort}", "http://127.0.0.1:${valid.localPort}"))
                    val response = JSONObject().put("code", 0).put("data", data).toString()
                    Response.Builder().request(chain.request()).protocol(HttpProtocol.HTTP_1_1).code(200)
                        .message("OK").body(response.toResponseBody()).build()
                }.build()
                val api = BiliApiClient(client = http)
                lateinit var recorder: LiveVideoRecorder
                recorder = LiveVideoRecorder(dir, api, AppConfig(videoSplitSizeMb = 1),
                    freeBytesProvider = { if (freeSpace.get() && recorder.segmentCount < 2) Long.MAX_VALUE else 0L },
                    wakeupChannel = wakeup,
                )
                val job = launch { recorder.recordBroadcast(status, startedAt) }
                try {
                    awaitCondition { recorder.stateText.startsWith("空间不足") }
                    assertEquals(0, apiCalls.get())
                    freeSpace.set(true)
                    wakeup.trySend(Unit)
                    awaitCondition { recorder.segmentCount == 2 && recorder.stateText.startsWith("空间不足") }
                    assertEquals(2, rejected.get())
                    assertTrue(recorder.totalBytesWritten >= 2L * 1024 * 1024)
                    assertEquals("existing", File(dir, filename(1)).readText())
                    assertEquals("existing staging", reserved.readText())
                    val cleanLength = header.size + ((1024 * 1024 - header.size) / tag.size) * tag.size
                    for (part in 3..4) {
                        assertTrue(File(dir, filename(part)).readBytes().contentEquals(payload.copyOf(cleanLength)))
                    }
                } finally {
                    withContext(NonCancellable) { withTimeout(2_000L) { job.cancelAndJoin() } }
                    api.close()
                }
            }
        }
    }

    @Test
    fun pocketClipAlignsIdrAndRebasesEditList() {
        val dir = tempFolder.newFolder()
        val flv = File(dir, "a.flv")
        val base = 123456L
        val idr = nalSample(0x65, 7)
        flv.writeBytes(syntheticFlvHeader() + videoTag(base, 0, 0, avcConfig(), true) +
            flvTag(8, base, hex("af001210")) + flvTag(8, base, hex("af012110")) +
            videoTag(base, 1, 40, idr, true) + videoTag(base + 40, 1, 40, nalSample(0x41, 3), false) +
            videoTag(base + 80, 1, 40, idr, true) + flvTag(8, base + 125, hex("af012110")) +
            videoTag(base + 120, 1, 40, nalSample(0x41, 3), false) +
            videoTag(base + 160, 1, 40, idr, true))
        val cut = FlvToMp4Remuxer.clip(flv, dir, 165, 190)
        assertEquals(120L, cut.startMs)
        val data = cut.file.readBytes()
        val (_, mdat, moov) = mp4Atoms(data)
        assertArrayEquals(idr, data.copyOfRange(mdat.payload, mdat.payload + idr.size))
        val tracks = mp4Atoms(data, moov).filter { it.type == "trak" }
        assertEquals(2, tracks.size)
        val edit = mp4Atoms(data, mp4Atoms(data, tracks.first()).single { it.type == "edts" }).single()
        assertEquals(70L, ByteBuffer.wrap(data, edit.payload + 8, 8).long)
        assertEquals(40L, ByteBuffer.wrap(data, edit.payload + 16, 8).long)
        val audio = mp4Atoms(data, mp4Atoms(data, tracks.last()).single { it.type == "edts" }).single()
        assertEquals(5L, ByteBuffer.wrap(data, audio.payload + 8, 8).long)
        assertEquals(listOf(0, 1, 1), atomInts(data, sampleTable(data, tracks[0]).single { it.type == "stss" }))
        assertTrue(runCatching { FlvToMp4Remuxer.clip(flv, dir, 1000, 1100) }.isFailure)
    }

    @Test
    fun pocketClipRejectsNonIdrFlaggedAsKeyframe() {
        val dir = tempFolder.newFolder()
        val file = File(dir, "false-sync.flv")
        file.writeBytes(syntheticFlvHeader() + videoTag(0, 0, 0, avcConfig(), true) +
            videoTag(0, 1, 0, nalSample(0x41, 4), true))
        assertTrue(runCatching { FlvToMp4Remuxer.clip(file, dir, 0, 30) }.isFailure)
        assertEquals(listOf(file), dir.listFiles()!!.toList())
    }

    @Test
    fun flvToMp4RemuxerHandlesAvcBFramesAacAndNormalizesTimestamps() {
        val dir = tempFolder.newFolder()
        val flv = File(dir, "anchor_42_20261205-190001_title_p01.flv")
        val base = 0x8f000000L
        val videoSample = nalSample(0x65, 2)
        val audioSample = byteArrayOf(0x21, 0x10)
        val audioConfig = byteArrayOf(0x12, 0x10) // AAC-LC, 44.1 kHz stereo.
        val sequence = videoTag(base, 0, 0, avcConfig(), true)
        val original = syntheticFlvHeader() + sequence +
            flvTag(8, base, byteArrayOf(0xaf.toByte(), 0) + audioConfig) +
            flvTag(8, base, byteArrayOf(0xaf.toByte(), 1) + audioSample) +
            videoTag(base + 20, 1, 40, videoSample, true) +
            flvTag(8, base + 23, byteArrayOf(0xaf.toByte(), 1) + audioSample) +
            sequence +
            videoTag(base + 60, 1, -20, videoSample, false) +
            videoTag(base + 60, 1, 0, videoSample, false) +
            flvTag(8, base + 46, byteArrayOf(0xaf.toByte(), 1) + audioSample)
        flv.writeBytes(original)
        val progress = mutableListOf<Float>()
        val mp4 = FlvToMp4Remuxer.remux(flv, onProgress = progress::add)
        assertEquals(0f, progress.first(), 0f)
        assertEquals(1f, progress.last(), 0f)
        assertTrue(progress.zipWithNext().all { (left, right) -> left <= right })
        assertArrayEquals(original, flv.readBytes())

        val data = mp4.readBytes()
        val (ftyp, mdat, moov) = mp4Atoms(data)
        assertEquals(listOf("ftyp", "mdat", "moov"), listOf(ftyp.type, mdat.type, moov.type))
        assertEquals(16, mdat.payload - mdat.start)
        val movie = ByteBuffer.wrap(data, mp4Atoms(data, moov).first { it.type == "mvhd" }.payload + 24, 8)
        assertTrue(movie.long in 61L..120L)
        val tracks = mp4Atoms(data, moov).filter { it.type == "trak" }
        assertEquals(2, tracks.size)
        val videoTable = sampleTable(data, tracks[0])
        val audioTable = sampleTable(data, tracks[1])
        val ctts = atomInts(data, videoTable.single { it.type == "ctts" })
        assertEquals(listOf(1 shl 24, 3, 1, 40, 1, -20, 1, 0), ctts)
        assertEquals(listOf(0, 2, 1, 40, 2, 1), atomInts(data, videoTable.single { it.type == "stts" }))
        assertEquals(listOf(0, 2, 1, 1014, 2, 1015), atomInts(data, audioTable.single { it.type == "stts" }))
        assertEquals(listOf(0, 1, 1), atomInts(data, videoTable.single { it.type == "stss" }))
        val edit = mp4Atoms(data, mp4Atoms(data, tracks[0]).single { it.type == "edts" }).single()
        assertEquals(40L, ByteBuffer.wrap(data, edit.payload + 8, 8).long)
        for ((table, payload) in listOf(videoTable to videoSample, audioTable to audioSample)) {
            val offsets = ByteBuffer.wrap(data).apply { position(table.single { it.type == "co64" }.payload) }
            assertEquals(0, offsets.int)
            assertEquals(3, offsets.int)
            repeat(3) {
                val offset = offsets.long.toInt()
                assertTrue(offset in mdat.payload until mdat.end)
                assertArrayEquals(payload, data.copyOfRange(offset, offset + payload.size))
            }
        }
        val avc = mp4Atoms(data, videoTable.single { it.type == "stsd" }, 8).single()
        assertEquals("avc1", avc.type)
        assertEquals(320, ByteBuffer.wrap(data, avc.payload + 24, 2).short.toInt())
        assertEquals(240, ByteBuffer.wrap(data, avc.payload + 26, 2).short.toInt())
        assertArrayEquals(avcConfig(), data.copyOfRange(avc.payload + 86, avc.end))
        assertEquals("anchor", LiveVideoRecorder.listRecordedVideos(dir).first { it.isMp4 }.userName)
        assertEquals("title", LiveVideoRecorder.listRecordedVideos(dir).first { it.isMp4 }.roomTitle)
        assertEquals(mp4.nameWithoutExtension + "_2.mp4", FlvToMp4Remuxer.remux(flv).name)

        val negativeStart = File(dir, "negative-start.flv").apply {
            writeBytes(syntheticFlvHeader() + sequence +
                videoTag(base, 1, -10, videoSample, true) +
                videoTag(base + 40, 1, -20, videoSample, false))
        }
        val rebased = FlvToMp4Remuxer.remux(negativeStart).readBytes()
        val rebasedTrack = mp4Atoms(rebased, mp4Atoms(rebased).last()).single { it.type == "trak" }
        assertTrue(mp4Atoms(rebased, rebasedTrack).none { it.type == "edts" })
        val rebasedCtts = sampleTable(rebased, rebasedTrack).single { it.type == "ctts" }
        assertEquals(listOf(1 shl 24, 2, 1, 0, 1, -10), atomInts(rebased, rebasedCtts))
    }

    @Test
    fun flvToMp4RemuxerHandlesHevcCodec12AndEnhancedFlv() {
        val config = hex("0101600000009000000000003cf000fcfdf8f800000f03200001001840010c01ffff016000000300" +
            "90000003000003003c959809210001002a42010101600000030090000003000003003ca00a080f165959a4" +
            "932bc05a020000030002000003003c1022000100074401c172b46240")
        val audioConfig = hex("17805dc010") // Explicit 48 kHz AAC-LC, stereo.
        val sample = nalSample(0x26, 1)
        for (mode in listOf("legacy", "enhanced", "enhanced-avc")) {
            val dts = 9_375_883L
            val selectedConfig = if (mode == "enhanced-avc") avcConfig() else config
            val codec = if (mode == "enhanced-avc") "avc1" else "hvc1"
            fun video(time: Long, kind: Int, cto: Int, media: ByteArray, key: Boolean): ByteArray {
                if (mode == "legacy") return videoTag(time, kind, cto, media, key, codecId = 12)
                val flags = (if (key) 0x90 else 0xa0) or kind
                val header = byteArrayOf(flags.toByte()) + codec.toByteArray()
                return flvTag(9, time, header + if (kind == 1) time24(cto) + media else media)
            }
            val meta = ByteArrayOutputStream().apply {
                DataOutputStream(this).use {
                    it.writeByte(2)
                    it.writeUTF("onMetaData")
                    it.writeByte(8)
                    it.writeInt(2)
                    it.writeUTF("width")
                    it.writeByte(0)
                    it.writeDouble(320.0)
                    it.writeUTF("height")
                    it.writeByte(0)
                    it.writeDouble(240.0)
                    it.writeShort(0)
                    it.writeByte(9)
                }
            }.toByteArray()
            val flv = File(tempFolder.newFolder(), "$mode.flv").apply {
                val metadata = if (mode == "legacy") byteArrayOf() else flvTag(18, dts, meta)
                writeBytes(syntheticFlvHeader() + metadata +
                    video(dts, 0, 0, selectedConfig, true) + video(dts, 1, 25, sample, true) +
                    video(dts + 40, if (mode == "legacy") 1 else 3, 0, sample, false) +
                    flvTag(8, dts + 30, hex("af00") + audioConfig) +
                    flvTag(8, dts + 30, hex("af011234")))
            }
            val data = FlvToMp4Remuxer.remux(flv).readBytes()
            assertEquals(codec, data.copyOfRange(24, 28).toString(Charsets.US_ASCII))
            val tracks = mp4Atoms(data, mp4Atoms(data).last()).filter { it.type == "trak" }
            val table = sampleTable(data, tracks.first())
            val sampleEntry = mp4Atoms(data, table.single { it.type == "stsd" }, 8).single()
            assertEquals(codec, sampleEntry.type)
            assertEquals(320, ByteBuffer.wrap(data, sampleEntry.payload + 24, 2).short.toInt())
            assertArrayEquals(selectedConfig, data.copyOfRange(sampleEntry.payload + 86, sampleEntry.end))
            assertEquals(listOf(1 shl 24, 2, 1, 25, 1, 0), atomInts(data, table.single { it.type == "ctts" }))
            val audioMdia = mp4Atoms(data, tracks.last()).single { it.type == "mdia" }
            val audioMdhd = mp4Atoms(data, audioMdia).single { it.type == "mdhd" }
            assertEquals(48_000, ByteBuffer.wrap(data, audioMdhd.payload + 20, 4).int)
            assertTrue(mp4Atoms(data, tracks.last()).any { it.type == "edts" })
        }
    }

    @Test
    fun flvToMp4RemuxerPreservesFlvOnCorruptInputAndCleansTemp() {
        val dir = tempFolder.newFolder()
        val source = File(dir, "bad.flv")
        val original = syntheticFlvHeader() + videoTag(10, 0, 0, avcConfig(), true) +
            videoTag(10, 1, 0, nalSample(0x65, 8), true) + byteArrayOf(9, 0)
        source.writeBytes(original)
        assertThrows(IOException::class.java) { FlvToMp4Remuxer.remux(source) }
        assertArrayEquals(original, source.readBytes())
        assertEquals(listOf("bad.flv"), dir.list()!!.toList())
        val stale = File(dir, "bad.mp4.remuxing").apply { writeText("stale") }
        LiveVideoRecorder.recoverOrphanedVideos(dir)
        assertFalse(stale.exists())
        assertArrayEquals(original, source.readBytes())
    }

    @Test
    fun configStorePersistsVideoOutputFormatAndKeepFlv() {
        val dir = tempFolder.newFolder()
        val store = ConfigStore(dir)
        val defaults = store.loadConfig()
        assertEquals("flv", defaults.videoOutputFormat)
        assertFalse(defaults.videoKeepFlvAfterRemux)
        store.saveConfig(defaults.copy(videoOutputFormat = " MP4 ", videoKeepFlvAfterRemux = true))
        assertEquals(defaults.copy(videoOutputFormat = "mp4", videoKeepFlvAfterRemux = true), store.loadConfig())
        val configFile = File(dir, "config.json")
        val old = JSONObject(configFile.readText()).put("config_version", 1)
            .put("video_output_format", "unknown").put("video_quality_qn", 150)
        configFile.writeText(old.toString())
        val upgraded = store.loadConfig()
        assertEquals("flv", upgraded.videoOutputFormat)
        assertTrue(upgraded.videoKeepFlvAfterRemux)
        assertEquals(150, upgraded.videoQualityQn)
        assertEquals(2, JSONObject(configFile.readText()).getInt("config_version"))
    }

    @Test
    fun liveVideoRecorderAutoRemuxesToMp4AndDeletesOrKeepsFlv() = runBlocking {
        val dts = 9_375_883L
        for ((keep, valid) in listOf(false to false, false to true, true to true)) {
            val dir = tempFolder.newFolder()
            val payload = syntheticFlvHeader() + if (valid) {
                videoTag(dts, 0, 0, avcConfig(), true) + videoTag(dts, 1, 0, nalSample(0x65, 8192), true)
            } else syntheticFlvTag()
            localStreamServer { _, socket ->
                val output = socket.getOutputStream()
                output.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n\r\n".toByteArray())
                output.write(payload)
            }.use { server ->
                val http = OkHttpClient.Builder().addInterceptor { chain ->
                    val data = playData(playCodec("avc", "http://127.0.0.1:${server.localPort}"))
                    Response.Builder().request(chain.request()).protocol(HttpProtocol.HTTP_1_1).code(200)
                        .message("OK").body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
                }.build()
                val api = BiliApiClient(client = http)
                val recorder = LiveVideoRecorder(dir, api, AppConfig(
                    videoOutputFormat = "mp4", videoKeepFlvAfterRemux = keep,
                ), freeBytesProvider = { Long.MAX_VALUE })
                val start = 1733333330000L
                val job = launch { recorder.recordBroadcast(RoomStatus(42, 99, "anchor", "split", "", "", 1, start), start) }
                try {
                    awaitCondition { recorder.segmentCount == 1 }
                } finally {
                    withContext(NonCancellable) { withTimeout(5_000) { job.cancelAndJoin() } }
                    api.close()
                }
                val files = LiveVideoRecorder.listRecordedVideos(dir)
                assertEquals(if (valid) 1 else 0, files.count { it.isMp4 })
                assertEquals(if (keep || !valid) 1 else 0, files.count { !it.isMp4 })
                files.filterNot { it.isMp4 }.forEach { assertArrayEquals(payload, File(it.absolutePath).readBytes()) }
                assertTrue(dir.list()!!.none { it.endsWith(".remuxing") })
            }
        }
    }

    @Test
    fun recordingOpensNextSegmentWhileRemuxIsBusyAndJoinsOnStop() = runBlocking {
        val store = ConfigStore(tempFolder.newFolder())
        val engine = RecorderEngine(store, RecorderLogger(store.logsDir))
        val firstRemuxStarted = CountDownLatch(1)
        val releaseRemux = CountDownLatch(1)
        val connections = AtomicInteger()
        val start = 1733333330000L
        val sequence = videoTag(0, 0, 0, avcConfig(), true)
        val largeFrame = videoTag(9_375_883, 1, 0, nalSample(0x65, 700_000), true)
        val first = syntheticFlvHeader() + sequence + largeFrame + largeFrame
        val second = syntheticFlvHeader() + sequence + videoTag(9_375_883, 1, 0, nalSample(0x65, 8192), true)
        localStreamServer { _, socket ->
            val part = connections.incrementAndGet()
            val payload = if (part == 1) first else second
            val output = socket.getOutputStream()
            val length = if (part == 1) payload.size else payload.size + 1024
            output.write("HTTP/1.1 200 OK\r\nContent-Length: $length\r\n\r\n".toByteArray())
            output.write(payload)
            if (part == 2) while (socket.getInputStream().read() != -1) Unit
        }.use { server ->
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val data = playData(playCodec("avc", "http://127.0.0.1:${server.localPort}"))
                Response.Builder().request(chain.request()).protocol(HttpProtocol.HTTP_1_1).code(200)
                    .message("OK").body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
            }.build()
            val api = BiliApiClient(client = http)
            val queuedAtPublication = java.util.concurrent.atomic.AtomicBoolean()
            val recorder = LiveVideoRecorder(store.videoDir, api,
                AppConfig(videoOutputFormat = "mp4", videoSplitSizeMb = 1),
                freeBytesProvider = { Long.MAX_VALUE },
                enqueueRemux = { file, delete ->
                    engine.enqueueRecordedVideoRemux(file, delete) {
                        if (file.name.endsWith("_p01.flv") && it == 0f) {
                            firstRemuxStarted.countDown()
                            check(releaseRemux.await(10, TimeUnit.SECONDS))
                        }
                    }
                },
                onSegmentPublished = { file ->
                    if (file.name.endsWith("_p01.flv")) {
                        queuedAtPublication.set(file.absolutePath in engine.snapshot.value.videoRemuxPaths)
                    }
                })
            val job = launch { recorder.recordBroadcast(RoomStatus(42, 99, "anchor", "split", "", "", 1, start), start) }
            try {
                awaitCondition {
                    firstRemuxStarted.count == 0L && recorder.stagingFileName?.endsWith("_p02.flv.recording") == true &&
                        recorder.segmentBytesWritten == second.size.toLong()
                }
                assertTrue(queuedAtPublication.get())
                assertEquals(1, engine.snapshot.value.remuxingCount)
                assertEquals(2, connections.get())
                assertTrue(engine.listRecordedVideos().none { it.isMp4 })
                val firstFlv = File(engine.listRecordedVideos().single().absolutePath)
                assertTrue(runCatching { engine.remuxFlvToMp4(firstFlv) }.exceptionOrNull() is IOException)
                job.cancel()
                awaitCondition { engine.snapshot.value.remuxingCount == 2 }
                assertFalse(job.isCompleted)
            } finally {
                releaseRemux.countDown()
                withContext(NonCancellable) { withTimeout(5_000) { job.cancelAndJoin() } }
                api.close()
            }
            assertEquals(0, engine.snapshot.value.remuxingCount)
            assertEquals(setOf("p01.mp4", "p02.mp4"),
                engine.listRecordedVideos().map { it.name.substringAfter("_split_") }.toSet())
            assertTrue(store.videoDir.list()!!.none { it.endsWith(".remuxing") })
        }
    }

    private data class Atom(val type: String, val start: Int, val payload: Int, val end: Int)

    private fun mp4Atoms(data: ByteArray, parent: Atom? = null, skip: Int = 0): List<Atom> = buildList {
        val bytes = ByteBuffer.wrap(data)
        var offset = (parent?.payload ?: 0) + skip
        val end = parent?.end ?: data.size
        while (offset < end) {
            val size = bytes.getInt(offset)
            val header = if (size == 1) 16 else 8
            val length = if (size == 1) bytes.getLong(offset + 8).toInt() else size
            require(length in header..(end - offset))
            add(Atom(data.copyOfRange(offset + 4, offset + 8).toString(Charsets.US_ASCII),
                offset, offset + header, offset + length))
            offset += length
        }
    }

    private fun sampleTable(data: ByteArray, track: Atom): List<Atom> {
        var parent = track
        for (name in listOf("mdia", "minf", "stbl")) parent = mp4Atoms(data, parent).single { it.type == name }
        return mp4Atoms(data, parent)
    }

    private fun atomInts(data: ByteArray, atom: Atom): List<Int> {
        val ints = ByteBuffer.wrap(data, atom.payload, atom.end - atom.payload).slice().asIntBuffer()
        return List(ints.remaining()) { ints.get() }
    }

    private fun hex(data: String) = data.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun avcConfig() = hex("0164000dffe100196764000dacd94141fb0110000003001000000303c0f142996001000668ebe3cb22c0fdf8f800")

    private fun nalSample(firstByte: Int, size: Int): ByteArray =
        ByteBuffer.allocate(4 + size).putInt(size).put(firstByte.toByte()).array()

    private fun time24(value: Int) = byteArrayOf((value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

    private fun videoTag(dts: Long, kind: Int, cto: Int, data: ByteArray, key: Boolean, codecId: Int = 7) =
        flvTag(9, dts, byteArrayOf(((if (key) 0x10 else 0x20) or codecId).toByte(), kind.toByte()) + time24(cto) + data)

    private fun flvTag(type: Int, dts: Long, data: ByteArray): ByteArray =
        ByteBuffer.allocate(15 + data.size).put(type.toByte()).put(time24(data.size)).put(time24(dts.toInt()))
            .put((dts ushr 24).toByte()).put(byteArrayOf(0, 0, 0)).put(data).putInt(11 + data.size).array()

    private fun flvPacketBytes(bytes: ByteArray): List<ByteArray> {
        val stream = ByteBuffer.wrap(bytes)
        stream.position(stream.getInt(5) + 4)
        return buildList {
            while (stream.remaining() >= 15) {
                val offset = stream.position()
                val dataSize = stream.getInt(offset) and 0x00ffffff
                val next = offset + 15 + dataSize
                if (next > bytes.size) break
                add(bytes.copyOfRange(offset, next))
                stream.position(next)
            }
        }
    }

    private fun mp4SampleCounts(file: File): List<Int> {
        val data = file.readBytes()
        val moov = mp4Atoms(data).single { it.type == "moov" }
        return mp4Atoms(data, moov).filter { it.type == "trak" }.map { track ->
            val stsz = sampleTable(data, track).single { it.type == "stsz" }
            ByteBuffer.wrap(data, stsz.payload + 8, 4).int
        }
    }

    private fun syntheticFlvHeader(): ByteArray =
        byteArrayOf(0x46, 0x4c, 0x56, 1, 5, 0, 0, 0, 9, 0, 0, 0, 0)

    private fun syntheticFlvTag(): ByteArray {
        val payload = ByteArray(96 * 1024) { 0x55 }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(9)
            out.writeByte(payload.size ushr 16)
            out.writeShort(payload.size and 0xffff)
            out.writeInt(0) // Timestamp and timestamp extension.
            out.write(byteArrayOf(0, 0, 0)) // Stream ID.
            out.write(payload)
            out.writeInt(11 + payload.size)
        }
        return bytes.toByteArray()
    }

    private fun localStreamServer(handle: (String, Socket) -> Unit): ServerSocket {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true, name = "test-stream-server") {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true, name = "test-stream-client") {
                    client.use { socket ->
                        socket.soTimeout = 6_000
                        val reader = socket.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
                            .joinToString("\r\n")
                        try { handle(headers, socket) } catch (_: IOException) { /* Client stopped recording. */ }
                    }
                }
            }
        }
        return server
    }

    private fun sendSyntheticDanmaku(request: String, socket: Socket) {
        val key = request.lineSequence().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
            .substringAfter(':').trim()
        val digest = MessageDigest.getInstance("SHA-1").digest(
            (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()
        )
        val accept = Base64.getEncoder().encodeToString(digest)
        val out = socket.getOutputStream()
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
        val auth = Protocol.packPacket("""{"code":0}""".toByteArray(), Protocol.OP_AUTH_REPLY, Protocol.PROTO_JSON)
        val msg = """{"cmd":"DANMU_MSG","info":[[0,1,25,16777215,1733333331000],"local danmaku",[99,"viewer"]]}"""
        val payload = auth + Protocol.packPacket(msg.toByteArray(), Protocol.OP_SEND_MSG_REPLY, Protocol.PROTO_JSON)
        out.write(byteArrayOf(0x82.toByte(), 126, (payload.size ushr 8).toByte(), payload.size.toByte()))
        out.write(payload)
        out.flush()
        while (socket.getInputStream().read() != -1) Unit
    }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(5_000L) {
            while (!condition()) delay(20L)
        }
    }

    @Test
    fun liveBilibiliVideoFlvSmokeTestWhenEnabled() = runBlocking {
        if (System.getProperty("bili.live.smoke") != "true") return@runBlocking
        val root = System.getProperty("bili.smoke.out").orEmpty().ifBlank { tempFolder.newFolder("video_smoke").absolutePath }
        val videoDir = File(root, "video").apply { mkdirs() }
        val logger = RecorderLogger(File(root, "logs"))
        val api = BiliApiClient()
        try {
            val verified = mutableSetOf<String>()
            var hevcOffered = false
            for ((roomId, name) in api.getPopularLiveRooms(12).take(8)) {
                val status = runCatching { api.getRoomStatus(roomId, name) }.getOrNull() ?: continue
                if (status.liveStatus != 1) continue
                for (codec in listOf("avc", "hevc")) {
                    if (codec in verified) continue
                    val preferAvc = codec == "avc"
                    val info = runCatching { api.getRoomPlayInfo(status.roomId, 250, preferAvc) }.getOrNull()
                    println("LIVE_VIDEO_SMOKE_PROBE room=${status.roomId} requested=$codec available=${info?.codecName}")
                    if (info?.codecName != codec) continue
                    if (codec == "hevc") hevcOffered = true
                    val sampleDir = File(videoDir, "$codec-${status.roomId}").apply { mkdirs() }
                    val recorder = LiveVideoRecorder(sampleDir, api,
                        AppConfig(recordVideo = true, videoQualityQn = 250, videoPreferAvc = preferAvc),
                        logger, freeBytesProvider = { Long.MAX_VALUE })
                    val job = launch(Dispatchers.IO) {
                        recorder.recordBroadcast(status, status.liveStartTimeMs ?: System.currentTimeMillis())
                    }
                    var midCutResult: VideoSplitResult? = null
                    try {
                        withTimeoutOrNull(18_000L) {
                            while (recorder.totalBytesWritten < 128 * 1024) delay(50)
                            delay(3_500L)
                            midCutResult = runCatching { recorder.splitSegmentNow() }.getOrNull()
                            println("LIVE_VIDEO_SMOKE_MIDCUT room=${status.roomId} codec=$codec " +
                                "status=${midCutResult?.status} file=${midCutResult?.file?.name}")
                            while (recorder.segmentBytesWritten < 128 * 1024) delay(50)
                            delay(3_500L)
                        }
                    } finally {
                        withContext(NonCancellable) { withTimeout(5_000L) { job.cancelAndJoin() } }
                    }
                    println("LIVE_VIDEO_SMOKE_ROOM=${status.roomId} QN=${recorder.qualityLabel} " +
                        "bytes=${recorder.totalBytesWritten} segments=${recorder.segmentCount} error=${recorder.lastError}")
                    if (!recorder.qualityLabel.endsWith(codec.uppercase())) continue
                    val samples = LiveVideoRecorder.listRecordedVideos(sampleDir)
                        .filter { it.sizeBytes >= 128 * 1024 && LiveVideoRecorder.hasValidFlvHeader(File(it.absolutePath)) }
                        .sortedBy { it.name }
                    if (samples.size < 2 || midCutResult?.status !in setOf(CutStatus.SEAMLESS, CutStatus.RECONNECT_SPLIT)) continue
                    for (sample in samples) {
                        val flv = File(sample.absolutePath)
                        val mp4 = FlvToMp4Remuxer.remux(flv)
                        assertTrue(mp4.isFile && mp4.length() > 64L)
                        assertTrue(flv.isFile)
                        println("LIVE_VIDEO_SMOKE_FILE=$flv bytes=${flv.length()}")
                        println("LIVE_VIDEO_SMOKE_MP4=$mp4 bytes=${mp4.length()}")
                    }
                    verified.add(codec)
                }
                if (verified.size == 2) break
            }
            assertTrue("Expected a finalized AVC HTTP-FLV sample and MP4", "avc" in verified)
            if (hevcOffered) assertTrue("Expected MP4 from the offered HEVC HTTP-FLV stream", "hevc" in verified)
        } finally {
            api.close()
        }
    }

    @Test
    fun liveBilibiliSmokeTestWhenEnabled() = runBlocking {
        if (System.getProperty("bili.live.smoke") != "true") return@runBlocking

        val smokeOutProp = System.getProperty("bili.smoke.out") ?: ""
        val outDir = File(smokeOutProp.ifBlank { tempFolder.newFolder("live_smoke").absolutePath })
        val logger = RecorderLogger(File(outDir, "logs"))
        val api = BiliApiClient(emptyMap())
        try {
            api.ensureWbi()
            val popular = api.getPopularLiveRooms(10)
            assertTrue("Expected at least 1 live room", popular.isNotEmpty())

            var verifiedFile: File? = null
            var lastFailure: Throwable? = null
            for ((roomId, uname) in popular.take(3)) {
                val status = api.getRoomStatus(roomId, uname)
                if (status.liveStatus != 1) continue
                println("LIVE_SMOKE_ROOM=${status.roomId} anchor=${status.userName} title=${status.title}")

                val danmuInfo = api.getDanmuInfo(status.roomId)
                val hostUrls = danmuInfo.hosts.map { it.wssUrl() }.distinct().toMutableList()
                val fallbackUrl = "wss://broadcastlv.chat.bilibili.com:2245/sub"
                if (fallbackUrl !in hostUrls) hostUrls.add(fallbackUrl)

                val liveStartMs = status.liveStartTimeMs ?: System.currentTimeMillis()
                val writer = XmlSessionWriter.openOrResume(
                    outputDir = outDir,
                    roomId = status.roomId,
                    uid = status.uid,
                    userName = status.userName,
                    roomTitle = status.title,
                    area = status.area,
                    parentArea = status.parentArea,
                    liveStartMs = liveStartMs,
                    liveStartProvisional = status.liveStartTimeMs == null,
                    logger = logger,
                )

                var activeWs: WebSocket? = null
                val done = CompletableDeferred<Unit>()
                var danmakuReceived = 0
                var brotliOk = false

                for (wsUrl in hostUrls) {
                    val opened = CompletableDeferred<Boolean>()
                    println("LIVE_SMOKE_HOST=$wsUrl")
                    val ws = api.openWebSocket(wsUrl, object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            opened.complete(true)
                            webSocket.send(
                                Protocol.buildAuthPacket(
                                    roomId = status.roomId,
                                    token = danmuInfo.token,
                                    uid = api.authUid,
                                    buvid = api.buvid3,
                                    protover = Protocol.PROTO_BROTLI,
                                ).toByteString()
                            )
                            webSocket.send(Protocol.buildHeartbeatPacket().toByteString())
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            val raw = bytes.toByteArray()
                            for (pkt in Protocol.unpackPackets(raw)) {
                                if (pkt is WsPacket.Command) {
                                    brotliOk = true
                                    val ev = DanmakuParser.parseLiveCommand(pkt.payload)
                                    if (ev is ParsedEvent.Danmaku || ev is ParsedEvent.SuperChat || ev is ParsedEvent.Gift) {
                                        if (writer.writeEvent(ev) && ev is ParsedEvent.Danmaku) {
                                            danmakuReceived += 1
                                            if (danmakuReceived >= 8) {
                                                done.complete(Unit)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            println("LIVE_SMOKE_HOST_FAILED=$wsUrl error=${t.javaClass.simpleName}:${t.message}")
                            lastFailure = t
                            if (!opened.isCompleted) {
                                opened.complete(false)
                            } else if (!done.isCompleted) {
                                done.completeExceptionally(t)
                            }
                        }
                    })
                    val didOpen = withTimeoutOrNull(8_000L) { opened.await() } ?: false
                    if (didOpen) {
                        activeWs = ws
                        break
                    }
                    ws.cancel()
                }

                if (activeWs == null) {
                    writer.finalizeSession(System.currentTimeMillis()).delete()
                    continue
                }

                runCatching { withTimeoutOrNull(20_000L) { done.await() } }
                activeWs.close(1000, "smoke_done")
                val finalFile = writer.finalizeSession(System.currentTimeMillis())
                val totalEvents = writer.meta.danmakuCount + writer.meta.scCount + writer.meta.giftCount
                println("LIVE_SMOKE_FILE=${finalFile.absolutePath}")
                println("LIVE_SMOKE_COUNTS=d:${writer.meta.danmakuCount},sc:${writer.meta.scCount},gift:${writer.meta.giftCount},brotliOk=$brotliOk")
                if (totalEvents > 0) {
                    verifiedFile = finalFile
                    break
                }
                finalFile.delete()
            }

            val resultFile = verifiedFile
            if (resultFile == null) {
                if (lastFailure != null) throw lastFailure!!
                assertTrue("Expected at least 1 event from live candidate rooms", false)
            }
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(resultFile)
            assertEquals("i", doc.documentElement.tagName)
        } finally {
            api.close()
        }
    }

    @Test
    fun clearRecentLogsClearsRingActiveFileAndRotatedBackups() {
        val logDir = tempFolder.newFolder("logs")
        val backup1 = File(logDir, "recorder.log.1").apply { writeText("old backup") }
        val logger = RecorderLogger(logDir)
        logger.info("Test", "first line")
        logger.warn("Test", "second line [ERROR]")
        assertEquals(2, logger.recentLogs.value.size)
        assertTrue(File(logDir, "recorder.log").length() > 0L)
        assertTrue(backup1.exists())

        assertTrue(logger.clearRecentLogs())
        assertTrue(logger.recentLogs.value.isEmpty())
        assertEquals(0L, File(logDir, "recorder.log").length())
        assertFalse(backup1.exists())
    }

    @Test
    fun configStoreTrySaveAndDesiredRunningTimestampWork() {
        val store = ConfigStore(tempFolder.newFolder("cfg"))
        val defaults = store.loadConfig()
        assertTrue(store.trySaveConfig(defaults.copy(pollIntervalSec = 45)).isSuccess)
        assertEquals(45, store.loadConfig().pollIntervalSec)

        assertEquals(0L, store.desiredRunningUpdatedAtMs())
        assertTrue(store.trySetDesiredRunning(true).isSuccess)
        assertTrue(store.isDesiredRunning())
        assertTrue(store.desiredRunningUpdatedAtMs() > 0L)
    }

    @Test
    fun parserDecodesSendGiftV2ProtobufAndDeduplicatesWithLegacySendGift() {
        fun encodeVarint(value: ULong): ByteArray {
            val out = ByteArrayOutputStream()
            var v = value
            while (true) {
                val b = (v and 0x7FuL).toInt()
                v = v shr 7
                if (v == 0uL) {
                    out.write(b)
                    break
                } else {
                    out.write(b or 0x80)
                }
            }
            return out.toByteArray()
        }

        fun pbVarint(field: Int, value: Long): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(encodeVarint(((field.toULong()) shl 3) or 0uL))
            out.write(encodeVarint(value.toULong()))
            return out.toByteArray()
        }

        fun pbBytes(field: Int, bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(encodeVarint(((field.toULong()) shl 3) or 2uL))
            out.write(encodeVarint(bytes.size.toULong()))
            out.write(bytes)
            return out.toByteArray()
        }

        fun pbString(field: Int, text: String): ByteArray = pbBytes(field, text.toByteArray(StandardCharsets.UTF_8))

        val giftBytes = ByteArrayOutputStream().apply {
            write(pbVarint(1, 31036L))
            write(pbString(2, "小心心"))
            write(pbVarint(3, 2L))
            write(pbVarint(5, 100L))
            write(pbVarint(6, 200L))
            write(pbString(8, "gold"))
            write(pbString(9, "tid-v2-1"))
            write(pbVarint(10, 1733333340L))
        }.toByteArray()

        val rootBytes = ByteArrayOutputStream().apply {
            write(pbVarint(1, 123456L))
            write(pbString(2, "测试观众"))
            write(pbBytes(10, giftBytes))
        }.toByteArray()

        val pbB64 = Base64.getEncoder().encodeToString(rootBytes)
        val v2Direct = JSONObject().put("cmd", "SEND_GIFT_V2").put("data", JSONObject().put("pb", pbB64))
        val v2Nested = JSONObject().put("cmd", "SEND_GIFT_V2").put("data", JSONObject().put("data", JSONObject().put("pb", pbB64)))

        val ev1 = DanmakuParser.parseLiveCommand(v2Direct) as ParsedEvent.Gift
        val ev2 = DanmakuParser.parseLiveCommand(v2Nested) as ParsedEvent.Gift
        assertEquals("123456", ev1.uid)
        assertEquals("测试观众", ev1.user)
        assertEquals("小心心", ev1.giftName)
        assertEquals(2, ev1.giftCount)
        assertEquals("金瓜子", ev1.coinType)
        assertEquals(200, ev1.price)
        assertEquals(1733333340000L, ev1.tsMs)
        assertEquals(ev1, ev2)
        assertNull(DanmakuParser.parseLiveCommand(v2Direct, recordGifts = false))

        val legacy = JSONObject(
            """
            {
              "cmd": "SEND_GIFT",
              "data": {
                "uid": 123456,
                "uname": "测试观众",
                "giftName": "小心心",
                "num": 2,
                "price": 100,
                "total_coin": 200,
                "coin_type": "gold",
                "tid": "tid-v2-1",
                "timestamp": 1733333340
              }
            }
            """.trimIndent()
        )
        val legacyEv = DanmakuParser.parseLiveCommand(legacy) as ParsedEvent.Gift
        assertEquals(legacyEv.dedupKey, ev1.dedupKey)

        val outDir = tempFolder.newFolder("gift_v2_dedup")
        val realStart = 1733333330000L
        val writer = XmlSessionWriter.openOrResume(
            outputDir = outDir,
            roomId = 1967212929,
            uid = 1848752274L,
            userName = "沐毛Meme",
            roomTitle = "礼物V2去重测试",
            area = "网游",
            parentArea = "网游",
            liveStartMs = realStart,
            flushIntervalMs = 5000L,
        )
        assertTrue(writer.writeEvent(ev1))
        assertFalse(writer.writeEvent(legacyEv))
        val xmlFile = writer.finalizeSession(realStart + 60_000L)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        assertEquals(1, doc.getElementsByTagName("gift").length)

        // Malformed Base64, truncated length-delimited protobuf, and oversized/negative lengths must return null
        val badB64 = JSONObject().put("cmd", "SEND_GIFT_V2").put("data", JSONObject().put("pb", "not!valid!base64@@"))
        assertNull(DanmakuParser.parseLiveCommand(badB64))

        val truncatedOuter = byteArrayOf(((10 shl 3) or 2).toByte(), 50, 0x08, 0x01)
        val badTruncated = JSONObject().put("cmd", "SEND_GIFT_V2")
            .put("data", JSONObject().put("pb", Base64.getEncoder().encodeToString(truncatedOuter)))
        assertNull(DanmakuParser.parseLiveCommand(badTruncated))

        val truncatedInner = pbBytes(10, byteArrayOf(((9 shl 3) or 2).toByte(), 50, 0x41))
        val badInner = JSONObject().put("cmd", "SEND_GIFT_V2")
            .put("data", JSONObject().put("pb", Base64.getEncoder().encodeToString(truncatedInner)))
        assertNull(DanmakuParser.parseLiveCommand(badInner))

        val oversizedLenBytes = ByteArrayOutputStream().apply {
            write(encodeVarint(((10uL shl 3) or 2uL)))
            write(encodeVarint(0x1_0000_0002uL)) // 32-bit truncation would yield 2 if unchecked
            write(byteArrayOf(0x08, 0x01))
        }.toByteArray()
        val badOversized = JSONObject().put("cmd", "SEND_GIFT_V2")
            .put("data", JSONObject().put("pb", Base64.getEncoder().encodeToString(oversizedLenBytes)))
        assertNull(DanmakuParser.parseLiveCommand(badOversized))

        val negativeVarintLenBytes = ByteArrayOutputStream().apply {
            write(encodeVarint(((10uL shl 3) or 2uL)))
            write(encodeVarint(ULong.MAX_VALUE))
            write(byteArrayOf(0x08, 0x01))
        }.toByteArray()
        val badNegative = JSONObject().put("cmd", "SEND_GIFT_V2")
            .put("data", JSONObject().put("pb", Base64.getEncoder().encodeToString(negativeVarintLenBytes)))
        assertNull(DanmakuParser.parseLiveCommand(badNegative))
    }

    @Test
    fun parserHandlesUserToastMsgAndDeduplicatesWithGuardBuy() {
        val toastV1 = JSONObject(
            """
            {
              "cmd": "USER_TOAST_MSG",
              "data": {
                "uid": 777,
                "username": "舰长A",
                "guard_level": 3,
                "role_name": "舰长",
                "num": 1,
                "price": 138000,
                "start_time": 1733333350
              }
            }
            """.trimIndent()
        )
        val ev1 = DanmakuParser.parseLiveCommand(toastV1) as ParsedEvent.Gift
        assertEquals("777", ev1.uid)
        assertEquals("舰长A", ev1.user)
        assertEquals("舰长", ev1.giftName)
        assertEquals("舰长", ev1.coinType)
        assertEquals(1, ev1.giftCount)
        assertEquals(138000, ev1.price)
        assertEquals(1733333350000L, ev1.tsMs)

        val toastV2Nested = JSONObject(
            """
            {
              "cmd": "USER_TOAST_MSG_V2",
              "data": {
                "sender_uinfo": {
                  "uid": 888,
                  "base": { "name": "提督B" }
                },
                "guard_info": {
                  "guard_level": 2,
                  "guard_num": 2,
                  "start_time": 1733333360
                },
                "pay_info": {
                  "num": 2,
                  "price": 3996000
                }
              }
            }
            """.trimIndent()
        )
        val ev2 = DanmakuParser.parseLiveCommand(toastV2Nested) as ParsedEvent.Gift
        assertEquals("888", ev2.uid)
        assertEquals("提督B", ev2.user)
        assertEquals("提督", ev2.giftName)
        assertEquals(2, ev2.giftCount)
        assertEquals(3996000, ev2.price)
        assertEquals(1733333360000L, ev2.tsMs)

        val toastV2Hybrid = JSONObject(
            """
            {
              "cmd": "USER_TOAST_MSG_V2",
              "data": {
                "role_name": "",
                "start_time": 1733333365,
                "sender_uinfo": {
                  "uid": 889,
                  "base": { "name": "总督C" }
                },
                "guard_info": {
                  "guard_level": 1,
                  "guard_num": 1,
                  "start_time": 0
                },
                "pay_info": {
                  "num": 1,
                  "price": 19998000
                }
              }
            }
            """.trimIndent()
        )
        val evHybrid = DanmakuParser.parseLiveCommand(toastV2Hybrid) as ParsedEvent.Gift
        assertEquals("889", evHybrid.uid)
        assertEquals("总督C", evHybrid.user)
        assertEquals("总督", evHybrid.giftName)
        assertEquals(19998000, evHybrid.price)
        assertEquals(1733333365000L, evHybrid.tsMs)

        // recordGuardAsGift=false must skip both USER_TOAST_MSG and USER_TOAST_MSG_V2
        assertNull(DanmakuParser.parseLiveCommand(toastV1, recordGuardAsGift = false))
        assertNull(DanmakuParser.parseLiveCommand(toastV2Nested, recordGuardAsGift = false))

        // GUARD_BUY (nominal 198000) + USER_TOAST_MSG_V2 (actual 138000) must deduplicate
        val guardBuy = JSONObject(
            """
            {
              "cmd": "GUARD_BUY",
              "data": {
                "uid": 999,
                "username": "舰长D",
                "gift_name": "舰长",
                "num": 1,
                "price": 198000,
                "start_time": 1733333370
              }
            }
            """.trimIndent()
        )
        val toastMatching = JSONObject(
            """
            {
              "cmd": "USER_TOAST_MSG_V2",
              "data": {
                "sender_uinfo": { "uid": 999, "base": { "name": "舰长D" } },
                "guard_info": { "guard_level": 3, "guard_num": 1, "start_time": 1733333370 },
                "pay_info": { "num": 1, "price": 138000 },
                "role_name": "舰长"
              }
            }
            """.trimIndent()
        )
        val guardEv = DanmakuParser.parseLiveCommand(guardBuy) as ParsedEvent.Gift
        val toastEv = DanmakuParser.parseLiveCommand(toastMatching) as ParsedEvent.Gift
        assertEquals(guardEv.dedupKey, toastEv.dedupKey)

        val outDir = tempFolder.newFolder("guard_dedup")
        val realStart = 1733333330000L
        val writer = XmlSessionWriter.openOrResume(
            outputDir = outDir,
            roomId = 1967212929,
            uid = 1848752274L,
            userName = "沐毛Meme",
            roomTitle = "上舰去重测试",
            area = "网游",
            parentArea = "网游",
            liveStartMs = realStart,
            flushIntervalMs = 5000L,
        )
        assertTrue(writer.writeEvent(guardEv))
        assertFalse(writer.writeEvent(toastEv))
        val xmlFile = writer.finalizeSession(realStart + 60_000L)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        assertEquals(1, doc.getElementsByTagName("gift").length)
    }

    @Test
    fun pollQrCodeExchangesTicketRedirectCookiesAcrossHopsAndRejectsUntrustedHost() = runBlocking {
        val calledUrls = mutableListOf<String>()
        var nextPollUrl = "https://passport.biligame.com/x/passport-login/web/crossDomain?ticket=abc123&gourl=https://www.bilibili.com/"
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calledUrls.add(request.url.toString())
            when (request.url.host) {
                "passport.bilibili.com" -> {
                    val body = JSONObject().put("code", 0).put(
                        "data",
                        JSONObject().put("code", 0).put("message", "").put("url", nextPollUrl),
                    ).toString()
                    Response.Builder()
                        .request(request)
                        .protocol(HttpProtocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody())
                        .build()
                }
                "passport.biligame.com" -> {
                    assertNull(request.header("Cookie"))
                    val prior302 = Response.Builder()
                        .request(request)
                        .protocol(HttpProtocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .addHeader("Set-Cookie", "SESSDATA=sess_ticket; Path=/; HttpOnly")
                        .addHeader("Set-Cookie", "DedeUserID=998877; Path=/")
                        .build()
                    Response.Builder()
                        .request(request)
                        .protocol(HttpProtocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .priorResponse(prior302)
                        .addHeader("Set-Cookie", "bili_jct=csrf_ticket; Path=/")
                        .body("{}".toResponseBody())
                        .build()
                }
                else -> error("Untrusted host should never be requested: ${request.url}")
            }
        }.build()

        val api = BiliApiClient(client = http)
        try {
            val res = api.pollQrCode(QrGenerateResult("https://qr", "qr_key_1", "b3_val", "b4_val"))
            assertEquals(0, res.code)
            assertEquals("sess_ticket", res.cookies["SESSDATA"])
            assertEquals("998877", res.cookies["DedeUserID"])
            assertEquals("csrf_ticket", res.cookies["bili_jct"])
            assertEquals("b3_val", res.cookies["buvid3"])
            assertEquals("b4_val", res.cookies["buvid4"])
            assertTrue(calledUrls.any { it.startsWith("https://passport.biligame.com/x/passport-login/web/crossDomain") })

            calledUrls.clear()
            nextPollUrl = "https://evil.example.com/crossDomain?ticket=bad"
            val untrustedRes = api.pollQrCode(QrGenerateResult("https://qr", "qr_key_2", "b3_val", "b4_val"))
            assertEquals(0, untrustedRes.code)
            assertNull(untrustedRes.cookies["SESSDATA"])
            assertTrue(calledUrls.none { it.contains("evil.example.com") })

            assertTrue(BiliApiClient.isTrustedLoginRedirectUrl("https://passport.biligame.com/crossDomain?ticket=1"))
            assertTrue(BiliApiClient.isTrustedLoginRedirectUrl("https://bilibili.com/"))
            assertFalse(BiliApiClient.isTrustedLoginRedirectUrl("http://passport.biligame.com/crossDomain?ticket=1"))
            assertFalse(BiliApiClient.isTrustedLoginRedirectUrl("https://user:pass@passport.biligame.com/"))
            assertFalse(BiliApiClient.isTrustedLoginRedirectUrl("https://notbilibili.com/"))
        } finally {
            api.close()
        }
    }

    @Test
    fun liveVideoRecorderSeamlessInStreamKeyframeSplitAcrossAvcHevcAndEnhancedFlv() = runBlocking {
        val hevcCfg = hex(
            "0101600000009000000000003cf000fcfdf8f800000f03200001001840010c01ffff016000000300" +
                "90000003000003003c959809210001002a42010101600000030090000003000003003ca00a080f165959a4" +
                "932bc05a020000030002000003003c1022000100074401c172b46240"
        )
        val audioCfg = byteArrayOf(0x12, 0x10) // AAC-LC 44.1 kHz stereo
        val audioFrame = byteArrayOf(0x21, 0x10, 0x04, 0x60)

        for (mode in listOf("avc", "hevc-legacy", "hevc-enhanced")) {
            val dir = tempFolder.newFolder("seamless_$mode")
            val connections = AtomicInteger()
            val sendGop2 = CountDownLatch(1)
            val finishKeyframe = CountDownLatch(1)
            val start = 1733333330000L
            val baseDts = 18_000_000L

            fun buildVideoTag(dts: Long, isConfig: Boolean, key: Boolean, payload: ByteArray): ByteArray {
                return when (mode) {
                    "avc" -> videoTag(dts, if (isConfig) 0 else 1, 0, payload, key, codecId = 7)
                    "hevc-legacy" -> videoTag(dts, if (isConfig) 0 else 1, 0, payload, key, codecId = 12)
                    else -> {
                        val pkt = if (isConfig) 0 else 1
                        val flags = (if (key) 0x90 else 0xA0) or pkt
                        val header = byteArrayOf(flags.toByte()) + "hvc1".toByteArray()
                        flvTag(9, dts, header + if (isConfig) payload else time24(0) + payload)
                    }
                }
            }

            val seqVideo = buildVideoTag(0L, true, true, if (mode == "avc") avcConfig() else hevcCfg)
            val seqAudio = flvTag(8, 0L, byteArrayOf(0xAF.toByte(), 0x00) + audioCfg)
            val keyNal = if (mode == "avc") nalSample(0x65, 5_000) else nalSample(0x26, 5_000)
            val interNal = if (mode == "avc") nalSample(0x41, 2_000) else nalSample(0x02, 2_000)

            val unrelatedScript = flvTag(18, 0L, hex("020009") + "onCueMark".toByteArray())
            val metadata = flvTag(18, 0L, hex("02000a") + "onMetaData".toByteArray() +
                hex("080000000100086475726174696f6e00405ec00000000000000009"))
            val gop1 = syntheticFlvHeader() + metadata + unrelatedScript + seqVideo + seqAudio +
                buildVideoTag(baseDts, false, true, keyNal) +
                flvTag(8, baseDts + 10, byteArrayOf(0xAF.toByte(), 0x01) + audioFrame) +
                buildVideoTag(baseDts + 40, false, false, interNal) +
                flvTag(8, baseDts + 33, byteArrayOf(0xAF.toByte(), 0x01) + audioFrame)

            // Trailing inter frame of GOP 1 (arrives after split requested, must still stay in p01!)
            val gop1Tail = buildVideoTag(baseDts + 80, false, false, interNal) +
                flvTag(8, baseDts + 56, byteArrayOf(0xAF.toByte(), 0x01) + audioFrame)

            // GOP 2 starts with an IDR keyframe (must trigger zero-reconnect rollover into p02!)
            val rolloverTag = buildVideoTag(baseDts + 120, false, true, keyNal)
            val gop2Tail = flvTag(8, baseDts + 130, byteArrayOf(0xAF.toByte(), 0x01) + audioFrame) +
                buildVideoTag(baseDts + 160, false, false, interNal) +
                flvTag(8, baseDts + 153, byteArrayOf(0xAF.toByte(), 0x01) + audioFrame)

            localStreamServer { _, socket ->
                connections.incrementAndGet()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                fun writeChunk(bytes: ByteArray) {
                    out.write("${bytes.size.toString(16)}\r\n".toByteArray())
                    out.write(bytes)
                    out.write("\r\n".toByteArray())
                    out.flush()
                }
                writeChunk(gop1)
                check(sendGop2.await(10, TimeUnit.SECONDS))
                writeChunk(gop1Tail)
                rolloverTag.take(16).forEach { writeChunk(byteArrayOf(it)) }
                writeChunk(rolloverTag.copyOfRange(16, rolloverTag.lastIndex))
                check(finishKeyframe.await(10, TimeUnit.SECONDS))
                writeChunk(byteArrayOf(rolloverTag.last()))
                writeChunk(gop2Tail)
                while (socket.getInputStream().read() != -1) Unit
            }.use { server ->
                val http = OkHttpClient.Builder().addInterceptor { chain ->
                    val data = playData(playCodec(if (mode == "avc") "avc" else "hevc", "http://127.0.0.1:${server.localPort}"))
                    Response.Builder().request(chain.request()).protocol(HttpProtocol.HTTP_1_1).code(200)
                        .message("OK").body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
                }.build()
                val api = BiliApiClient(client = http)
                val publishedEvents = AtomicInteger()
                val recorder = LiveVideoRecorder(
                    videoDir = dir,
                    api = api,
                    appCfg = AppConfig(videoOutputFormat = "flv", videoSplitSizeMb = 100),
                    freeBytesProvider = { Long.MAX_VALUE },
                    onSegmentPublished = { publishedEvents.incrementAndGet() },
                    guardSplitTimeoutMs = 300L,
                )
                val job = launch {
                    recorder.recordBroadcast(RoomStatus(42, 99, "anchor", "midcut", "", "", 1, start), start)
                }
                try {
                    awaitCondition { recorder.isActivelyRecording && recorder.segmentBytesWritten >= gop1.size.toLong() }
                    val splitDeferred = async { recorder.splitSegmentNow() }
                    awaitCondition { recorder.isSplitting }
                    sendGop2.countDown()
                    awaitCondition {
                        recorder.stagingFileName?.endsWith("_p02.flv.recording") == true &&
                            recorder.segmentBytesWritten >= rolloverTag.size.toLong()
                    }
                    assertFalse("Split must await the complete keyframe trailer", splitDeferred.isCompleted)
                    val duplicate = recorder.splitSegmentNow()
                    assertEquals(CutStatus.FAILED, duplicate.status)
                    assertTrue(duplicate.error.contains("正在切段"))
                    if (mode == "avc") delay(1_700L)
                    assertEquals(1, connections.get())
                    assertFalse(splitDeferred.isCompleted)
                    finishKeyframe.countDown()
                    val splitResult = withTimeout(5_000L) { splitDeferred.await() }
                    assertEquals(CutStatus.SEAMLESS, splitResult.status)
                    val saved = requireNotNull(splitResult.file)
                    assertTrue(saved.name.endsWith("_p01.flv"))
                    assertTrue(saved.isFile)
                    val point = requireNotNull(splitResult.mediaClock)
                    assertEquals(baseDts, point.firstMediaDts)
                    assertEquals(baseDts + 120L, point.keyframeDts)
                    assertEquals(point.firstMediaWallClockMs + 120L, splitResult.cutWallClockMs)
                    val staging = File(File(dir, ".recording"), requireNotNull(recorder.stagingFileName))
                    val p2Bytes = staging.readBytes()
                    assertTrue(p2Bytes.toString(Charsets.ISO_8859_1).contains("onMetaData"))
                    assertFalse(p2Bytes.toString(Charsets.ISO_8859_1).contains("duration"))
                    assertFalse(p2Bytes.toString(Charsets.ISO_8859_1).contains("onCueMark"))
                    val p2Tags = flvPacketBytes(p2Bytes)
                    val metadataTag = p2Tags.single { it[0] == 18.toByte() }
                    assertArrayEquals(ByteArray(4), metadataTag.copyOfRange(4, 8))
                    assertTrue(p2Tags.any { it.contentEquals(rolloverTag) })
                    assertFalse(splitResult.autoRemuxQueued)
                    assertEquals(1, recorder.segmentCount)
                    assertEquals(1, publishedEvents.get())

                    // Must STILL be on the exact same single TCP connection while recording p02!
                    awaitCondition {
                        recorder.stagingFileName?.endsWith("_p02.flv.recording") == true &&
                            recorder.segmentBytesWritten >= rolloverTag.size + gop2Tail.size + syntheticFlvHeader().size.toLong()
                    }
                    assertEquals("Seamless keyframe split must NOT reopen HTTP connection", 1, connections.get())
                } finally {
                    withContext(NonCancellable) { withTimeout(5_000L) { job.cancelAndJoin() } }
                    api.close()
                }

                val videos = LiveVideoRecorder.listRecordedVideos(dir).sortedBy { it.name }
                assertEquals(2, videos.size)
                assertTrue(videos[0].name.endsWith("_p01.flv"))
                assertTrue(videos[1].name.endsWith("_p02.flv"))

                // Both p01 and p02 must be 100% self-contained valid FLV files that remux cleanly to MP4!
                val mp4Part1 = FlvToMp4Remuxer.remux(File(videos[0].absolutePath))
                val mp4Part2 = FlvToMp4Remuxer.remux(File(videos[1].absolutePath))
                assertTrue(mp4Part1.isFile && mp4Part1.length() > 500)
                assertTrue(mp4Part2.isFile && mp4Part2.length() > 500)

                assertEquals(listOf(3, 3), mp4SampleCounts(mp4Part1))
                assertEquals(listOf(2, 2), mp4SampleCounts(mp4Part2))
                val actualTail = flvPacketBytes(File(videos[1].absolutePath).readBytes()).takeLast(4)
                val expectedTail = flvPacketBytes(syntheticFlvHeader() + rolloverTag + gop2Tail)
                expectedTail.zip(actualTail).forEach { (expected, actual) -> assertArrayEquals(expected, actual) }
            }
        }
    }

    @Test
    fun videoStopPauseAndInterruptedKeyframeReportSavedWithoutSeamlessSuccess() = runBlocking {
        val start = 1733333330000L
        val initial = syntheticFlvHeader() + videoTag(0, 0, 0, avcConfig(), true) +
            flvTag(18, 0, hex("020009") + "onCueMark".toByteArray()) +
            videoTag(100, 1, 0, nalSample(0x65, 5_000), true)
        val nextKeyframe = videoTag(600, 1, 17, nalSample(0x65, 5_000), true)
        for (action in listOf("stop", "pause", "partial", "create-failure")) {
            val dir = tempFolder.newFolder("video-cut-$action")
            val keyframe = CountDownLatch(1)
            val disconnect = CountDownLatch(1)
            val wifi = AtomicBoolean(true)
            val wake = Channel<Unit>(Channel.CONFLATED)
            localStreamServer { _, socket ->
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(initial)
                out.flush()
                if (action in setOf("partial", "create-failure")) {
                    if (keyframe.await(5, TimeUnit.SECONDS)) {
                        out.write(nextKeyframe, 0, 19)
                        out.flush()
                        disconnect.await(5, TimeUnit.SECONDS)
                    }
                } else {
                    while (socket.getInputStream().read() != -1) Unit
                }
            }.use { server ->
                val api = syntheticVideoApi(server.localPort)
                val stagingDir = File(dir, ".recording")
                val recorder = LiveVideoRecorder(
                    dir, api, AppConfig(videoWifiOnly = true),
                    isUnmeteredWifi = wifi::get, freeBytesProvider = { Long.MAX_VALUE }, wakeupChannel = wake,
                    onSegmentPublished = if (action == "create-failure") {
                        { check(stagingDir.delete()); stagingDir.writeText("force file creation failure") }
                    } else null,
                )
                val job = launch { recorder.recordBroadcast(RoomStatus(42, 99, "anchor", action, "", "", 1, start), start) }
                try {
                    awaitCondition { recorder.isSplitReady && recorder.segmentBytesWritten >= initial.size.toLong() }
                    val result = async { recorder.splitSegmentNow() }
                    awaitCondition { recorder.isSplitting }
                    when (action) {
                        "stop" -> job.cancel()
                        "pause" -> { wifi.set(false); wake.trySend(Unit) }
                        "create-failure" -> keyframe.countDown()
                        else -> {
                            keyframe.countDown()
                            awaitCondition { recorder.stagingFileName?.endsWith("_p02.flv.recording") == true }
                            assertFalse(result.isCompleted)
                            disconnect.countDown()
                        }
                    }
                    val split = withTimeout(5_000L) { result.await() }
                    assertEquals(
                        if (action in setOf("stop", "pause")) CutStatus.SAVED_ON_STOP_OR_PAUSE
                        else CutStatus.RECONNECT_SPLIT,
                        split.status,
                    )
                    assertArrayEquals(initial, requireNotNull(split.file).readBytes())
                    assertFalse(LiveVideoRecorder.listRecordedVideos(dir).any { it.name.endsWith("_p02.flv") })
                } finally {
                    disconnect.countDown()
                    job.cancelAndJoin()
                    api.close()
                }
            }
        }
    }

    @Test
    fun videoCutReconnectsOnMissingAudioConfigCodecChangesAndMultitrack() = runBlocking {
        val start = 1733333330000L
        for (case in listOf("audio", "fourcc", "config", "multitrack")) {
            val dir = tempFolder.newFolder("video-unsafe-$case")
            fun enhanced(dts: Long, flags: Int, name: String, data: ByteArray) =
                flvTag(9, dts, byteArrayOf(flags.toByte()) + name.toByteArray(Charsets.US_ASCII) + data)
            val beginning = if (case == "audio") {
                syntheticFlvHeader() + videoTag(0L, 0, 0, avcConfig(), true) +
                    videoTag(100L, 1, 0, nalSample(0x65, 5_000), true) + flvTag(8, 110L, hex("af011234"))
            } else {
                syntheticFlvHeader() + enhanced(0L, 0x90, "avc1", avcConfig()) +
                    enhanced(100L, 0x93, "avc1", nalSample(0x65, 5_000))
            }
            val incompatibleTag = when (case) {
                "audio" -> videoTag(300L, 1, 0, nalSample(0x65, 5_000), true)
                "fourcc" -> enhanced(300L, 0x93, "hvc1", nalSample(0x26, 5_000))
                "config" -> enhanced(300L, 0x90, "avc1", avcConfig() + byteArrayOf(0))
                else -> enhanced(300L, 0x96, "avc1", nalSample(0x65, 5_000))
            }
            val feed = CountDownLatch(1)
            val connects = AtomicInteger()
            localStreamServer { _, socket ->
                val connection = connects.incrementAndGet()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(beginning)
                out.flush()
                if (connection == 1 && feed.await(5, TimeUnit.SECONDS)) {
                    out.write(incompatibleTag)
                    out.flush()
                }
                while (socket.getInputStream().read() != -1) Unit
            }.use { server ->
                val api = syntheticVideoApi(server.localPort)
                val recorder = LiveVideoRecorder(
                    dir, api, AppConfig(), freeBytesProvider = { Long.MAX_VALUE },
                    noConfigSplitTimeoutMs = 0L,
                )
                val job = launch { recorder.recordBroadcast(RoomStatus(42, 99, "anchor", case, "", "", 1, start), start) }
                try {
                    awaitCondition { recorder.segmentBytesWritten >= beginning.size.toLong() }
                    val split = async { recorder.splitSegmentNow() }
                    awaitCondition { recorder.isSplitting }
                    feed.countDown()
                    val result = withTimeout(5_000L) { split.await() }
                    assertEquals(CutStatus.RECONNECT_SPLIT, result.status)
                    assertArrayEquals(beginning, requireNotNull(result.file).readBytes())
                    awaitCondition { connects.get() == 2 && recorder.stagingFileName?.endsWith("_p02.flv.recording") == true }
                } finally {
                    job.cancelAndJoin()
                    api.close()
                }
            }
        }
    }

    private fun syntheticVideoApi(port: Int): BiliApiClient {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host == "127.0.0.1") return@addInterceptor chain.proceed(request)
            val data = playData(playCodec("avc", "http://127.0.0.1:$port"))
            Response.Builder().request(request).protocol(HttpProtocol.HTTP_1_1).code(200).message("OK")
                .body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
        }.build()
        return BiliApiClient(client = client)
    }

    @Test
    fun cutOperationStopsWaitingAndLetsClaimedCommitFinish() {
        val waiting = CutOperation()
        var aborted = false
        assertTrue(waiting.registerWait { aborted = true })
        waiting.stopWaiting()
        assertTrue(aborted)
        assertFalse(waiting.beginCommit())
        assertFalse(waiting.registerWait { error("Stopped cut registered") })

        val committing = CutOperation()
        assertTrue(committing.registerWait { error("Committing cut was cancelled") })
        assertTrue(committing.beginCommit())
        committing.stopWaiting()
        assertTrue(committing.beginCommit())
    }

    @Test
    fun videoCutPointGuardsAgainstDtsResetWhilePreservingNormalMediaClock() {
        val baseWall = 1_733_333_330_000L
        val normal = VideoCutPoint(
            firstMediaDts = 5_000_000L,
            firstMediaWallClockMs = baseWall,
            keyframeDts = 5_060_000L,
            observedWallClockMs = baseWall + 64_000L, // 4s CDN buffer lag
        )
        assertEquals(baseWall + 60_000L, normal.wallClockMs)

        // 32-bit FLV timestamp wrap around 0xFFFFFFFF -> 0
        val wrapped = VideoCutPoint(
            firstMediaDts = 0xFFFF_F000L,
            firstMediaWallClockMs = baseWall,
            keyframeDts = 0x0000_1000L,
            observedWallClockMs = baseWall + 8_500L,
        )
        assertEquals(baseWall + 8_192L, wrapped.wallClockMs)

        // Mid-stream encoder/CDN DTS reset backwards by 30 minutes -> fallback to observedWallClockMs
        val resetBackward = VideoCutPoint(
            firstMediaDts = 1_800_000L,
            firstMediaWallClockMs = baseWall,
            keyframeDts = 0L,
            observedWallClockMs = baseWall + 30_000L,
        )
        assertEquals(baseWall + 30_000L, resetBackward.wallClockMs)

        // Wild forward DTS jump (+1 hour) -> fallback to observedWallClockMs
        val jumpForward = VideoCutPoint(
            firstMediaDts = 10_000L,
            firstMediaWallClockMs = baseWall,
            keyframeDts = 3_610_000L,
            observedWallClockMs = baseWall + 15_000L,
        )
        assertEquals(baseWall + 15_000L, jumpForward.wallClockMs)
    }

    @Test
    fun videoDisconnectPublishMarksCutOperationCommittedSoRacingStopPreservesFile() = runBlocking {
        val dir = tempFolder.newFolder("disconnect-commit-race")
        val start = 1_733_333_330_000L
        val initial = syntheticFlvHeader() + videoTag(0, 0, 0, avcConfig(), true) +
            videoTag(100, 1, 0, nalSample(0x65, 5_000), true)
        val dropStream = CountDownLatch(1)
        localStreamServer { _, socket ->
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(initial)
            out.flush()
            dropStream.await(5, TimeUnit.SECONDS)
        }.use { server ->
            val api = syntheticVideoApi(server.localPort)
            val recorder = LiveVideoRecorder(dir, api, AppConfig(), freeBytesProvider = { Long.MAX_VALUE })
            val job = launch { recorder.recordBroadcast(RoomStatus(42, 99, "anchor", "race", "", "", 1, start), start) }
            try {
                awaitCondition { recorder.isSplitReady && recorder.segmentBytesWritten >= initial.size.toLong() }
                val op = CutOperation()
                val split = async { recorder.splitSegmentNow(op) }
                awaitCondition { recorder.isSplitting }
                dropStream.countDown()
                val res = withTimeout(5_000L) { split.await() }
                assertEquals(CutStatus.SAVED_ON_DISCONNECT, res.status)
                assertNotNull(res.file)
                // Even if engine stop races in now, CutOperation was committed by publish-on-disconnect
                op.stopWaiting()
                assertTrue(op.beginCommit())
            } finally {
                dropStream.countDown()
                job.cancelAndJoin()
                api.close()
            }
        }
    }

    @Test
    fun roomCutTargetFromPreviousBroadcastCannotCutNewRecorder() = runBlocking {
        val dir = tempFolder.newFolder("cut-generation")
        val start = 1733333330L
        val liveStart = java.util.concurrent.atomic.AtomicLong(start)
        localStreamServer { _, socket ->
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(syntheticFlvHeader() + syntheticFlvTag())
            out.flush()
            while (socket.getInputStream().read() != -1) Unit
        }.use { server ->
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                if (request.url.host == "127.0.0.1") return@addInterceptor chain.proceed(request)
                val data = if (request.url.encodedPath.endsWith("getRoomPlayInfo")) {
                    playData(playCodec("avc", "http://127.0.0.1:${server.localPort}"))
                } else {
                    JSONObject("""{"room_id":42,"uid":99,"live_status":1,"live_time":${liveStart.get()},"title":"next"}""")
                }
                Response.Builder().request(request).protocol(HttpProtocol.HTTP_1_1).code(200).message("OK")
                    .body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
            }.build()
            val api = BiliApiClient(mapOf("buvid3" to "test"), client)
            val worker = RoomWorker(
                RoomConfig(42, alias = "anchor"), AppConfig(
                    recordVideo = true, recordDanmaku = false, liveCheckIntervalSec = 1, autoStopAfterLive = false,
                ), api, dir, RecorderLogger(File(dir, "logs")),
                useBatchPoller = false, videoDir = File(dir, "video"), freeBytesProvider = { Long.MAX_VALUE },
            )
            val job = launch { worker.run() }
            try {
                awaitCondition { worker.activeSessionSnapshot()?.videoReady == true }
                val old = requireNotNull(worker.captureCutTarget())
                liveStart.set(start + 600)
                awaitCondition {
                    worker.captureCutTarget()?.generation?.let { it > old.generation } == true &&
                        worker.activeSessionSnapshot()?.videoReady == true
                }
                val current = requireNotNull(worker.captureCutTarget())
                assertTrue(old.recorder !== current.recorder)
                val result = withTimeout(1_000) { worker.cutActiveSession(CutMode.VIDEO_ONLY, old) }
                assertEquals(CutStatus.FAILED, result.status)
                assertTrue(result.videoError.contains("本场直播已结束"))
                assertFalse(current.recorder!!.isSplitting)
            } finally {
                job.cancelAndJoin()
                api.close()
            }
        }
    }

    @Test
    fun xmlSessionWriterSupportsSnapshotSplitDeduplicationAndCrashRecovery() {
        val outDir = tempFolder.newFolder("xml_midcut")
        val broadcastStart = 1733333330000L
        val cutTime = broadcastStart + 60_000L
        val endTime = broadcastStart + 120_000L

        val writer = XmlSessionWriter.openOrResume(
            outputDir = outDir,
            roomId = 1967212929,
            uid = 1848752274L,
            userName = "沐毛Meme",
            roomTitle = "中途截断测试",
            area = "网游",
            parentArea = "网游",
            liveStartMs = broadcastStart,
            flushIntervalMs = 5_000L,
        )

        val d1 = ParsedEvent.Danmaku(broadcastStart + 5_000L, 16777215, "101", "观众1", "第一段弹幕1", "k1")
        val d2 = ParsedEvent.Danmaku(broadcastStart + 25_000L, 16777215, "102", "观众2", "第一段弹幕2", "k2")
        assertTrue(writer.writeEvent(d1))
        assertTrue(writer.writeEvent(d2))

        // 1. Non-destructive snapshot does NOT reset counters or segment index
        val snapFile = writer.exportSnapshot(broadcastStart + 30_000L)
        assertTrue(snapFile.isFile)
        assertTrue(snapFile.name.contains("_snap") && snapFile.name.endsWith(".xml"))
        assertEquals(0, writer.completedSegments)
        assertEquals(2, writer.totalDanmakuCount)
        assertEquals(2, writer.meta.danmakuCount)
        val snapText = snapFile.readText(StandardCharsets.UTF_8)
        assertTrue(snapText.contains("第一段弹幕1") && snapText.contains("第一段弹幕2"))
        assertTrue(snapText.contains("p=\"5.000,"))

        // 2. True mid-recording split creates _p01.xml and rolls staging cleanly into Part 2
        val part1File = writer.splitSegment(cutTime)
        assertTrue(part1File.isFile)
        assertTrue(part1File.name.endsWith("_p01.xml"))
        assertEquals(1, writer.completedSegments)
        assertEquals(2, writer.meta.segmentIndex)
        assertEquals(0, writer.meta.danmakuCount)
        assertEquals(2, writer.totalDanmakuCount)
        val p1Doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(part1File)
        assertEquals(2, p1Doc.getElementsByTagName("d").length)

        // Duplicate event right across cut boundary must be deduplicated
        assertFalse(writer.writeEvent(d2))

        // New event in Part 2 must have relSec relative to cutTime (15.000s, NOT 75.000s)
        val d3 = ParsedEvent.Danmaku(cutTime + 15_000L, 16777215, "103", "观众3", "第二段弹幕1", "k3")
        assertTrue(writer.writeEvent(d3))
        assertEquals(1, writer.meta.danmakuCount)
        assertEquals(3, writer.totalDanmakuCount)

        // 3. Finalize produces _p02.xml cleanly aligned with _p01.xml
        val part2File = writer.finalizeSession(endTime)
        assertTrue(part2File.isFile)
        assertTrue(part2File.name.endsWith("_p02.xml"))
        val p2Text = part2File.readText(StandardCharsets.UTF_8)
        assertFalse(p2Text.contains("第一段弹幕1"))
        assertTrue(p2Text.contains("第二段弹幕1"))
        assertTrue(p2Text.contains("p=\"15.000,"))

        // 4. Simulated OS kill after a split: openOrResume matches via broadcastStartTimeMs and preserves Part 2
        val crashDir = tempFolder.newFolder("xml_midcut_crash")
        val wCrash = XmlSessionWriter.openOrResume(
            outputDir = crashDir,
            roomId = 777,
            uid = 888L,
            userName = "主播",
            roomTitle = "保活恢复测试",
            area = "",
            parentArea = "",
            liveStartMs = broadcastStart,
            flushIntervalMs = 5_000L,
        )
        wCrash.writeEvent(d1)
        val crashP1 = wCrash.splitSegment(cutTime)
        assertTrue(crashP1.name.endsWith("_p01.xml"))
        wCrash.writeEvent(d3)
        wCrash.flushEvents()
        // Do NOT finalize wCrash (simulate OS kill), then resume with the original broadcastStart!
        val activeKeys = setOf(XmlSessionWriter.makeSessionKey(777, broadcastStart))
        val recovered = XmlSessionWriter.recoverOrphanedSessions(
            outputDir = crashDir,
            activeSessionKeys = activeKeys,
            activeRoomIds = setOf(777),
            activeRoomLiveStartMs = mapOf(777 to broadcastStart),
            statusQuerySucceeded = true,
        )
        assertTrue("Active Part 2 session must NOT be falsely treated as orphan", recovered.isEmpty())
        val resumed = XmlSessionWriter.openOrResume(
            outputDir = crashDir,
            roomId = 777,
            uid = 888L,
            userName = "主播",
            roomTitle = "保活恢复测试",
            area = "",
            parentArea = "",
            liveStartMs = broadcastStart,
            flushIntervalMs = 5_000L,
        )
        assertEquals(2, resumed.meta.segmentIndex)
        assertEquals(cutTime, resumed.liveStartMs)
        assertEquals(broadcastStart, resumed.broadcastStartMs)
        assertEquals(2, resumed.totalDanmakuCount)
        val crashP2 = resumed.finalizeSession(endTime)
        assertTrue(crashP2.name.endsWith("_p02.xml"))
        assertTrue(crashP2.readText(StandardCharsets.UTF_8).contains("p=\"15.000,"))
    }

    private fun openCutTestWriter(
        output: File,
        start: Long,
        provisional: Boolean = false,
        fault: ((String) -> Unit)? = null,
    ) = XmlSessionWriter.openOrResume(
        output, 42, 99, "anchor", "cut", "", "", start, provisional,
        flushIntervalMs = 60_000L, fault = fault,
    )

    private fun cutTestEvent(timestamp: Long, id: String) =
        ParsedEvent.Danmaku(timestamp, 16777215, "99", "viewer", id, id)

    @Test
    fun xmlMetadataFailureRestoresExactBytesAndRetriesWithoutDuplicateParts() {
        val start = 1733333330000L
        for (checkpoint in listOf("before-frozen-metadata", "before-active-metadata")) {
            for (partition in listOf(false, true)) {
                val dir = tempFolder.newFolder("rollback-$checkpoint-$partition")
                var fail = true
                val writer = openCutTestWriter(dir, start) {
                    if (fail && it == checkpoint) throw IOException("No space left on device")
                }
                val events = (0..115).map { cutTestEvent(start + it, "事件-$it-🎬") }
                events.forEach { assertTrue(writer.writeEvent(it)) }
                val staging = File(dir, ".recording")
                val active = File(staging, "${writer.meta.sessionKey}.events.jsonl")
                val original = active.readBytes()
                assertThrows(IOException::class.java) { writer.splitSegment(start + 50L, partition) }
                assertArrayEquals(original, active.readBytes())
                assertEquals(0, writer.meta.segmentIndex)
                assertEquals(events.size, writer.totalDanmakuCount)
                assertFalse(writer.writeEvent(events.last()))
                assertEquals(2, staging.listFiles()!!.size)
                fail = false
                val first = writer.splitSegment(start + 50L, partition)
                val last = writer.finalizeSession(start + 500L)
                val parts = listOf(first, last).map { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
                val all = parts.flatMap { doc ->
                    val nodes = doc.getElementsByTagName("d")
                    (0 until nodes.length).map { nodes.item(it).textContent }
                }
                assertEquals(events.map { it.body }, all)
                assertTrue(staging.listFiles()!!.isEmpty())
            }
        }
    }

    @Test
    fun xmlCutReplaysBothCrashWindowsAndPreservesSegmentNumbersAndCounts() {
        class ProcessKilled : Error()
        val start = 1733333330000L
        val cut = start + 1_000L
        for (checkpoint in listOf("before-frozen-metadata", "before-active-metadata", "before-xml-publish")) {
            for (scanFirst in listOf(false, true)) {
                val dir = tempFolder.newFolder("$checkpoint-$scanFirst")
                val writer = openCutTestWriter(dir, start) { if (it == checkpoint) throw ProcessKilled() }
                val before = cutTestEvent(cut - 1L, "old")
                val boundary = cutTestEvent(cut, "boundary")
                assertTrue(writer.writeEvent(boundary))
                assertTrue(writer.writeEvent(before))
                assertThrows(ProcessKilled::class.java) { writer.splitSegment(cut, partitionByEventTime = true) }
                val staging = File(dir, ".recording")
                assertEquals(checkpoint != "before-xml-publish",
                    staging.listFiles()!!.any { it.name.endsWith(".cut.json") })
                assertEquals(checkpoint != "before-frozen-metadata",
                    staging.listFiles()!!.any { it.name.contains("_cut_") && it.name.endsWith(".meta.json") })
                if (scanFirst) {
                    val recovered = XmlSessionWriter.recoverOrphanedSessions(
                        dir, activeRoomIds = setOf(42), activeRoomLiveStartMs = mapOf(42 to start),
                    )
                    assertEquals(1, recovered.size)
                }
                val resumed = openCutTestWriter(dir, start)
                assertEquals(2, resumed.meta.segmentIndex)
                assertEquals(cut, resumed.liveStartMs)
                assertEquals(1, resumed.meta.priorDanmakuCount)
                assertEquals(1, resumed.meta.danmakuCount)
                assertEquals(2, resumed.totalDanmakuCount)
                assertFalse(resumed.writeEvent(before))
                assertFalse(resumed.writeEvent(boundary))
                assertTrue(XmlSessionWriter.recoverOrphanedSessions(dir, statusQuerySucceeded = false).isEmpty())
                val old = dir.listFiles()!!.single { it.name.endsWith("_p01.xml") }
                assertTrue(old.readText().contains(">old</d>"))
                assertFalse(old.readText().contains(">boundary</d>"))
                val next = resumed.finalizeSession(cut + 100L)
                assertTrue(next.name.endsWith("_p02.xml"))
                assertTrue(next.readText().contains("p=\"0.000,"))
                assertTrue(next.readText().contains(">boundary</d>"))
                assertTrue(staging.listFiles()!!.isEmpty())
            }
        }
    }

    @Test
    fun xmlFailedRollbackRetainsBothFilesAndReplaysAfterStorageRecovers() {
        val dir = tempFolder.newFolder("cut-restore-fails")
        val start = 1733333330000L
        val cut = start + 1_000L
        var fail = true
        val writer = openCutTestWriter(dir, start) {
            if (fail && it in setOf("before-active-metadata", "restore-original")) throw IOException(it)
        }
        writer.writeEvent(cutTestEvent(cut - 1, "before"))
        writer.writeEvent(cutTestEvent(cut, "at-cut"))
        val staging = File(dir, ".recording")
        val original = File(staging, "${writer.meta.sessionKey}.events.jsonl").readBytes()
        val failure = assertThrows(IOException::class.java) { writer.splitSegment(cut, partitionByEventTime = true) }
        assertEquals("restore-original", failure.suppressed.single().message)
        assertArrayEquals(original, staging.listFiles()!!.single { it.name.endsWith(".original.cut-work") }.readBytes())
        assertTrue(staging.listFiles()!!.single { it.name.endsWith(".next.cut-work") }.readText().contains("at-cut"))
        assertTrue(staging.listFiles()!!.any { it.name.endsWith(".cut.json") })
        fail = false
        assertTrue(writer.writeEvent(cutTestEvent(cut + 1, "resumed")))
        assertEquals(3, writer.totalDanmakuCount)
        val p1 = dir.listFiles()!!.single { it.name.endsWith("_p01.xml") }
        assertTrue(p1.readText().contains(">before</d>"))
        val p2 = writer.finalizeSession(cut + 2)
        assertTrue(p2.readText().contains(">at-cut</d>") && p2.readText().contains(">resumed</d>"))
    }

    @Test
    fun xmlDiskFullWriteAndInitialFlushRemainRetryableAndSnapshotCopyCleansUp() {
        val dir = tempFolder.newFolder("writer-disk-full")
        val start = 1733333330000L
        var failAt = "write-event"
        val writer = openCutTestWriter(dir, start) { if (it == failAt) throw IOException("No space left on device") }
        val event = cutTestEvent(start + 20L, "retry-me")
        val staging = File(dir, ".recording")
        val events = File(staging, "${writer.meta.sessionKey}.events.jsonl")
        assertThrows(IOException::class.java) { writer.writeEvent(event) }
        assertEquals(0, writer.totalDanmakuCount)
        assertEquals(0L, events.length())
        failAt = "flush"
        val accepted = (1..29).map { cutTestEvent(start + it, "accepted-$it") }
        accepted.forEach { assertTrue(writer.writeEvent(it)) }
        val acceptedBytes = events.readBytes()
        assertThrows(IOException::class.java) { writer.writeEvent(event) }
        assertThrows(IOException::class.java) { writer.splitSegment(start + 500L) }
        assertArrayEquals(acceptedBytes, events.readBytes())
        assertEquals(29, writer.totalDanmakuCount)
        failAt = "snapshot-copy"
        assertTrue(writer.writeEvent(event))
        assertFalse(writer.writeEvent(event))
        assertThrows(IOException::class.java) { writer.exportSnapshot(start + 500L) }
        assertFalse(staging.listFiles()!!.any { it.name.endsWith(".tmp") })
        failAt = ""
        val first = writer.splitSegment(start + 500L)
        assertTrue(first.readText().contains(">retry-me</d>"))
        assertEquals(30, writer.totalDanmakuCount)
        assertTrue(writer.finalizeSession(start + 1000L).name.endsWith("_p02.xml"))
    }

    @Test
    fun xmlCalibratesBroadcastAfterSplitWithoutMovingSegmentOrigin() {
        val start = 1733333330000L
        val provisional = start + 15 * 60_000L
        val cut = provisional + 500L
        val dir = tempFolder.newFolder("calibrate-after-cut")
        val writer = openCutTestWriter(dir, provisional, provisional = true)
        val first = writer.splitSegment(cut, partitionByEventTime = true)
        assertTrue(first.name.endsWith("_p01.xml"))
        assertTrue(writer.isBroadcastStartProvisional)
        assertTrue(writer.calibrateLiveStartTime(start))
        assertEquals(start, writer.broadcastStartMs)
        assertEquals(cut, writer.liveStartMs)
        assertFalse(writer.isBroadcastStartProvisional)
        assertTrue(XmlSessionWriter.recoverOrphanedSessions(
            dir, activeRoomIds = setOf(42), activeRoomLiveStartMs = mapOf(42 to start),
        ).isEmpty())
        val resumed = openCutTestWriter(dir, start)
        assertEquals(cut, resumed.liveStartMs)
        assertEquals(start, resumed.broadcastStartMs)
        assertTrue(resumed.writeEvent(cutTestEvent(cut + 10L, "calibrated")))
        val next = resumed.finalizeSession(cut + 100L)
        assertTrue(next.name.endsWith("_p02.xml"))
        assertTrue(next.readText().contains("p=\"0.010,"))
    }

    @Test
    fun xmlPartitionsOutOfOrderDanmakuScAndGiftsAtExactBoundary() {
        val start = 1733333330000L
        val cut = start + 1000L
        val writer = openCutTestWriter(tempFolder.newFolder("partition-all-events"), start)
        fun sc(time: Long, id: String) = ParsedEvent.SuperChat(id, time, "9", "sc", "30", id)
        fun gift(time: Long, id: String) = ParsedEvent.Gift(id, time, "9", "gift", id, 1, "gold", 10)
        val later = listOf(cutTestEvent(cut, "at-cut"), sc(cut + 1, "new-sc"), gift(cut, "new-gift"))
        val earlier = listOf(cutTestEvent(cut - 1, "before-cut"), sc(cut - 1, "old-sc"), gift(cut - 1, "old-gift"))
        later.zip(earlier).forEach { (new, old) ->
            assertTrue(writer.writeEvent(new))
            assertTrue(writer.writeEvent(old))
        }
        val p1 = writer.splitSegment(cut, partitionByEventTime = true).readText()
        assertEquals(listOf(1, 1, 1), listOf(writer.meta.danmakuCount, writer.meta.scCount, writer.meta.giftCount))
        assertEquals(listOf(1, 1, 1), listOf(writer.meta.priorDanmakuCount, writer.meta.priorScCount, writer.meta.priorGiftCount))
        (later + earlier).forEach { assertFalse(writer.writeEvent(it)) }
        val p2 = writer.finalizeSession(cut + 1_000).readText()
        for ((old, new) in listOf("before-cut" to "at-cut", "old-sc" to "new-sc", "old-gift" to "new-gift")) {
            assertTrue(p1.contains(old) && !p1.contains(new))
            assertTrue(p2.contains(new) && !p2.contains(old))
        }
    }

    @Test
    fun roomDanmakuStorageBackoffReportsPauseAndRetriesSameEvent() = runBlocking {
        val output = tempFolder.newFolder("room-storage-retry")
        val start = 1733333330000L
        val attempt = AtomicInteger()
        val api = BiliApiClient()
        try {
            val worker = RoomWorker(RoomConfig(42), AppConfig(), api, output, RecorderLogger(File(output, "logs")))
            val writer = openCutTestWriter(output, start) {
                if (it == "write-event" && attempt.incrementAndGet() == 1) throw IOException("ENOSPC")
            }
            val task = async { worker.retryDanmakuStorage { writer.writeEvent(cutTestEvent(start, "retained")) } }
            awaitCondition { worker.lastError.contains("存储写入失败") }
            assertEquals(0, writer.totalDanmakuCount)
            worker.notifyWakeup()
            assertTrue(withTimeout(3_000L) { task.await() })
            assertEquals(2, attempt.get())
            assertTrue(worker.lastError.isEmpty())
            assertTrue(writer.finalizeSession().readText().contains(">retained</d>"))
        } finally {
            api.close()
        }
    }

    @Test
    fun roomWorkerSynchronizedVideoAndDanmakuCutKeepsRecordingUninterrupted() = runBlocking {
        val dir = tempFolder.newFolder("sync_cut")
        val videoDir = File(dir, "video").apply { mkdirs() }
        val xmlDir = File(dir, "output").apply { mkdirs() }
        val start = 1733333330000L
        val baseDts = 5_000_000L
        val sendGop2 = CountDownLatch(1)
        val sendWsSecond = CountDownLatch(1)
        val offline = AtomicBoolean(false)
        val cdnConnections = AtomicInteger()

        val seqVideo = videoTag(0L, 0, 0, avcConfig(), true)
        val seqAudio = flvTag(8, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10))
        val gop1 = syntheticFlvHeader() + seqVideo + seqAudio +
            videoTag(baseDts, 1, 0, nalSample(0x65, 5_000), true) +
            flvTag(8, baseDts + 10, byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x10))
        val gop2 = videoTag(baseDts + 100, 1, 0, nalSample(0x65, 5_000), true) +
            flvTag(8, baseDts + 110, byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x10))

        val liveStatus = """{"room_id":42,"uid":99,"live_status":1,"live_time":1733333330,"title":"sync"}"""

        localStreamServer { _, socket ->
            cdnConnections.incrementAndGet()
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
            fun writeChunk(b: ByteArray) {
                out.write("${b.size.toString(16)}\r\n".toByteArray())
                out.write(b)
                out.write("\r\n".toByteArray())
                out.flush()
            }
            writeChunk(gop1)
            check(sendGop2.await(10, TimeUnit.SECONDS))
            writeChunk(gop2)
            while (socket.getInputStream().read() != -1) Unit
        }.use { cdn ->
            localStreamServer { request, socket ->
                val key = request.lineSequence().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                    .substringAfter(':').trim()
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                )
                val out = socket.getOutputStream()
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
                fun sendFrame(payload: ByteArray) {
                    out.write(byteArrayOf(0x82.toByte(), 126, (payload.size ushr 8).toByte(), payload.size.toByte()))
                    out.write(payload)
                    out.flush()
                }
                val auth = Protocol.packPacket("""{"code":0}""".toByteArray(), Protocol.OP_AUTH_REPLY, Protocol.PROTO_JSON)
                val msg1 = """{"cmd":"DANMU_MSG","info":[[0,1,25,16777215,1733333335000],"before cut",[99,"viewer"]]}"""
                sendFrame(auth + Protocol.packPacket(msg1.toByteArray(), Protocol.OP_SEND_MSG_REPLY, Protocol.PROTO_JSON))
                check(sendWsSecond.await(10, TimeUnit.SECONDS))
                val nowMs = System.currentTimeMillis() + 5_000L
                val msg2 = """{"cmd":"DANMU_MSG","info":[[0,1,25,16777215,$nowMs],"after cut",[99,"viewer"]]}"""
                sendFrame(Protocol.packPacket(msg2.toByteArray(), Protocol.OP_SEND_MSG_REPLY, Protocol.PROTO_JSON))
                while (socket.getInputStream().read() != -1) Unit
            }.use { ws ->
                val http = OkHttpClient.Builder().addInterceptor { chain ->
                    val req = chain.request()
                    val data = when (req.url.encodedPath) {
                        "/sub" -> return@addInterceptor chain.proceed(req.newBuilder().url("http://127.0.0.1:${ws.localPort}/sub").build())
                        "/room/v1/Room/room_init", "/room/v1/Room/get_info" ->
                            JSONObject(if (offline.get()) liveStatus.replace("\"live_status\":1", "\"live_status\":0") else liveStatus)
                        "/x/web-interface/nav" -> JSONObject("""{"wbi_img":{"img_url":"https://i.example/${"a".repeat(32)}.png","sub_url":"https://i.example/${"b".repeat(32)}.png"}}""")
                        "/xlive/web-room/v1/index/getDanmuInfo" -> JSONObject("""{"token":"token","host_list":[{"host":"test.example","wss_port":443}]}""")
                        "/xlive/web-room/v2/index/getRoomPlayInfo" -> playData(playCodec("avc", "http://127.0.0.1:${cdn.localPort}"))
                        else -> error("Unexpected API path: ${req.url.encodedPath}")
                    }
                    Response.Builder().request(req).protocol(HttpProtocol.HTTP_1_1).code(200)
                        .message("OK").body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
                }.build()
                val api = BiliApiClient(mapOf("buvid3" to "test"), http)
                try {
                    val worker = RoomWorker(
                        roomCfg = RoomConfig(42, alias = "anchor", recordDanmaku = true, recordVideo = true),
                        appCfg = AppConfig(recordDanmaku = true, recordVideo = true, liveCheckIntervalSec = 1, offlineGraceChecks = 1),
                        api = api,
                        outputDir = xmlDir,
                        logger = RecorderLogger(File(dir, "logs")),
                        useBatchPoller = false,
                        videoDir = videoDir,
                        freeBytesProvider = { Long.MAX_VALUE },
                    )
                    val job = launch { worker.run() }
                    try {
                        awaitCondition {
                            val s = worker.activeSessionSnapshot()
                            s != null && s.danmakuCount == 1 && s.videoRecording && s.videoSegmentBytes >= gop1.size.toLong()
                        }
                        val cutDeferred = async { worker.cutActiveSession(CutMode.BOTH_SYNC) }
                        awaitCondition { worker.activeSessionSnapshot()?.videoSplitting == true }
                        val duplicate = withTimeout(1_000L) { worker.cutActiveSession(CutMode.DANMAKU_SNAPSHOT) }
                        assertEquals(CutStatus.FAILED, duplicate.status)
                        assertTrue(duplicate.videoError.contains("正在切段"))
                        assertTrue(worker.activeSessionSnapshot()?.isCutting == true)
                        assertFalse(worker.activeSessionSnapshot()!!.canCut(CutMode.DANMAKU_SPLIT))
                        sendWsSecond.countDown()
                        awaitCondition { worker.activeSessionSnapshot()?.danmakuCount == 2 }
                        sendGop2.countDown()
                        val cutRes = withTimeout(5_000L) { cutDeferred.await() }
                        assertNotNull(cutRes.videoFile)
                        assertNotNull(cutRes.xmlFile)
                        assertTrue(cutRes.videoFile!!.name.endsWith("_p01.flv"))
                        assertTrue(cutRes.xmlFile!!.name.endsWith("_p01.xml"))
                        assertEquals(1, cdnConnections.get())

                        assertEquals(CutStatus.SEAMLESS, cutRes.status)
                        awaitCondition {
                            val s = worker.activeSessionSnapshot()
                            s != null && s.danmakuCount == 2 && s.danmakuSegmentCount == 1 && s.videoSegmentCount == 1
                        }
                        offline.set(true)
                        withTimeout(5_000L) { job.join() }
                    } finally {
                        withContext(NonCancellable) { withTimeout(2_000L) { job.cancelAndJoin() } }
                    }

                    val videos = LiveVideoRecorder.listRecordedVideos(videoDir).sortedBy { it.name }
                    val xmls = xmlDir.listFiles { f -> f.extension == "xml" }.orEmpty().sortedBy { it.name }
                    assertEquals(2, videos.size)
                    assertEquals(2, xmls.size)
                    assertTrue(videos[0].name.endsWith("_p01.flv") && videos[1].name.endsWith("_p02.flv"))
                    assertTrue(xmls[0].name.endsWith("_p01.xml") && xmls[1].name.endsWith("_p02.xml"))
                    assertTrue(xmls[0].readText().contains("before cut") && !xmls[0].readText().contains("after cut"))
                    assertTrue(xmls[1].readText().contains("after cut") && !xmls[1].readText().contains("before cut"))
                } finally {
                    api.close()
                }
            }
        }
    }

    @Test
    fun liveVideoRecorderManualSplitWithAutoMp4RemuxAndFallbackReconnect() = runBlocking {
        // Part A: manual mid-stream keyframe split with auto MP4 remux (deleteSource=true) on single TCP connection
        val storeA = ConfigStore(tempFolder.newFolder("manual_mp4"))
        val engineA = RecorderEngine(storeA, RecorderLogger(storeA.logsDir))
        val connectionsA = AtomicInteger()
        val sendGop2 = CountDownLatch(1)
        val start = 1733333330000L
        val baseDts = 12_000_000L
        val seqVideo = videoTag(0L, 0, 0, avcConfig(), true)
        val seqAudio = flvTag(8, 0L, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10))
        val gop1 = syntheticFlvHeader() + seqVideo + seqAudio +
            videoTag(baseDts, 1, 0, nalSample(0x65, 6_000), true) +
            flvTag(8, baseDts + 10, byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x10))
        val gop2 = videoTag(baseDts + 80, 1, 0, nalSample(0x65, 6_000), true) +
            flvTag(8, baseDts + 90, byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x10))

        localStreamServer { _, socket ->
            connectionsA.incrementAndGet()
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
            fun writeChunk(b: ByteArray) {
                out.write("${b.size.toString(16)}\r\n".toByteArray())
                out.write(b)
                out.write("\r\n".toByteArray())
                out.flush()
            }
            writeChunk(gop1)
            check(sendGop2.await(10, TimeUnit.SECONDS))
            writeChunk(gop2)
            while (socket.getInputStream().read() != -1) Unit
        }.use { server ->
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val data = playData(playCodec("avc", "http://127.0.0.1:${server.localPort}"))
                Response.Builder().request(chain.request()).protocol(HttpProtocol.HTTP_1_1).code(200)
                    .message("OK").body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
            }.build()
            val api = BiliApiClient(client = http)
            val jobScope = CoroutineScope(Dispatchers.IO)
            val recorder = LiveVideoRecorder(
                videoDir = storeA.videoDir,
                api = api,
                appCfg = AppConfig(videoOutputFormat = "mp4", videoKeepFlvAfterRemux = false, videoSplitSizeMb = 100),
                freeBytesProvider = { Long.MAX_VALUE },
                enqueueRemux = { file, delete -> jobScope.launch { engineA.remuxFlvToMp4(file, delete) } },
            )
            val job = launch { recorder.recordBroadcast(RoomStatus(42, 99, "anchor", "automp4", "", "", 1, start), start) }
            try {
                awaitCondition { recorder.isActivelyRecording && recorder.segmentBytesWritten >= gop1.size.toLong() }
                val splitDeferred = async { recorder.splitSegmentNow() }
                awaitCondition { recorder.isSplitting }
                sendGop2.countDown()
                val splitRes = withTimeout(5_000L) { splitDeferred.await() }
                assertTrue(splitRes.autoRemuxQueued)
                assertEquals(1, connectionsA.get())
                // p01.mp4 must finish in background while p02 is STILL recording on the same TCP stream!
                awaitCondition {
                    recorder.stagingFileName?.endsWith("_p02.flv.recording") == true &&
                        engineA.listRecordedVideos().any { it.name.endsWith("_p01.mp4") }
                }
                assertEquals(1, connectionsA.get())
            } finally {
                withContext(NonCancellable) { withTimeout(5_000L) { job.cancelAndJoin() } }
                api.close()
            }
            val names = engineA.listRecordedVideos().map { it.name.substringAfter("_automp4_") }.toSet()
            assertEquals(setOf("p01.mp4", "p02.mp4"), names)
        }

        // Part B: fallback reconnect-split when a stream lacks video sequence config / keyframes
        val dirB = tempFolder.newFolder("fallback_split")
        val connectionsB = AtomicInteger()
        val releaseFeed = CountDownLatch(1)
        val audioOnlyChunk = flvTag(8, 1000L, byteArrayOf(0xAF.toByte(), 0x01) + ByteArray(6_000) { 0x33 })
        val fallbackStream = syntheticFlvHeader() + audioOnlyChunk
        localStreamServer { _, socket ->
            val conn = connectionsB.incrementAndGet()
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
            fun writeChunk(b: ByteArray) {
                out.write("${b.size.toString(16)}\r\n".toByteArray())
                out.write(b)
                out.write("\r\n".toByteArray())
                out.flush()
            }
            writeChunk(fallbackStream)
            if (conn == 1) {
                check(releaseFeed.await(10, TimeUnit.SECONDS))
                // Trickle audio tags without any video config/keyframe so noConfigSplitTimeout triggers cleanly
                repeat(20) { i ->
                    Thread.sleep(25)
                    writeChunk(flvTag(8, 1100L + i * 25L, byteArrayOf(0xAF.toByte(), 0x01, 0x22, 0x33)))
                }
            }
            while (socket.getInputStream().read() != -1) Unit
        }.use { server ->
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val data = playData(playCodec("avc", "http://127.0.0.1:${server.localPort}"))
                Response.Builder().request(chain.request()).protocol(HttpProtocol.HTTP_1_1).code(200)
                    .message("OK").body(JSONObject().put("code", 0).put("data", data).toString().toResponseBody()).build()
            }.build()
            val api = BiliApiClient(client = http)
            val recorder = LiveVideoRecorder(
                videoDir = dirB,
                api = api,
                appCfg = AppConfig(videoOutputFormat = "flv", videoSplitSizeMb = 100),
                freeBytesProvider = { Long.MAX_VALUE },
                keyframeSplitTimeoutMs = 300L,
                noConfigSplitTimeoutMs = 120L,
                guardSplitTimeoutMs = 500L,
            )
            val job = launch { recorder.recordBroadcast(RoomStatus(42, 99, "anchor", "fallback", "", "", 1, start), start) }
            try {
                awaitCondition { recorder.isActivelyRecording && recorder.segmentBytesWritten >= fallbackStream.size.toLong() }
                val splitDeferred = async { recorder.splitSegmentNow() }
                awaitCondition { recorder.isSplitting }
                releaseFeed.countDown()
                val splitRes = withTimeout(5_000L) { splitDeferred.await() }
                assertEquals(CutStatus.RECONNECT_SPLIT, splitRes.status)
                val saved = requireNotNull(splitRes.file)
                assertTrue(saved.name.endsWith("_p01.flv"))
                assertTrue(saved.isFile && saved.length() >= 4_096L)
                // Recorder must immediately reconnect and open p02 cleanly!
                awaitCondition {
                    connectionsB.get() == 2 &&
                        recorder.stagingFileName?.endsWith("_p02.flv.recording") == true &&
                        recorder.segmentBytesWritten >= fallbackStream.size.toLong()
                }
            } finally {
                withContext(NonCancellable) { withTimeout(5_000L) { job.cancelAndJoin() } }
                api.close()
            }
            val videos = LiveVideoRecorder.listRecordedVideos(dirB).sortedBy { it.name }
            assertEquals(2, videos.size)
            assertTrue(videos[0].name.endsWith("_p01.flv") && videos[1].name.endsWith("_p02.flv"))
        }
    }
}
