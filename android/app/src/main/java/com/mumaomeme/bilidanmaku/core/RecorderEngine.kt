package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class RecorderEngine(
    private val configStore: ConfigStore,
    val logger: RecorderLogger,
    private val isUnmeteredWifi: () -> Boolean = { true },
    private val freeBytesProvider: () -> Long = { configStore.videoDir.usableSpace },
    private val hasInternetNetwork: () -> Boolean = { true },
    private val pollClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val apiFactory: (Map<String, String>) -> BiliApiClient = { BiliApiClient(it) },
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private data class TrackedCut(val operation: CutOperation, val result: Deferred<CutResult>)
    private val inFlightCuts = ConcurrentHashMap<RoomWorker, TrackedCut>()

    private val _snapshot = MutableStateFlow(EngineSnapshot())
    val snapshot: StateFlow<EngineSnapshot> = _snapshot.asStateFlow()
    private val videoRemuxQueue = VideoRemuxQueue(engineScope) { paths ->
        _snapshot.update { it.copy(videoRemuxPaths = paths, videoFilesRevision = it.videoFilesRevision + 1) }
    }
    private val videoRecovery = engineScope.async {
        java.io.File(configStore.videoDir,".replay").deleteRecursively()
        val recovered = LiveVideoRecorder.recoverOrphanedVideos(configStore.videoDir, logger)
        if (recovered.isNotEmpty()) _snapshot.update { it.copy(videoFilesRevision = it.videoFilesRevision + 1) }
    }

    @Volatile private var runJob: Job? = null
    private val workers = CopyOnWriteArrayList<RoomWorker>()
    private val roomJobs = mutableMapOf<Int,Job>()
    private val handedOff = ConcurrentHashMap.newKeySet<Int>()

    suspend fun handoff(roomId: Int): Boolean = lifecycleMutex.withLock {
        val cfg = runningConfig ?: return@withLock false
        val id = workers.firstOrNull { it.realRoomId == roomId }?.roomCfg?.roomId ?: roomId
        if (!isRunning() || !cfg.rooms.any { it.roomId == id && it.enabled } || id in handedOff)
            return@withLock false
        fun disable(c: AppConfig) = c.copy(rooms = c.rooms.map { if (it.roomId == id) it.copy(enabled=false) else it })
        configStore.saveConfig(disable(configStore.loadConfig()))
        runningConfig = disable(cfg)
        val job = synchronized(roomJobs) {
            handedOff.add(id)
            roomJobs[id]
        }
        job?.cancel()
        job?.join()
        if (isRunning()) refreshSnapshot()
        true
    }

    private val pollerWakeup = Channel<Unit>(Channel.CONFLATED)
    private val networkRecoveryPending = AtomicBoolean()

    @Volatile
    private var runningConfig: AppConfig? = null

    @Volatile
    private var runningCookiesFingerprint: String? = null

    @Volatile
    var onAutoStopped: (() -> Unit)? = null

    @Volatile
    private var pollNetworkOffline: Boolean = false

    fun isRunning(): Boolean = runJob?.isActive == true

    fun isNetworkPollingOffline(): Boolean = pollNetworkOffline

    private fun logPollDecision(decision: PollLogDecision) {
        if (!decision.shouldLog) return
        when (decision.level) {
            "WARN" -> logger.warn("Engine", decision.message)
            "ERROR" -> logger.error("Engine", decision.message)
            else -> logger.info("Engine", decision.message)
        }
    }

    private fun setPollNetworkOffline(offline: Boolean, startedAt: Long) {
        if (pollNetworkOffline != offline) {
            pollNetworkOffline = offline
            refreshSnapshot(startedAt)
        }
    }

    fun triggerImmediateWakeup(reason: String) {
        if (!isRunning()) return
        logger.debug("Engine", "Triggering immediate wakeup ($reason)")
        pollerWakeup.trySend(Unit)
        for (w in workers) {
            if (reason == "alarm" && !w.isRecording && !((w.uid ?: 0L) <= 0L && hasInternetNetwork())) {
                continue
            }
            w.notifyWakeup()
        }
    }

    fun triggerNetworkChanged(reason: String) {
        if (!isRunning()) return
        logger.debug("Engine", "Triggering network change wakeup ($reason)")
        val recovered = reason == "network_available" || reason == "network_switched"
        if (recovered) networkRecoveryPending.set(true)
        pollerWakeup.trySend(Unit)
        for (w in workers) {
            w.notifyNetworkChanged(recovered)
        }
    }

    suspend fun startEngine(): Boolean = lifecycleMutex.withLock {
        if (runJob?.isActive == true) {
            refreshSnapshot()
            return false
        }
        drainCuts()
        runJob?.join()
        val cfg = configStore.loadConfig()
        logger.minLevel = cfg.logLevel
        val enabledRooms = cfg.rooms.filter {
            it.enabled && ((cfg.recordDanmaku && it.recordDanmaku) || (cfg.recordVideo && it.recordVideo))
        }
        if (enabledRooms.isEmpty()) {
            logger.warn("Engine", "No enabled rooms configured; cannot start")
            runningConfig = null
            runningCookiesFingerprint = null
            configStore.trySetDesiredRunning(false)
                .onFailure { logger.warn("Engine", "Failed to clear desired_running: ${it.message}") }
            setSnapshot(EngineSnapshot(running = false, statusText = "没有直播间启用录制轨道"))
            return false
        }

        val cookies = configStore.loadCookies()
        val fp = cookiesFingerprint(cookies)
        synchronized(roomJobs) { roomJobs.clear(); handedOff.clear() }
        runningConfig = cfg
        runningCookiesFingerprint = fp
        pollNetworkOffline = !hasInternetNetwork()
        networkRecoveryPending.set(false)
        pollerWakeup.tryReceive()
        configStore.trySetDesiredRunning(true)
            .onFailure { logger.warn("Engine", "Failed to persist desired_running: ${it.message}") }
        val startedAt = System.currentTimeMillis()
        runJob = engineScope.launch(start = CoroutineStart.LAZY) {
            runSupervisorLoop(cfg, cookies, enabledRooms, startedAt)
        }
        setSnapshot(
            EngineSnapshot(
                running = true,
                startedAtMs = startedAt,
                statusText = "正在初始化...",
                networkOffline = pollNetworkOffline,
                activeConfig = cfg,
                activeCookiesFingerprint = fp,
            )
        )
        runJob?.start()
        return true
    }

    suspend fun stopEngine() = lifecycleMutex.withLock {
        configStore.trySetDesiredRunning(false)
            .onFailure { logger.warn("Engine", "Failed to clear desired_running: ${it.message}") }
        withContext(NonCancellable) {
            drainCuts()
            runJob?.let {
                if (it.isActive) logger.info("Engine", "Stopping recorder engine gracefully...")
                it.cancel()
                it.join()
            }
        }
        runJob = null
        workers.clear()
        runningConfig = null
        runningCookiesFingerprint = null
        pollNetworkOffline = false
        setSnapshot(EngineSnapshot(running = false, statusText = "已停止"))
        logger.info("Engine", "Recorder engine stopped cleanly")
    }

    suspend fun restartEngine() {
        stopEngine()
        startEngine()
    }

    suspend fun haltForServiceDestroy() = lifecycleMutex.withLock {
        withContext(NonCancellable) {
            drainCuts()
            runJob?.let {
                if (it.isActive) logger.warn("Engine", "Service destroyed while running; halting engine loop cleanly")
                it.cancel()
                it.join()
            }
        }
        runJob = null
        workers.clear()
        runningConfig = null
        runningCookiesFingerprint = null
        pollNetworkOffline = false
        setSnapshot(EngineSnapshot(running = false, statusText = "后台服务已停止"))
    }

    private suspend fun runSupervisorLoop(
        cfg: AppConfig,
        cookies: Map<String, String>,
        enabledRooms: List<RoomConfig>,
        startedAt: Long,
    ) {
        val api = apiFactory(cookies)
        val pollTracker = PollBackoffTracker(baseIntervalMs = cfg.pollIntervalSec * 1000L)
        if (cookies["SESSDATA"].isNullOrBlank()) {
            logger.info("Engine", "Running in cookie-free anonymous mode (auto buvid3 + WBI)")
        } else {
            logger.info("Engine", "Loaded user cookie configuration (${cookies.size} keys)")
        }

        var stoppedNaturally = false
        var cancelled = false
        try {
            videoRecovery.await()
            val recoveredAtStartup = XmlSessionWriter.recoverOrphanedSessions(
                outputDir = configStore.outputDir,
                statusQuerySucceeded = false,
                logger = logger,
            )
            if (recoveredAtStartup.isNotEmpty()) notifyXmlPublished()
            val recoveredRooms = HashSet<Int>()
            fun recoverConfirmedRoom(status: RoomStatus) {
                // Each room passes this gate before its worker opens a writer.
                synchronized(recoveredRooms) {
                    if (!recoveredRooms.add(status.roomId)) return
                    val liveRooms = if (status.liveStatus == 1) setOf(status.roomId) else emptySet()
                    val recovered = XmlSessionWriter.recoverOrphanedSessions(
                        outputDir = configStore.outputDir,
                        activeRoomIds = liveRooms,
                        activeRoomLiveStartMs = if (liveRooms.isEmpty()) emptyMap()
                            else mapOf(status.roomId to status.liveStartTimeMs),
                        logger = logger,
                        confirmedRoomIds = setOf(status.roomId),
                    )
                    if (recovered.isNotEmpty()) notifyXmlPublished()
                }
            }
            if (cfg.recordDanmaku && enabledRooms.any { it.recordDanmaku } && hasInternetNetwork()) {
                runCatching { api.ensureWbi() }.onFailure {
                    if (it is CancellationException) throw it
                    logger.warn("Engine", "Initial WBI warmup failed (will retry on demand): ${it.message}")
                }
            }

            workers.clear()
            val workerList = enabledRooms.map { roomCfg ->
                RoomWorker(
                    roomCfg = roomCfg,
                    appCfg = cfg,
                    api = api,
                    outputDir = configStore.outputDir,
                    logger = logger,
                    useBatchPoller = true,
                    onStateChanged = { refreshSnapshot(startedAt) },
                    videoDir = configStore.videoDir,
                    isUnmeteredWifi = isUnmeteredWifi,
                    freeBytesProvider = freeBytesProvider,
                    enqueueVideoRemux = { file, deleteSource -> enqueueRecordedVideoRemux(file, deleteSource) },
                    onVideoSegmentPublished = {
                        _snapshot.update { it.copy(videoFilesRevision = it.videoFilesRevision + 1) }
                    },
                    onXmlPublished = { notifyXmlPublished() },
                    hasInternetNetwork = hasInternetNetwork,
                    isBatchPollerBackingOff = { pollTracker.isNetworkUnavailable },
                    pollClock = pollClock,
                    onReliableStatus = ::recoverConfirmedRoom,
                )
            }
            workers.addAll(workerList)

            coroutineScope {
                workerList.map { w -> launch { w.resolveIdentity() } }.forEach { it.join() }
            }

            suspend fun pollBatch() {
                val now = pollClock()
                if (!hasInternetNetwork()) {
                    if (!pollTracker.isNetworkUnavailable || pollTracker.canAttempt(now)) {
                        logPollDecision(pollTracker.onSystemOffline(now))
                    }
                    setPollNetworkOffline(true, startedAt)
                    return
                }
                if (networkRecoveryPending.getAndSet(false)) pollTracker.onNetworkAvailableSignal()
                if (!pollTracker.canAttempt(now)) return
                val candidates = workerList.filter { it.roomCfg.roomId !in handedOff && !it.isRecording && (it.uid ?: 0L) > 0L }
                    .mapNotNull { worker -> worker.uid?.let { worker to it } }
                if (candidates.isEmpty()) {
                    pollTracker.resetIdle(now)
                    setPollNetworkOffline(false, startedAt)
                    return
                }
                try {
                    val statuses = api.getStatusByUids(candidates.map { it.second })
                    logPollDecision(pollTracker.onPollSuccess(pollClock()))
                    setPollNetworkOffline(!hasInternetNetwork(), startedAt)
                    for ((worker, uid) in candidates) {
                        if (worker.isRecording) continue
                        val status = statuses[uid]
                        if (status == null) worker.notifyBatchPollFailure() else worker.notifyStatus(status)
                    }
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    val outcome = pollTracker.onPollFailure(err, pollClock())
                    logPollDecision(outcome.log)
                    setPollNetworkOffline(outcome.isNetworkOutage || !hasInternetNetwork(), startedAt)
                    if (outcome.shouldFallbackDirectPoll) {
                        candidates.forEach { (worker, _) -> if (!worker.isRecording) worker.notifyBatchPollFailure() }
                    }
                }
            }

            pollBatch()
            refreshSnapshot(startedAt)
            coroutineScope {
                val workerJobs = workerList.mapNotNull { w ->
                    synchronized(roomJobs) {
                        val id = w.roomCfg.roomId
                        if (id in handedOff) null else launch { w.run(identityResolved = true) }.also { roomJobs[id] = it }
                    }
                }
                val pollerJob = launch {
                    while (isActive) {
                        val waitMs = pollTracker.nextWaitMs(pollClock()).coerceAtLeast(1L)
                        withTimeoutOrNull(waitMs) { pollerWakeup.receive() }
                        if (isActive) pollBatch()
                    }
                }

                // Wait until all room workers complete (e.g., autoStopAfterLive triggered)
                workerJobs.forEach { it.join() }
                pollerJob.cancel()
            }
            stoppedNaturally = true
        } catch (_: CancellationException) {
            cancelled = true
        } catch (err: Throwable) {
            logger.error("Engine", "Supervisor loop crashed", err)
        } finally {
            pollNetworkOffline = false
            workers.clear()
            api.close()
            if (stoppedNaturally) {
                runningConfig = null
                runningCookiesFingerprint = null
                setSnapshot(EngineSnapshot(running = false, statusText = "本场已自动收尾停止"))
                configStore.trySetDesiredRunning(false)
                    .onFailure { logger.warn("Engine", "Failed to clear desired_running: ${it.message}") }
                logger.info("Engine", "All room workers completed; engine stopped cleanly")
                onAutoStopped?.invoke()
            } else if (!cancelled) {
                runningConfig = null
                runningCookiesFingerprint = null
                setSnapshot(EngineSnapshot(running = false, statusText = "异常停止，请重试"))
                onAutoStopped?.invoke()
            }
        }
    }

    private fun notifyXmlPublished() {
        _snapshot.update { it.copy(xmlFilesRevision = it.xmlFilesRevision + 1) }
    }

    private val capturing = java.util.concurrent.atomic.AtomicBoolean()
    suspend fun captureNow(): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (!capturing.compareAndSet(false,true)) return@withContext "正在保存抓拍"
        try {
            var error = ""
            val count = workers.count { worker ->
                runCatching { worker.capture() }.onFailure { error = it.message ?: "抓拍失败" }.getOrDefault(false)
            }
            if (count>0) "已保存 $count 组 MP4、XML 和 ASS  $error" else error.ifBlank { "等待回溯缓存就绪" }
        } finally { capturing.set(false) }
    }

    suspend fun markNow(now: Long = System.currentTimeMillis()): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        var failed = 0
        val results = workers.mapNotNull { worker ->
            runCatching { worker.bookmark(now) }.onFailure { failed++ }.getOrNull()
        }
        val saved = results.count { it }
        when {
            failed > 0 -> "已标记 $saved 个房间，$failed 个保存失败"
            saved > 0 -> "已标记 $saved 个直播间"
            results.isNotEmpty() -> "刚刚已标记"
            else -> "暂无正在录制的房间"
        }
    }

    @Synchronized
    fun refreshSnapshot(startedAtOverride: Long? = _snapshot.value.startedAtMs) {
        val sessions = workers.mapNotNull { it.activeSessionSnapshot() }
        val totalD = sessions.sumOf { it.danmakuCount }
        val totalSc = sessions.sumOf { it.scCount }
        val totalG = sessions.sumOf { it.giftCount }
        val isRec = sessions.isNotEmpty()
        val running = isRunning()
        setSnapshot(EngineSnapshot(
            running = running,
            startedAtMs = startedAtOverride,
            isRecordingAny = isRec,
            activeSessions = sessions,
            totalDanmaku = totalD,
            totalSc = totalSc,
            totalGift = totalG,
            statusText = "",
            totalVideoBytes = sessions.sumOf { it.videoBytesWritten },
            isRecordingDanmakuAny = sessions.any { it.danmakuEnabled && it.connected },
            isRecordingVideoAny = sessions.any { it.videoRecording },
            activeConfig = if (running) runningConfig else null,
            activeCookiesFingerprint = if (running) runningCookiesFingerprint else null,
            networkOffline = running && !isRec && pollNetworkOffline,
        ))
    }

    private fun setSnapshot(value: EngineSnapshot) {
        _snapshot.update {
            value.copy(
                videoRemuxPaths = it.videoRemuxPaths,
                videoFilesRevision = it.videoFilesRevision,
                xmlFilesRevision = it.xmlFilesRevision,
            )
        }
    }

    /**
     * Mid-recording cut for a specific room, executed on [engineScope] so UI lifecycle changes
     * (screen lock / rotation) never cancel an in-flight keyframe split or XML rollover.
     */
    suspend fun cutSession(roomId: Int, mode: CutMode): CutResult {
        val task = lifecycleMutex.withLock {
            val worker = workers.firstOrNull { it.realRoomId == roomId || it.roomCfg.roomId == roomId }
            if (!isRunning() || worker == null) return failedCut(roomId, mode, "未找到正在录制的直播间")
            if (inFlightCuts[worker]?.result?.isCompleted == false) {
                return failedCut(roomId, mode, "该直播间正在切段")
            }
            startCut(worker, mode, worker.captureCutTarget())
        }
        return awaitCut(task, roomId, mode)
    }

    suspend fun cutAllActiveSessions(mode: CutMode): List<CutResult> {
        val tasks = lifecycleMutex.withLock {
            if (!isRunning()) return emptyList()
            workers.mapNotNull { worker ->
                if (inFlightCuts[worker]?.result?.isCompleted == false) return@mapNotNull null
                val target = worker.captureReadyCutTarget(mode) ?: return@mapNotNull null
                target.status.roomId to startCut(worker, mode, target)
            }
        }
        return tasks.map { (roomId, task) -> awaitCut(task, roomId, mode) }
    }

    private fun startCut(worker: RoomWorker, mode: CutMode, target: RoomWorker.CutTarget?): Deferred<CutResult> {
        val operation = CutOperation()
        val task = engineScope.async(start = CoroutineStart.LAZY) { worker.cutActiveSession(mode, target, operation) }
        val tracked = TrackedCut(operation, task)
        inFlightCuts[worker] = tracked
        task.invokeOnCompletion { inFlightCuts.remove(worker, tracked) }
        task.start()
        return task
    }

    private suspend fun awaitCut(task: Deferred<CutResult>, roomId: Int, mode: CutMode): CutResult =
        try {
            task.await()
        } catch (err: CancellationException) {
            currentCoroutineContext().ensureActive()
            failedCut(roomId, mode, "录制引擎已停止切段请求")
        }

    private fun failedCut(roomId: Int, mode: CutMode, reason: String) =
        CutResult(roomId, roomId.toString(), mode, videoError = reason, status = CutStatus.FAILED)

    private suspend fun drainCuts() {
        val tasks = inFlightCuts.values.toList()
        tasks.forEach { it.operation.stopWaiting() }
        tasks.map { it.result }.joinAll()
    }

    suspend fun remuxFlvToMp4(
        flvFile: File,
        deleteSource: Boolean = false,
        onProgress: ((Float) -> Unit)? = null,
    ): File {
        videoRecovery.await()
        return enqueueRecordedVideoRemux(flvFile, deleteSource, onProgress).await()
    }

    internal fun enqueueRecordedVideoRemux(
        source: File,
        deleteSource: Boolean,
        onProgress: ((Float) -> Unit)? = null,
    ): Deferred<File> = videoRemuxQueue.enqueue(source, deleteSource, logger, onProgress)

    suspend fun deleteRecordedVideo(file: File): Boolean = videoRemuxQueue.deleteVideo(file)

    fun isVideoRemuxing(file: File): Boolean = videoRemuxQueue.isRemuxing(file)

    fun <T> withRecordedVideoAccess(file: File, action: (File) -> T): T =
        videoRemuxQueue.withFileAccess(file, action)

    suspend fun fetchRoomsLivePreview(): List<RoomLiveSnapshot> {
        val cfg = configStore.loadConfig()
        val cookies = configStore.loadCookies()
        val api = BiliApiClient(cookies)
        return try {
            val activeMap = workers.associateBy { it.roomCfg.roomId }
            val uids = cfg.rooms.mapNotNull { it.uid?.takeIf { u -> u > 0L } }
            val uidStatusMap = if (uids.isNotEmpty()) {
                runCatching { api.getStatusByUids(uids) }.getOrDefault(emptyMap())
            } else emptyMap()

            cfg.rooms.map { room ->
                val activeSession = activeMap[room.roomId]?.activeSessionSnapshot()
                val st = room.uid?.let { uidStatusMap[it] } ?: runCatching {
                    api.getRoomStatus(room.roomId, room.alias)
                }.getOrNull()

                if (st != null) {
                    RoomLiveSnapshot(
                        roomId = room.roomId,
                        uid = if (st.uid > 0L) st.uid else room.uid,
                        userName = room.alias.ifBlank { st.userName },
                        title = st.title,
                        area = st.area,
                        liveStatus = st.liveStatus,
                        liveStartTimeMs = st.liveStartTimeMs,
                        recording = activeSession != null,
                        danmakuCount = activeSession?.danmakuCount ?: 0,
                        scCount = activeSession?.scCount ?: 0,
                        giftCount = activeSession?.giftCount ?: 0,
                    )
                } else {
                    RoomLiveSnapshot(
                        roomId = room.roomId,
                        uid = room.uid,
                        userName = room.alias.ifBlank { room.roomId.toString() },
                        title = "",
                        area = "",
                        liveStatus = -1,
                        liveStartTimeMs = null,
                        recording = activeSession != null,
                        error = "网络查询失败",
                    )
                }
            }
        } finally {
            api.close()
        }
    }

    fun listRecordedVideos(): List<RecordedVideoInfo> = LiveVideoRecorder.listRecordedVideos(configStore.videoDir)

    fun listRecordedFiles(): List<RecordedFileInfo> {
        val outDir = configStore.outputDir
        if (!outDir.isDirectory) return emptyList()
        val files = outDir.listFiles { file ->
            file.isFile && file.name.endsWith(".xml", ignoreCase = true)
        } ?: return emptyList()

        return files.sortedByDescending { it.lastModified() }.map { f ->
            val head = runCatching {
                f.inputStream().use { ins ->
                    val buf = ByteArray(2048)
                    val read = ins.read(buf)
                    if (read > 0) String(buf, 0, read, StandardCharsets.UTF_8) else ""
                }
            }.getOrDefault("")
            val uname = extractXmlTag(head, "user_name")
            val title = extractXmlTag(head, "room_title")
            RecordedFileInfo(
                name = f.name,
                absolutePath = f.absolutePath,
                sizeBytes = f.length(),
                modifiedAtMs = f.lastModified(),
                userName = uname,
                roomTitle = title,
            )
        }
    }

    private fun extractXmlTag(head: String, tag: String): String {
        val regex = Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL)
        val raw = regex.find(head)?.groupValues?.get(1)?.trim().orEmpty()
        return raw.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
    }

    companion object {
        fun cookiesFingerprint(cookies: Map<String, String>): String {
            if (cookies["SESSDATA"].isNullOrBlank()) return "anon"
            val payload = cookies.entries
                .filter { it.key.isNotBlank() && it.value.isNotBlank() }
                .sortedBy { it.key }
                .joinToString(";") { "${it.key.trim()}=${it.value.trim()}" }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(payload.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
