package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol as HttpProtocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class RecorderPollingIntegrationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun knownRoomStartsRecordingThroughDirectFallbackWhenBatchKeepsReturning412() = runBlocking {
        verifyFallback(JSONObject().put("code", -412).put("message", "blocked"))
    }

    @Test
    fun knownRoomStartsRecordingThroughDirectFallbackWhenBatchOmitsItsUid() = runBlocking {
        verifyFallback(ok(JSONObject().put("200", status(20, 200, 0))))
    }

    private suspend fun verifyFallback(batchResponse: JSONObject) {
        val clock = AtomicLong(10_000)
        val batchCalls = AtomicInteger()
        val directCalls = AtomicInteger()
        val store = store(RoomConfig(10, 100, alias = "One"), RoomConfig(20, 200, alias = "Two"))
        val firstDirectOrphan = stage(store, 10, 100, "first direct status")
        val engine = engine(store, clock) { request ->
            when (request.url.encodedPath) {
                BATCH -> {
                    batchCalls.incrementAndGet()
                    batchResponse
                }
                INIT -> errorResponse()
                DIRECT -> if (request.roomId() == 10) {
                    val count = directCalls.incrementAndGet()
                    ok(status(10, 100, if (count == 1) 0 else 1))
                } else {
                    errorResponse()
                }
                else -> errorResponse()
            }
        }
        try {
            assertTrue(engine.startEngine())
            await { directCalls.get() == 1 && !firstDirectOrphan.exists() }
            assertFalse(engine.snapshot.value.isRecordingAny)
            // The next rejected/partial batch must wake the known UID's fallback again.
            clock.addAndGet(120_000)
            engine.triggerImmediateWakeup("alarm")
            await { engine.snapshot.value.activeSessions.any { it.roomId == 10 && it.danmakuReady } }
            assertTrue(batchCalls.get() >= 2)
            assertEquals(2, directCalls.get())
        } finally {
            engine.stopEngine()
        }
    }

    @Test
    fun networkRecoveryQueuedDuringRequestSurvivesFollowingAlarmAndProbesBeforeDeadline() = runBlocking {
        val clock = AtomicLong(10_000)
        val batchCalls = AtomicInteger()
        val store = store(RoomConfig(10, 100, alias = "One"))
        lateinit var engine: RecorderEngine
        engine = engine(store, clock) { request ->
            when (request.url.encodedPath) {
                BATCH -> if (batchCalls.incrementAndGet() == 1) {
                    engine.triggerNetworkChanged("network_available")
                    engine.triggerImmediateWakeup("alarm")
                    throw UnknownHostException("synthetic outage")
                } else {
                    ok(JSONObject().put("100", status(10, 100, 0)))
                }
                else -> errorResponse()
            }
        }
        try {
            assertTrue(engine.startEngine())
            await { batchCalls.get() == 2 && !engine.snapshot.value.networkOffline }
            assertEquals(10_000L, clock.get())
        } finally {
            engine.stopEngine()
        }
    }

    @Test
    fun unknownUidAlarmRespectsDirectBackoffButNetworkRecoveryCanProbe() = runBlocking {
        val directCalls = AtomicInteger()
        val clock = AtomicLong(10_000)
        val store = store(RoomConfig(10, alias = "One"))
        val logger = RecorderLogger(store.logsDir)
        val engine = engine(store, clock, logger = logger) { request ->
            when (request.url.encodedPath) {
                DIRECT -> if (directCalls.incrementAndGet() == 1) throw UnknownHostException("unavailable")
                    else ok(status(10, 100, 0))
                else -> errorResponse()
            }
        }
        try {
            assertTrue(engine.startEngine())
            await { logger.recentLogs.value.any { it.contains("下次重试 10s") } }
            repeat(3) {
                engine.triggerImmediateWakeup("alarm")
                delay(30)
            }
            assertEquals(1, directCalls.get())
            engine.triggerNetworkChanged("network_available")
            await { directCalls.get() == 2 }
            assertEquals(10_000L, clock.get())
        } finally {
            engine.stopEngine()
        }
    }

    @Test
    fun offlineColdStartWithNoKnownUidKeepsOfflineStateAndRecoversOnFirstDirectResponse() = runBlocking {
        val online = AtomicBoolean(false)
        val clock = AtomicLong(10_000)
        val store = store(RoomConfig(10, alias = "One"))
        val orphan = stage(store, 10, 100, "offline cold start")
        val directCalls = AtomicInteger()
        val logger = RecorderLogger(store.logsDir)
        val engine = engine(store, clock, online::get, logger) { request ->
            if (request.url.encodedPath == DIRECT) {
                directCalls.incrementAndGet()
                ok(status(10, 100, 0))
            } else errorResponse()
        }
        try {
            assertTrue(engine.startEngine())
            await { logger.recentLogs.value.any { it.contains("已暂停高频轮询") } }
            engine.triggerImmediateWakeup("alarm")
            assertTrue(engine.snapshot.value.networkOffline)
            assertEquals(0, directCalls.get())
            assertTrue(orphan.isFile)
            online.set(true)
            engine.triggerNetworkChanged("network_available")
            engine.triggerImmediateWakeup("alarm")
            await { !orphan.exists() && !engine.snapshot.value.networkOffline }
            assertEquals(1, directCalls.get())
            assertTrue(File(store.outputDir, engine.listRecordedFiles().single().name).readText().contains("offline cold start"))
        } finally {
            engine.stopEngine()
        }
    }

    @Test
    fun emptyAndPartialBatchResponsesKeepUnconfirmedXmlAndNeverFinalizeActiveWriter() = runBlocking {
        val clock = AtomicLong(10_000)
        val batchData = AtomicReference(JSONObject())
        val phase = AtomicInteger()
        val store = store(RoomConfig(10, 100, alias = "One"), RoomConfig(20, 200, alias = "Two"))
        val live = stage(store, 10, 100, "active broadcast")
        val orphan = stage(store, 20, 200, "unconfirmed broadcast")
        val logger = RecorderLogger(store.logsDir)
        val engine = engine(store, clock, logger = logger) { request ->
            when (request.url.encodedPath) {
                BATCH -> ok(batchData.get())
                DIRECT -> {
                    if (phase.get() > 0 && request.roomId() == 10) ok(status(10, 100, 1))
                    else errorResponse()
                }
                else -> errorResponse()
            }
        }
        try {
            assertTrue(engine.startEngine())
            await { logger.recentLogs.value.count { it.contains("直播间状态轮询失败") } >= 2 }
            assertTrue(live.exists() && orphan.exists())
            assertTrue(engine.listRecordedFiles().isEmpty())

            phase.set(1)
            batchData.set(JSONObject().put("100", status(10, 100, 1))
                .put("200", JSONObject().put("room_id", 20))) // Failed to provide live_status.
            clock.addAndGet(120_000)
            engine.triggerImmediateWakeup("alarm")
            await { engine.snapshot.value.activeSessions.any { it.roomId == 10 && it.danmakuReady } }
            assertTrue(live.exists() && orphan.exists())
            assertTrue(engine.listRecordedFiles().isEmpty())

            batchData.set(JSONObject().put("200", status(20, 200, 0)))
            clock.addAndGet(120_000)
            engine.triggerImmediateWakeup("alarm")
            await { !orphan.exists() }
            assertTrue(live.exists())
            assertTrue(engine.snapshot.value.activeSessions.any { it.roomId == 10 && it.danmakuReady })
            assertTrue(File(engine.listRecordedFiles().single().absolutePath).readText().contains("unconfirmed broadcast"))
        } finally {
            engine.stopEngine()
        }
    }

    @Test
    fun unresolvedIdentitiesAndInvalidDirectResponsesCannotConfirmOrphans() = runBlocking {
        val directCalls = AtomicInteger()
        val batchCalls = AtomicInteger()
        val clock = AtomicLong(10_000)
        val store = store(RoomConfig(10, alias = "One"), RoomConfig(20, alias = "Two"))
        val first = stage(store, 10, 100, "first room")
        val second = stage(store, 20, 200, "second room")
        val engine = engine(store, clock) { request ->
            when (request.url.encodedPath) {
                DIRECT -> {
                    directCalls.incrementAndGet()
                    ok(JSONObject().put("room_id", request.roomId()))
                }
                BATCH -> {
                    batchCalls.incrementAndGet()
                    ok(JSONObject())
                }
                else -> errorResponse()
            }
        }
        try {
            assertTrue(engine.startEngine())
            await { directCalls.get() == 2 }
            assertEquals(0, batchCalls.get())
            assertTrue(first.isFile && second.isFile)
            assertTrue(engine.listRecordedFiles().isEmpty())
        } finally {
            engine.stopEngine()
        }
    }

    @Test fun handoffFinalizesOnlySelectedRoom() = runBlocking {
        val store = store(RoomConfig(10,100,"One"),RoomConfig(20,200,"Two"))
        val engine = engine(store, AtomicLong(10000)) { request ->
            when (request.url.encodedPath) {
                BATCH -> ok(JSONObject().put("100",status(10,100,1)).put("200",status(20,200,1)))
                DIRECT -> ok(status(request.roomId(),request.roomId()*10L,1))
                else -> errorResponse()
            }
        }
        try {
            assertTrue(engine.startEngine())
            await { engine.snapshot.value.activeSessions.count { it.danmakuReady } == 2 }
            assertFalse(engine.handoff(30))
            assertTrue(engine.handoff(10))
            assertFalse(engine.handoff(10))
            assertEquals(listOf(20),engine.snapshot.value.activeSessions.map { it.roomId })
            assertEquals(listOf(20),store.loadConfig().rooms.filter { it.enabled }.map { it.roomId })
            val published = store.outputDir.listFiles()!!.single { it.extension == "xml" }
            assertTrue(published.readText().trimEnd().endsWith("</i>"))
        } finally {
            engine.stopEngine()
        }
    }

    private fun store(vararg rooms: RoomConfig): ConfigStore = ConfigStore(temp.newFolder()).apply {
        saveConfig(AppConfig(rooms = rooms.toList(), pollIntervalSec = 5, autoStopAfterLive = false))
    }

    private fun engine(
        store: ConfigStore,
        clock: AtomicLong,
        online: () -> Boolean = { true },
        logger: RecorderLogger = RecorderLogger(store.logsDir),
        respond: (Request) -> JSONObject,
    ): RecorderEngine {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(HttpProtocol.HTTP_1_1).code(200).message("OK")
                .body(respond(request).toString().toResponseBody()).build()
        }.build()
        return RecorderEngine(
            store, logger, hasInternetNetwork = online, pollClock = clock::get,
            apiFactory = { BiliApiClient(it + ("buvid3" to "test"), http) },
        )
    }

    private fun stage(store: ConfigStore, room: Int, uid: Long, text: String): File {
        val staging = File(store.outputDir, XmlSessionWriter.STAGING_DIR_NAME).apply { mkdirs() }
        val key = XmlSessionWriter.makeSessionKey(room, LIVE_START)
        val now = LIVE_START + 10_000L
        val metadata = SessionMetadata(
            key, "Room $room", uid, room, "Fixture", "", "", LIVE_START, false, LIVE_START, now, danmakuCount = 1,
        )
        File(staging, "$key.events.jsonl").writeText(
            """{"t":"d","ts_ms":$now,"color":16777215,"uid":"1","user":"u","body":"$text","dedup":"event"}""" + "\n",
        )
        return File(staging, "$key.meta.json").apply { writeText(metadata.toJson().toString()) }
    }

    private suspend fun await(condition: () -> Boolean) {
        withTimeout(8_000L) { while (!condition()) delay(10L) }
    }

    private fun Request.roomId(): Int = requireNotNull(url.queryParameter("room_id")).toInt()
    private fun ok(data: JSONObject) = JSONObject().put("code", 0).put("data", data)
    private fun errorResponse() = JSONObject().put("code", -400)
    private fun status(room: Int, uid: Long, live: Int) = JSONObject()
        .put("room_id", room).put("uid", uid).put("live_status", live).put("live_time", LIVE_START / 1000)

    companion object {
        private const val LIVE_START = 1_733_333_330_000L
        private const val BATCH = "/room/v1/Room/get_status_info_by_uids"
        private const val INIT = "/room/v1/Room/room_init"
        private const val DIRECT = "/room/v1/Room/get_info"
    }
}
