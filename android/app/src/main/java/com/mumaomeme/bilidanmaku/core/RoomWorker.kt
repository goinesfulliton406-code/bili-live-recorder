package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.IOException
import kotlin.math.abs
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

class RoomWorker(
    val roomCfg: RoomConfig,
    private val appCfg: AppConfig,
    private val api: BiliApiClient,
    private val outputDir: java.io.File,
    private val logger: RecorderLogger,
    private val useBatchPoller: Boolean = true,
    private val onStateChanged: () -> Unit = {},
    private val videoDir: File = File(outputDir.parentFile ?: outputDir, "video"),
    private val isUnmeteredWifi: () -> Boolean = { true },
    private val freeBytesProvider: () -> Long = { videoDir.usableSpace },
    private val enqueueVideoRemux: ((File, Boolean) -> Job)? = null,
    private val onVideoSegmentPublished: ((File) -> Unit)? = null,
    private val onXmlPublished: ((File) -> Unit)? = null,
    private val hasInternetNetwork: () -> Boolean = { true },
    private val isBatchPollerBackingOff: () -> Boolean = { false },
    private val pollClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onReliableStatus: (RoomStatus) -> Unit = {},
) {
    @Volatile
    var realRoomId: Int = roomCfg.roomId
    @Volatile
    var uid: Long? = roomCfg.uid
    @Volatile
    var userName: String = roomCfg.alias
    @Volatile
    var isRecording: Boolean = false
    @Volatile
    var isConnected: Boolean = false
    @Volatile
    var reconnectCount: Int = 0
    @Volatile
    var liveNow: Boolean = false
    @Volatile
    var lastError: String = ""

    private val enableDanmaku = (appCfg.recordDanmaku && roomCfg.recordDanmaku) ||
        (appCfg.replayMinutes > 0 && appCfg.recordVideo && roomCfg.recordVideo)
    private val enableVideo = appCfg.recordVideo && roomCfg.recordVideo
    private var spanHistory: MutableList<VideoSpan> = mutableListOf()
    private var xmlHistory: MutableList<File> = mutableListOf()
    private val metadataLock = Any()
    private val cutMutex = Mutex()
    private var broadcastGeneration = 0L
    @Volatile private var danmakuStoragePaused = false
    @Volatile private var activeBroadcastMeta: RoomStatus? = null
    private var broadcastStartedAtMs = 0L
    @Volatile private var videoRecorder: LiveVideoRecorder? = null
    @Volatile private var danmakuSplitting: Boolean = false
    private val videoWakeup = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var activeWriter: XmlSessionWriter? = null
    private val polledStatus = AtomicReference<RoomStatus?>()
    private val networkRecoveryPending = AtomicBoolean()
    @Volatile private var batchFallback = false
    private val pollWakeup = Channel<Unit>(Channel.CONFLATED)
    private val reconnectWakeup = Channel<Unit>(Channel.CONFLATED)
    private val activeProbeWakeup = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var droppedWsFrames: Long = 0L
    @Volatile
    private var lastDropWarnMs: Long = 0L

    fun notifyWakeup() {
        videoWakeup.trySend(Unit)
        pollWakeup.trySend(Unit)
        reconnectWakeup.trySend(Unit)
    }

    fun notifyBatchPollFailure() {
        batchFallback = true
        pollWakeup.trySend(Unit)
    }

    fun notifyNetworkChanged(recovered: Boolean = false) {
        if (recovered) networkRecoveryPending.set(true)
        videoWakeup.trySend(Unit)
        pollWakeup.trySend(Unit)
        reconnectWakeup.trySend(Unit)
        activeProbeWakeup.trySend(Unit)
    }

    @Volatile private var lastPublishedXml: File? = null
    private var videoMarks: XmlSessionWriter? = null
    private var videoStartMs = 0L

    fun capture(): Boolean {
        val recorder = videoRecorder ?: return false
        val writer = activeWriter ?: return false
        val lease = recorder.ring?.snapshot() ?: return false
        lease.use {
            val stem = "回溯_" + realRoomId + "_" + it.endMs
            val video = FlvToMp4Remuxer.merge(it,videoDir,stem)
            val xml = File(outputDir,video.nameWithoutExtension+".xml")
            val ass = File(outputDir,video.nameWithoutExtension+".ass")
            if (xml.exists() || ass.exists()) {
                video.delete()
                error("抓拍文件已存在")
            }
            try {
                writer.exportReplay(it.startMs,it.endMs,xml)
                val sliced = DanmakuXmlReader.parse(xml)
                XmlToAssConverter.writeAssFile(ass,XmlToAssConverter.convert(sliced).assContent)
            } catch (e: Exception) {
                video.delete(); ass.delete(); PocketSession.delete(xml)
                throw e
            }
            onXmlPublished?.invoke(xml)
            onVideoSegmentPublished?.invoke(video)
        }
        return true
    }

    fun bookmark(now: Long): Boolean? = synchronized(metadataLock) {
        val status = activeBroadcastMeta ?: return null
        if (!isRecording) return null
        val writer = activeWriter ?: if (!enableDanmaku && videoRecorder?.isActivelyRecording == true) {
            videoMarks ?: XmlSessionWriter.openOrResume(outputDir, status.roomId, status.uid, status.userName,
                status.title, status.area, status.parentArea, broadcastStartedAtMs, logger = logger).also {
                if (it.meta.marks.isEmpty()) it.meta.recordStartTimeMs = videoStartMs
                videoMarks = it
            }
        } else return null
        writer.bookmark(now)
    }

    fun activeSessionSnapshot(): ActiveSessionInfo? {
        val status = activeBroadcastMeta ?: return null
        val w = activeWriter
        val m = w?.meta
        val video = videoRecorder
        val start = status.liveStartTimeMs ?: broadcastStartedAtMs
        return ActiveSessionInfo(
            sessionKey = m?.sessionKey ?: XmlSessionWriter.makeSessionKey(status.roomId, start),
            roomId = status.roomId,
            userName = m?.userName ?: status.userName,
            roomTitle = m?.roomTitle ?: status.title,
            danmakuCount = w?.totalDanmakuCount ?: 0,
            scCount = w?.totalScCount ?: 0,
            giftCount = w?.totalGiftCount ?: 0,
            liveStartTimeMs = start,
            liveStartProvisional = status.liveStartTimeMs == null,
            connected = isConnected,
            reconnectCount = reconnectCount,
            lastError = lastError,
            stagingFileBytes = w?.stagingFileBytes() ?: 0L,
            danmakuEnabled = enableDanmaku,
            videoEnabled = enableVideo,
            replayMinutes = if (enableVideo) appCfg.replayMinutes else 0,
            videoRecording = video?.isActivelyRecording == true,
            videoStateText = video?.stateText.orEmpty(),
            videoBytesWritten = video?.totalBytesWritten ?: 0L,
            videoBitrateKbps = video?.bitrateKbps ?: 0,
            videoSegmentCount = video?.segmentCount ?: 0,
            videoQualityLabel = video?.qualityLabel.orEmpty(),
            videoLastError = video?.lastError.orEmpty(),
            videoStagingFileName = video?.stagingFileName,
            videoSegmentBytes = video?.segmentBytesWritten ?: 0L,
            danmakuSegmentCount = w?.completedSegments ?: 0,
            danmakuCurrentSegmentCount = m?.danmakuCount ?: 0,
            videoSplitting = video?.isSplitting == true,
            danmakuSplitting = danmakuSplitting,
            danmakuReady = w != null && !danmakuStoragePaused,
            videoReady = video?.isSplitReady == true,
            isCutting = cutMutex.isLocked,
        )
    }

    internal data class CutTarget(
        val generation: Long,
        val status: RoomStatus,
        val writer: XmlSessionWriter?,
        val recorder: LiveVideoRecorder?,
    )

    internal fun captureCutTarget(): CutTarget? = synchronized(metadataLock) {
        val status = activeBroadcastMeta ?: return null
        if (!isRecording) return null
        CutTarget(broadcastGeneration, status, activeWriter?.takeUnless { danmakuStoragePaused }, videoRecorder)
    }

    internal fun captureReadyCutTarget(mode: CutMode): CutTarget? = synchronized(metadataLock) {
        if (activeSessionSnapshot()?.canCut(mode) != true) return null
        captureCutTarget()
    }

    suspend fun cutActiveSession(mode: CutMode): CutResult = cutActiveSession(mode, captureCutTarget())

    internal suspend fun cutActiveSession(
        mode: CutMode,
        target: CutTarget?,
        operation: CutOperation = CutOperation(),
    ): CutResult {
        val status = target?.status
        val anchor = status?.userName?.ifBlank { userName } ?: userName.ifBlank { realRoomId.toString() }
        val roomId = status?.roomId ?: realRoomId
        fun failure(reason: String): CutResult = CutResult(
            roomId, anchor, mode, videoError = reason, status = CutStatus.FAILED,
        )
        if (target == null) return failure("当前直播间未在录制中")
        if (!cutMutex.tryLock()) return failure("该直播间正在切段")
        try {
            onStateChanged()
            if (!synchronized(metadataLock) { isCurrent(target) }) {
                return failure("本场直播已结束")
            }

            val wantVideo = mode == CutMode.VIDEO_ONLY || (mode == CutMode.BOTH_SYNC && enableVideo)
            val wantDanmaku = mode == CutMode.DANMAKU_SPLIT || mode == CutMode.DANMAKU_SNAPSHOT ||
                (mode == CutMode.BOTH_SYNC && enableDanmaku)
            val recorder = target.recorder
            val videoResult = if (wantVideo && recorder?.isSplitReady == true) {
                recorder.splitSegmentNow(operation)
            } else null
            val videoError = if (wantVideo && videoResult?.file == null) {
                videoResult?.error ?: "视频轨道尚未就绪"
            } else ""

            // After a committed or already-published video split, preserve the video result and finish XML even if stopping.
            if (videoResult?.file == null) {
                currentCoroutineContext().ensureActive()
                if (!operation.beginCommit()) return failure("录制引擎已停止切段请求")
            }
            return withContext(NonCancellable) {
                var xmlFile: File? = null
                var xmlError = ""
                val cutTime = videoResult?.cutWallClockMs ?: System.currentTimeMillis()
                if (!enableDanmaku && videoResult?.file != null) synchronized(metadataLock) {
                    videoStartMs = cutTime
                    videoMarks?.splitSegment(cutTime)?.let { onXmlPublished?.invoke(it) }
                }
                val writer = target.writer
                if (wantDanmaku) {
                    if (writer == null) {
                        xmlError = "弹幕轨道尚未就绪"
                    } else {
                        danmakuSplitting = true
                        onStateChanged()
                        try {
                            val isStillActive = synchronized(metadataLock) {
                                isCurrent(target) && activeWriter === writer && !danmakuStoragePaused
                            }
                            if (!isStillActive) throw IOException("本场弹幕轨道已停止或暂停")
                            val produced = if (mode == CutMode.DANMAKU_SNAPSHOT) writer.exportSnapshot(cutTime)
                            else writer.splitSegment(cutTime, partitionByEventTime = mode == CutMode.BOTH_SYNC)
                            xmlHistory.add(produced)
                            xmlFile = produced
                            onXmlPublished?.invoke(produced)
                        } catch (err: Exception) {
                            xmlError = err.message ?: err.javaClass.simpleName
                            logger.warn("RoomWorker", "Room $roomId manual XML cut failed: $xmlError")
                        } finally {
                            danmakuSplitting = false
                        }
                    }
                }
                CutResult(
                    roomId = roomId,
                    userName = anchor,
                    mode = mode,
                    videoFile = videoResult?.file,
                    videoAutoRemuxQueued = videoResult?.autoRemuxQueued == true,
                    xmlFile = xmlFile,
                    videoError = videoError,
                    xmlError = xmlError,
                    status = if (videoResult?.file != null) videoResult.status
                    else if (xmlFile != null) CutStatus.SEAMLESS else CutStatus.FAILED,
                )
            }
        } finally {
            cutMutex.unlock()
            onStateChanged()
        }
    }

    private fun isCurrent(target: CutTarget): Boolean =
        isRecording && broadcastGeneration == target.generation && videoRecorder === target.recorder

    fun notifyStatus(status: RoomStatus) {
        if (status.roomId > 0) realRoomId = status.roomId
        if (status.userName.isNotBlank() && userName.isBlank()) userName = status.userName
        liveNow = status.liveStatus == 1
        batchFallback = false
        polledStatus.set(status)
        pollWakeup.trySend(Unit)
    }

    suspend fun resolveIdentity() {
        if (!hasInternetNetwork()) return
        try {
            val initData = api.roomInit(roomCfg.roomId)
            val resolvedRoom = initData.optInt("room_id", 0)
            val resolvedUid = initData.optLong("uid", 0L)
            if (resolvedRoom > 0) realRoomId = resolvedRoom
            if (resolvedUid > 0L) uid = resolvedUid
            if (userName.isBlank() && (uid ?: 0L) > 0L) {
                userName = api.getAnchorName(uid!!)
            }
            logger.info(
                "RoomWorker",
                "Initialized room ${roomCfg.roomId} (real=$realRoomId, uid=${uid ?: 0}, anchor=${userName.ifBlank { "unknown" }})"
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            logger.warn("RoomWorker", "Identity resolution deferred for room ${roomCfg.roomId}: ${err.message}")
        }
    }

    suspend fun run(identityResolved: Boolean = false) {
        if (!roomCfg.enabled || (!enableDanmaku && !enableVideo)) {
            logger.info("RoomWorker", "Room ${roomCfg.roomId} has no enabled tracks; skipping")
            return
        }
        if (!identityResolved) resolveIdentity()

        coroutineScope {
            while (isActive) {
                val status = waitUntilLive() ?: break
                recordBroadcast(status)
                if (appCfg.autoStopAfterLive) {
                    logger.info("RoomWorker", "Room $realRoomId finished broadcast (autoStopAfterLive=true); stopping worker")
                    break
                }
            }
        }
    }

    private suspend fun waitUntilLive(): RoomStatus? = coroutineScope {
        val directTracker = PollBackoffTracker(baseIntervalMs = appCfg.pollIntervalSec * 1000L)
        val watchdogInterval = max(60_000L, appCfg.pollIntervalSec * 3000L)
        var watchdogAt = pollClock() + watchdogInterval
        var confirmLive = false
        while (isActive) {
            polledStatus.getAndSet(null)?.let { status ->
                onReliableStatus(status)
                confirmLive = status.liveStatus == 1
                watchdogAt = pollClock() + watchdogInterval
            }

            val hasNetwork = hasInternetNetwork()
            if (hasNetwork && networkRecoveryPending.getAndSet(false)) directTracker.onNetworkAvailableSignal()
            val now = pollClock()
            val knownBatchRoom = useBatchPoller && (uid ?: 0L) > 0L
            val mayPollDirect = !knownBatchRoom || (!isBatchPollerBackingOff() &&
                (batchFallback || confirmLive || now >= watchdogAt))
            if (!hasNetwork && directTracker.canAttempt(now)) {
                val decision = directTracker.onSystemOffline(now)
                if (!knownBatchRoom && decision.shouldLog) logger.info("RoomWorker", "Room $realRoomId: ${decision.message}")
            } else if (hasNetwork && mayPollDirect && directTracker.canAttempt(now)) {
                val direct = try {
                    val status = api.getRoomStatus(realRoomId, userName)
                    val decision = directTracker.onPollSuccess(pollClock())
                    if (!knownBatchRoom && decision.shouldLog) {
                        logger.info("RoomWorker", "Room $realRoomId: ${decision.message}")
                    }
                    status
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    val outcome = directTracker.onPollFailure(err, pollClock())
                    if (outcome.log.shouldLog) logger.warn("RoomWorker", "Room $realRoomId: ${outcome.log.message}")
                    null
                }
                if (direct != null) {
                    realRoomId = direct.roomId
                    if (direct.uid > 0L) uid = direct.uid
                    if (direct.userName.isNotBlank() && userName.isBlank()) userName = direct.userName
                    onReliableStatus(direct)
                    confirmLive = false
                    liveNow = direct.liveStatus == 1
                    if (liveNow) return@coroutineScope direct
                    watchdogAt = pollClock() + watchdogInterval
                }
            }

            val waitNow = pollClock()
            val waitMs = when {
                !hasNetwork || mayPollDirect -> directTracker.nextWaitMs(waitNow)
                else -> (watchdogAt - waitNow).takeIf { it > 0 } ?: watchdogInterval
            }
            withTimeoutOrNull(waitMs.coerceAtLeast(1L)) { pollWakeup.receive() }
        }
        null
    }

    private suspend fun recordBroadcast(initialStatus: RoomStatus) {
        var nextStatus: RoomStatus? = initialStatus
        while (nextStatus != null) {
            nextStatus = recordSession(nextStatus)
        }
    }

    private suspend fun recordSession(initial: RoomStatus): RoomStatus? = supervisorScope {
        val startedAt = initial.liveStartTimeMs ?: System.currentTimeMillis()
        val status = initial.copy(
            roomId = initial.roomId.takeIf { it > 0 } ?: realRoomId,
            uid = initial.uid.takeIf { it > 0 } ?: (uid ?: 0L),
            userName = initial.userName.ifBlank { userName.ifBlank { realRoomId.toString() } },
        )
        onReliableStatus(status)
        val broadcastStop = CompletableDeferred<RoomStatus?>()
        val statusWakeup = Channel<Boolean>(Channel.CONFLATED)
        val spans = java.util.concurrent.CopyOnWriteArrayList<VideoSpan>()
        val publishedXmls = java.util.concurrent.CopyOnWriteArrayList<File>()
        spanHistory = spans
        xmlHistory = publishedXmls
        val recorder = if (enableVideo) LiveVideoRecorder(
            videoDir, api, appCfg, logger, isUnmeteredWifi, freeBytesProvider, videoWakeup, onStateChanged,
            enqueueRemux = enqueueVideoRemux,
            onSegmentPublished = onVideoSegmentPublished,
        ).also { video ->
            video.onSpan = { span ->
                spans.add(span)
                runCatching { activeWriter?.recordSpan(span) }.onFailure { logger.warn("RoomWorker","视频时间轴写入失败") }
            }
        } else null
        synchronized(metadataLock) {
            broadcastGeneration++
            lastError = ""
            broadcastStartedAtMs = startedAt
            lastPublishedXml = null
            videoStartMs = System.currentTimeMillis()
            videoRecorder = recorder
            activeBroadcastMeta = status
            isRecording = true
        }
        onStateChanged()
        val monitor = launch {
            var offlineStrikes = 0
            var preparing = false
            while (isActive) {
                val waitMs = if (preparing) 10_000L else appCfg.liveCheckIntervalSec * 1000L
                preparing = withTimeoutOrNull(waitMs) { statusWakeup.receive() } ?: preparing
                val check = checkStreamAlive(status.roomId, offlineStrikes, preparing)
                offlineStrikes = check.offlineStrikes
                if (check.ended || check.restartStatus != null) {
                    broadcastStop.complete(check.restartStatus)
                    break
                }
                if (check.status?.liveStatus == 1) preparing = false
            }
        }
        val danmaku = if (enableDanmaku) launch {
            try {
                recordDanmaku(status, startedAt, statusWakeup)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                lastError = err.message ?: err.javaClass.simpleName
                logger.error("RoomWorker", "Danmaku track failed for room ${status.roomId}", err)
                onStateChanged()
            }
        } else null
        val video = recorder?.let {
            launch {
                try {
                    it.recordBroadcast(status, startedAt)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Throwable) {
                    it.reportFailure(err)
                    logger.error("RoomWorker", "Video track failed for room ${status.roomId}", err)
                }
            }
        }

        try {
            broadcastStop.await()
        } finally {
            synchronized(metadataLock) { isRecording = false }
            val jobs = listOfNotNull(monitor, danmaku, video)
            jobs.forEach { it.cancel() }
            withContext(NonCancellable) { jobs.joinAll() }
            synchronized(metadataLock) {
                isConnected = false
                activeBroadcastMeta = null
                videoRecorder = null
            }
            val marks = synchronized(metadataLock) { videoMarks.also { videoMarks = null } }
            marks?.finalizeSession()?.let { onXmlPublished?.invoke(it) }
            lastPublishedXml?.let { publishedXmls.add(it) }
            for (file in publishedXmls) runCatching { PocketSession.attach(file,spans) }
                .onFailure { logger.warn("RoomWorker","更新时间轴失败") }
            lastPublishedXml?.let { xml ->
                runCatching { PocketSession.refreshVideo(xml) }
                    .onFailure { logger.warn("RoomWorker", "场次文件关联失败：${it.message}") }
            }
            statusWakeup.close()
            onStateChanged()
        }
    }

    private suspend fun recordDanmaku(status: RoomStatus, startedAt: Long, statusWakeup: Channel<Boolean>) {
        var lastFlushUiMs = 0L
        val writer = retryDanmakuStorage {
            val current = activeBroadcastMeta ?: status
            XmlSessionWriter.openOrResume(
                outputDir = outputDir,
                roomId = status.roomId,
                uid = status.uid,
                userName = current.userName,
                roomTitle = current.title,
                area = current.area,
                parentArea = current.parentArea,
                liveStartMs = current.liveStartTimeMs ?: startedAt,
                liveStartProvisional = current.liveStartTimeMs == null,
                logger = logger,
                flushIntervalMs = 2000L,
                onDiskFlushed = {
                    val now = System.currentTimeMillis()
                    if (isRecording && now - lastFlushUiMs >= 1500L) {
                        lastFlushUiMs = now
                        onStateChanged()
                    }
                },
            )
        }
        try {
            synchronized(metadataLock) {
                val current = activeBroadcastMeta ?: status
                val authoritative = current.liveStartTimeMs
                if (authoritative != null) {
                    calibrateWriter(writer, authoritative)
                } else if (!writer.isBroadcastStartProvisional) {
                    activeBroadcastMeta = current.copy(liveStartTimeMs = writer.broadcastStartMs)
                }
                if (isRecording) {
                    activeWriter = writer
                    for (span in writer.meta.spans) if (span !in spanHistory) spanHistory.add(span)
                }
            }
            onStateChanged()
            logger.info("RoomWorker", "Started XML room=${status.roomId} (${status.userName}) provisional=${writer.isBroadcastStartProvisional}")
            runSessionLoop(writer, statusWakeup)
        } finally {
            synchronized(metadataLock) { activeWriter = null }
            isConnected = false
            runCatching {
                val out = writer.finalizeSession(System.currentTimeMillis())
                lastPublishedXml = out
                onXmlPublished?.invoke(out)
                logger.info(
                    "RoomWorker",
                    "Finalized XML ${out.name} (d=${writer.meta.danmakuCount}, sc=${writer.meta.scCount}, gift=${writer.meta.giftCount})"
                )
            }.onFailure { err ->
                lastError = err.message ?: err.javaClass.simpleName
                logger.error("RoomWorker", "Failed to finalize XML for room $realRoomId", err)
            }
            onStateChanged()
        }
    }

    private sealed class StreamEvent {
        data object Open : StreamEvent()
        data class Binary(val data: ByteArray) : StreamEvent()
        data class Closed(val reason: String) : StreamEvent()
        data class Failure(val reason: String) : StreamEvent()
    }

    private data class AliveCheckResult(
        val status: RoomStatus?,
        val offlineStrikes: Int,
        val ended: Boolean,
        val restartStatus: RoomStatus?,
    )

    private suspend fun checkStreamAlive(
        roomId: Int,
        offlineStrikes: Int,
        preparingReceived: Boolean,
    ): AliveCheckResult {
        val previous = activeBroadcastMeta ?: return AliveCheckResult(null, offlineStrikes, false, null)
        val status = try {
            api.getRoomStatus(roomId, previous.userName)
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            logger.warn("RoomWorker", "Live status check error room=$roomId: ${err.message}")
            return AliveCheckResult(null, offlineStrikes, false, null)
        }

        val restart = synchronized(metadataLock) {
            val current = activeBroadcastMeta ?: previous
            val writer = activeWriter
            runCatching {
                writer?.updateMetadata(status.title.ifBlank { null }, status.area.ifBlank { null }, status.parentArea.ifBlank { null }, status.userName,
                    chapterMs = if (status.liveStatus==1) System.currentTimeMillis() else null)
            }.onFailure { logger.error("RoomWorker", "Failed to update XML metadata room=$roomId", it) }
            val authoritative = status.liveStartTimeMs?.takeIf { it > 1_000_000_000_000L }
            val knownStart = current.liveStartTimeMs
            if (status.liveStatus == 1 && authoritative != null && knownStart != null &&
                abs(authoritative - knownStart) > 120_000L
            ) {
                logger.info("RoomWorker", "Room $roomId live_start_time shifted; rolling new session")
                true
            } else {
                val calibrated = if (status.liveStatus == 1) knownStart ?: authoritative else knownStart
                if (calibrated != null && writer?.isBroadcastStartProvisional == true) {
                    calibrateWriter(writer, calibrated)
                }
                activeBroadcastMeta = status.copy(liveStartTimeMs = calibrated)
                false
            }
        }
        onStateChanged()

        liveNow = status.liveStatus == 1
        if (restart) return AliveCheckResult(status, 0, false, status)
        if (liveNow) return AliveCheckResult(status, 0, false, null)

        val newStrikes = offlineStrikes + 1
        val required = if (preparingReceived) 1 else appCfg.offlineGraceChecks
        logger.info("RoomWorker", "Room $roomId live_status=${status.liveStatus} (offline strike $newStrikes/$required)")
        return AliveCheckResult(status, newStrikes, newStrikes >= required, null)
    }

    private fun calibrateWriter(writer: XmlSessionWriter?, timeMs: Long) {
        runCatching { writer?.calibrateLiveStartTime(timeMs) }
            .onFailure { logger.error("RoomWorker", "Failed to calibrate XML timestamp room=$realRoomId", it) }
    }

    internal suspend fun <T> retryDanmakuStorage(operation: () -> T): T {
        var backoff = max(1_000L, appCfg.reconnectInitialDelaySec * 1000L)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    return operation()
                } catch (err: IOException) {
                    if (!danmakuStoragePaused) {
                        danmakuStoragePaused = true
                        lastError = "弹幕存储写入失败，已暂停并等待重试：${err.message.orEmpty()}"
                        logger.warn("RoomWorker", "Room $realRoomId: $lastError")
                        onStateChanged()
                    }
                    withTimeoutOrNull(backoff) { reconnectWakeup.receive() }
                    backoff = (backoff * 2).coerceAtMost(30_000L)
                }
            }
        } finally {
            if (danmakuStoragePaused) {
                danmakuStoragePaused = false
                if (lastError.startsWith("弹幕存储写入失败")) lastError = ""
                onStateChanged()
            }
        }
    }

    private suspend fun runSessionLoop(writer: XmlSessionWriter, statusWakeup: Channel<Boolean>) = coroutineScope {
        var delayMs = appCfg.reconnectInitialDelaySec * 1000L
        var hostOffset = 0
        while (isActive) {
            val danmuInfo = try {
                api.getDanmuInfo(writer.meta.roomId)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                lastError = err.message ?: err.javaClass.simpleName
                logger.warn("RoomWorker", "getDanmuInfo failed room=${writer.meta.roomId}: ${err.message}")
                onStateChanged()
                null
            }
            if (danmuInfo != null) {
                val result = connectAndStream(writer, danmuInfo, hostOffset, statusWakeup)
                hostOffset = result.nextHostOffset
                if (result.outcome == "connected_then_dropped") {
                    delayMs = appCfg.reconnectInitialDelaySec * 1000L
                }
                reconnectCount++
                logger.info(
                    "RoomWorker",
                    "Room ${writer.meta.roomId} disconnected (${result.outcome}); reconnecting in ${delayMs / 1000.0}s (#$reconnectCount)"
                )
                onStateChanged()
            }
            withTimeoutOrNull(delayMs) { reconnectWakeup.receive() }
            delayMs = min(appCfg.reconnectMaxDelaySec * 1000L, delayMs * 2L)
        }
    }

    private data class StreamOutcome(val outcome: String, val nextHostOffset: Int)

    private suspend fun connectAndStream(
        writer: XmlSessionWriter,
        danmuInfo: DanmuInfo,
        hostOffset: Int,
        statusWakeup: Channel<Boolean>,
    ): StreamOutcome = coroutineScope {
        val hosts = danmuInfo.hosts
        val host = hosts[hostOffset % hosts.size]
        val nextHostOffset = (hostOffset + 1) % hosts.size
        val wsUrl = host.wssUrl()

        val events = Channel<StreamEvent>(capacity = 4096)
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                events.trySend(StreamEvent.Open)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val sent = events.trySend(StreamEvent.Binary(bytes.toByteArray()))
                if (!sent.isSuccess) {
                    droppedWsFrames += 1L
                    val now = System.currentTimeMillis()
                    if (now - lastDropWarnMs >= 10_000L) {
                        lastDropWarnMs = now
                        logger.warn("RoomWorker", "WS event queue full for room=${writer.meta.roomId}; dropped=$droppedWsFrames")
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                events.trySend(StreamEvent.Closed("closing $code $reason"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                events.trySend(StreamEvent.Closed("closed $code $reason"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                events.trySend(StreamEvent.Failure(t.message ?: t.javaClass.simpleName))
            }
        }

        val ws = api.openWebSocket(wsUrl, listener)
        var authenticated = false
        var lastRxMs = System.currentTimeMillis()
        var lastUiNotifyMs = 0L

        val closeSignal = CompletableDeferred<Unit>()
        var hbJob: Job? = null

        suspend fun handleCommand(payload: org.json.JSONObject) {
            val ev = DanmakuParser.parseLiveCommand(
                payload = payload,
                recordSc = appCfg.recordSc,
                recordGifts = appCfg.recordGifts,
                recordGuardAsGift = appCfg.recordGuardAsGift,
            ) ?: return
            when (ev) {
                is ParsedEvent.Danmaku, is ParsedEvent.SuperChat, is ParsedEvent.Gift -> {
                    if (retryDanmakuStorage { writer.writeEvent(ev) }) {
                        val now = System.currentTimeMillis()
                        if (now - lastUiNotifyMs >= 500L) {
                            lastUiNotifyMs = now
                            onStateChanged()
                        }
                    }
                }
                is ParsedEvent.RoomChange -> {
                    retryDanmakuStorage {
                        synchronized(metadataLock) {
                            writer.updateMetadata(roomTitle = ev.title.ifBlank { null }, area = ev.area.ifBlank { null }, parentArea = ev.parentArea.ifBlank { null }, chapterMs = System.currentTimeMillis())
                            activeBroadcastMeta = activeBroadcastMeta?.copy(title = writer.meta.roomTitle, area = writer.meta.area, parentArea = writer.meta.parentArea)
                        }
                    }
                    onStateChanged()
                }
                is ParsedEvent.StreamState -> {
                    if (!ev.isLive) {
                        logger.info("RoomWorker", "Received PREPARING event for room ${writer.meta.roomId}; scheduling fast check")
                        statusWakeup.trySend(true)
                    } else {
                        statusWakeup.trySend(false)
                        val ltMs = ev.liveStartTimeMs
                        synchronized(metadataLock) {
                            val current = activeBroadcastMeta
                            if (current != null && current.liveStartTimeMs == null &&
                                ltMs != null && ltMs > 1_000_000_000_000L
                            ) {
                                activeBroadcastMeta = current.copy(liveStartTimeMs = ltMs)
                                calibrateWriter(writer, ltMs)
                                logger.info("RoomWorker", "Calibrated provisional live_start_time from WS LIVE event")
                            }
                        }
                        onStateChanged()
                    }
                }
            }
        }

        try {
            // 1. Wait for WS Open (up to 10s)
            var connectErr = "连接超时 (${host.host})"
            val opened = withTimeoutOrNull(10_000L) {
                while (isActive) {
                    when (val ev = events.receive()) {
                        is StreamEvent.Open -> return@withTimeoutOrNull true
                        is StreamEvent.Closed -> {
                            connectErr = ev.reason
                            return@withTimeoutOrNull false
                        }
                        is StreamEvent.Failure -> {
                            connectErr = ev.reason
                            return@withTimeoutOrNull false
                        }
                        else -> Unit
                    }
                }
                false
            } ?: false
            if (!opened) {
                lastError = connectErr
                onStateChanged()
                logger.warn("RoomWorker", "WS connect failed/timeout ($wsUrl): $connectErr")
                return@coroutineScope StreamOutcome("connect_failed", nextHostOffset)
            }

            // 2. Send OP_AUTH (protover=3 Brotli) and process ALL packets in the auth frame (preserving piggybacked commands)
            val authBytes = Protocol.buildAuthPacket(
                roomId = writer.meta.roomId,
                token = danmuInfo.token,
                uid = api.authUid,
                buvid = api.buvid3,
                protover = Protocol.PROTO_BROTLI,
            )
            ws.send(authBytes.toByteString())

            var authErr = "认证超时 (${host.host})"
            val authCommands = mutableListOf<org.json.JSONObject>()
            val authOk = withTimeoutOrNull(10_000L) {
                while (isActive) {
                    when (val ev = events.receive()) {
                        is StreamEvent.Binary -> {
                            lastRxMs = System.currentTimeMillis()
                            val packets = Protocol.unpackPackets(ev.data)
                            var gotAuthSuccess = false
                            var gotAuthFailure = false
                            for (pkt in packets) {
                                when (pkt) {
                                    is WsPacket.AuthReply -> {
                                        if (pkt.code == 0) {
                                            gotAuthSuccess = true
                                        } else {
                                            authErr = "认证被拒 code=${pkt.code}"
                                            logger.warn("RoomWorker", "WS auth rejected room=${writer.meta.roomId}: code=${pkt.code}")
                                            gotAuthFailure = true
                                        }
                                    }
                                    is WsPacket.Command -> authCommands.add(pkt.payload)
                                    is WsPacket.HeartbeatReply -> Unit
                                }
                            }
                            if (gotAuthFailure) return@withTimeoutOrNull false
                            if (gotAuthSuccess) return@withTimeoutOrNull true
                        }
                        is StreamEvent.Closed -> {
                            authErr = ev.reason
                            return@withTimeoutOrNull false
                        }
                        is StreamEvent.Failure -> {
                            authErr = ev.reason
                            return@withTimeoutOrNull false
                        }
                        else -> Unit
                    }
                }
                false
            } ?: false

            if (!authOk) {
                lastError = authErr
                onStateChanged()
                return@coroutineScope StreamOutcome("auth_failed", nextHostOffset)
            }

            authenticated = true
            isConnected = true
            lastError = ""
            onStateChanged()
            logger.info("RoomWorker", "WS connected & authenticated: room=${writer.meta.roomId} host=$wsUrl")

            // Send initial heartbeat immediately
            ws.send(Protocol.buildHeartbeatPacket().toByteString())

            val hbIntervalMs = appCfg.heartbeatIntervalSec * 1000L
            val staleLimitMs = max(75_000L, (appCfg.heartbeatIntervalSec * 2500L))

            hbJob = launch {
                while (isActive && !closeSignal.isCompleted) {
                    withTimeoutOrNull(hbIntervalMs) {
                        activeProbeWakeup.receive()
                    }
                    if (!isActive || closeSignal.isCompleted) break
                    if ((System.currentTimeMillis() - lastRxMs) > staleLimitMs) {
                        lastError = "心跳接收超时"
                        logger.warn("RoomWorker", "WS receive stale (>${staleLimitMs / 1000}s) room=${writer.meta.roomId}; reconnecting")
                        closeSignal.complete(Unit)
                        break
                    }
                    if (!ws.send(Protocol.buildHeartbeatPacket().toByteString())) {
                        lastError = "心跳发送失败"
                        closeSignal.complete(Unit)
                        break
                    }
                }
            }

            for (command in authCommands) handleCommand(command)

            // Receive loop until closed/cancelled
            while (isActive && !closeSignal.isCompleted) {
                val ev = select<StreamEvent?> {
                    events.onReceive { it }
                    closeSignal.onAwait { null }
                } ?: break
                when (ev) {
                    is StreamEvent.Binary -> {
                        lastRxMs = System.currentTimeMillis()
                        for (pkt in Protocol.unpackPackets(ev.data)) {
                            when (pkt) {
                                is WsPacket.Command -> handleCommand(pkt.payload)
                                is WsPacket.HeartbeatReply -> logger.debug("RoomWorker", "Room ${writer.meta.roomId} pop=${pkt.popularity}")
                                is WsPacket.AuthReply -> Unit
                            }
                        }
                    }
                    is StreamEvent.Closed -> {
                        lastError = ev.reason
                        closeSignal.complete(Unit)
                        break
                    }
                    is StreamEvent.Failure -> {
                        lastError = ev.reason
                        closeSignal.complete(Unit)
                        break
                    }
                    is StreamEvent.Open -> Unit
                }
            }
        } finally {
            hbJob?.cancel()
            isConnected = false
            if (!authenticated || !isActive || !ws.close(1000, "bye")) ws.cancel()
            events.close()
            writer.flushEvents()
            onStateChanged()
        }

        StreamOutcome(if (authenticated) "connected_then_dropped" else "dropped", nextHostOffset)
    }
}
