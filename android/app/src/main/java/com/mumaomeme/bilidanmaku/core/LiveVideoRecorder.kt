package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicReference

data class VideoSplitResult(
    val file: File?,
    val cutWallClockMs: Long,
    val autoRemuxQueued: Boolean = false,
    val status: CutStatus,
    val error: String = "",
    val mediaClock: VideoCutPoint? = null,
)

data class VideoCutPoint(
    val firstMediaDts: Long,
    val firstMediaWallClockMs: Long,
    val keyframeDts: Long,
    val observedWallClockMs: Long,
) {
    // FLV timestamps wrap at 32 bits. Signed subtraction also permits small A/V reordering,
    // while guarding against mid-stream CDN/encoder DTS resets that would skew XML partitioning.
    val wallClockMs: Long
        get() {
            val estimated = firstMediaWallClockMs + (keyframeDts - firstMediaDts).toInt().toLong()
            val drift = kotlin.math.abs(estimated - observedWallClockMs)
            return if (estimated >= firstMediaWallClockMs - 5_000L && drift <= 120_000L) {
                estimated
            } else {
                observedWallClockMs
            }
        }
}

class LiveVideoRecorder(
    private val videoDir: File,
    private val api: BiliApiClient,
    private val appCfg: AppConfig,
    private val logger: RecorderLogger? = null,
    private val isUnmeteredWifi: () -> Boolean = { true },
    private val freeBytesProvider: () -> Long = { videoDir.usableSpace },
    private val wakeupChannel: Channel<Unit> = Channel(Channel.CONFLATED),
    private val onStateChanged: () -> Unit = {},
    private val enqueueRemux: ((File, Boolean) -> Job)? = null,
    private val onSegmentPublished: ((File) -> Unit)? = null,
    private val keyframeSplitTimeoutMs: Long = KEYFRAME_SPLIT_TIMEOUT_MS,
    private val noConfigSplitTimeoutMs: Long = NO_CONFIG_SPLIT_TIMEOUT_MS,
    private val guardSplitTimeoutMs: Long = GUARD_SPLIT_TIMEOUT_MS,
) {
    @Volatile internal var ring: ReplayRing? = null
    internal var onSpan: ((VideoSpan) -> Unit)? = null
    @Volatile var isActivelyRecording = false
        private set
    @Volatile var isSplitting = false
        private set
    @Volatile var stateText = "获取视频线路"
        private set
    @Volatile var totalBytesWritten = 0L
        private set
    @Volatile var bitrateKbps = 0
        private set
    @Volatile var segmentCount = 0
        private set
    @Volatile var qualityLabel = ""
        private set
    @Volatile var lastError = ""
        private set
    @Volatile var stagingFileName: String? = null
        private set
    @Volatile var segmentBytesWritten = 0L
        private set

    private enum class Pause { WIFI, STORAGE }

    private enum class SplitPhase { WAITING, COMMITTING, RECONNECT }

    private class SplitRequest(
        val operation: CutOperation,
        val requestedAtMs: Long = elapsedMs(),
        val deferred: CompletableDeferred<VideoSplitResult> = CompletableDeferred(),
        var phase: SplitPhase = SplitPhase.WAITING,
    )

    private val splitLock = Any()
    private var pendingSplit: SplitRequest? = null

    val isSplitReady: Boolean get() = appCfg.replayMinutes == 0 && isActivelyRecording && segmentBytesWritten >= MIN_SEGMENT_BYTES

    suspend fun splitSegmentNow(): VideoSplitResult = splitSegmentNow(CutOperation())

    internal suspend fun splitSegmentNow(operation: CutOperation): VideoSplitResult {
        val request = synchronized(splitLock) {
            val error = when {
                pendingSplit != null -> "视频正在切段"
                !isActivelyRecording -> "当前未在录制视频（$stateText）"
                !isSplitReady -> "当前视频分段数据太少，请稍等几秒再截断"
                else -> null
            }
            if (error != null) return failedSplit(error)
            val candidate = SplitRequest(operation)
            if (!operation.registerWait { completeSplit(candidate, failedSplit("录制引擎已停止切段请求")) }) {
                return failedSplit("录制引擎已停止切段请求")
            }
            pendingSplit = candidate
            isSplitting = true
            candidate
        }
        wakeupChannel.trySend(Unit)
        onStateChanged()
        return try {
            request.deferred.await()
        } catch (err: CancellationException) {
            val abandoned = synchronized(splitLock) {
                if (pendingSplit === request && request.phase == SplitPhase.WAITING) {
                    pendingSplit = null
                    isSplitting = false
                    true
                } else {
                    false
                }
            }
            if (abandoned) {
                onStateChanged()
                throw err
            }
            withContext(NonCancellable) { request.deferred.await() }
        }
    }

    private fun failedSplit(reason: String) =
        VideoSplitResult(null, System.currentTimeMillis(), status = CutStatus.FAILED, error = reason)

    private fun waitingSplit(): SplitRequest? = synchronized(splitLock) {
        pendingSplit?.takeIf { it.phase == SplitPhase.WAITING }
    }

    private fun claimSplit(request: SplitRequest, phase: SplitPhase, call: Call): Boolean = synchronized(splitLock) {
        if (waitingSplit() !== request || call.isCanceled() || !request.operation.beginCommit()) return false
        request.phase = phase
        true
    }

    private fun completeSplit(request: SplitRequest, result: VideoSplitResult) {
        synchronized(splitLock) {
            if (pendingSplit !== request) return
            pendingSplit = null
            isSplitting = false
            request.deferred.complete(result)
        }
        onStateChanged()
    }

    suspend fun recordBroadcast(status: RoomStatus, liveStartMs: Long) = coroutineScope {
        val stagingDir = File(videoDir, STAGING_DIR)
        var nextPart = 1
        var backoffMs = 2_000L
        var lastStorageWarningMs: Long? = null
        val minFreeBytes = appCfg.videoMinFreeMb * MIB
        val splitBytes = appCfg.videoSplitSizeMb * MIB
        val autoRemuxJobs = mutableListOf<Job>()

        fun pauseReason(checkStorage: Boolean = true): Pause? = when {
            appCfg.videoWifiOnly && !isUnmeteredWifi() -> Pause.WIFI
            checkStorage && freeBytesProvider() < minFreeBytes -> Pause.STORAGE
            else -> null
        }

        fun reservePart(): File = synchronized(fileLock) {
            if (!stagingDir.isDirectory && !stagingDir.mkdirs() && !stagingDir.isDirectory) {
                throw IOException("无法创建视频暂存目录")
            }
            var staging: File
            while (true) {
                val name = DanmakuParser.buildVideoFilename(status.userName, status.uid, liveStartMs, status.title, nextPart)
                staging = File(stagingDir, "$name.recording")
                if (!File(videoDir, name).exists() &&
                    !File(videoDir, name.removeSuffix(".flv") + ".mp4").exists() &&
                    staging.createNewFile()
                ) {
                    nextPart++
                    break
                }
                nextPart++
            }
            staging
        }

        fun segmentFinalized(file: File): Boolean {
            if (!appCfg.videoOutputFormat.equals("mp4", ignoreCase = true)) {
                onSegmentPublished?.invoke(file)
                return false
            }
            autoRemuxJobs.removeAll { it.isCompleted }
            val queued = try {
                val deleteSource = !appCfg.videoKeepFlvAfterRemux
                autoRemuxJobs.add(
                    enqueueRemux?.invoke(file, deleteSource) ?: standaloneRemuxQueue.enqueue(file, deleteSource, logger)
                )
                true
            } catch (err: IOException) {
                logger?.warn(TAG, "MP4 封装未入队，FLV 已保留：${file.name} · ${err.message}")
                false
            }
            onSegmentPublished?.invoke(file)
            return queued
        }

        try {
            while (isActive) {
                when (pauseReason()) {
                    Pause.WIFI -> {
                        failPendingSplit("当前等待 Wi-Fi，暂无法截断视频")
                        setState("等待 Wi-Fi（省流量）")
                        waitForWakeup(15_000L)
                        continue
                    }
                    Pause.STORAGE -> {
                        failPendingSplit("剩余空间不足，暂无法截断视频")
                        setState("空间不足 (<${appCfg.videoMinFreeMb}MB) 已暂停")
                        val now = elapsedMs()
                        if (lastStorageWarningMs?.let { now - it >= 60_000L } != false) {
                            lastStorageWarningMs = now
                            logger?.warn(TAG, "Room ${status.roomId}: $stateText")
                        }
                        waitForWakeup(60_000L)
                        continue
                    }
                    null -> Unit
                }
                setState("获取视频线路")
                var error = "未取得 HTTP-FLV 线路"
                val info = try {
                    api.getRoomPlayInfo(status.roomId, appCfg.videoQualityQn, appCfg.videoPreferAvc)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    error = err.message ?: err.javaClass.simpleName
                    null
                }
                if (info != null) {
                    qualityLabel = "${videoQualityName(info.currentQn)} · ${info.codecName.uppercase()}"
                    var restartImmediately = false
                    for (url in info.urls) {
                        ensureActive()
                        if (pauseReason() != null) {
                            restartImmediately = true
                            break
                        }
                        setState("连接视频线路")
                        val before = totalBytesWritten
                        val call = api.newVideoStreamCall(url, status.roomId)
                        val paused = AtomicReference<Pause?>()
                        val forcedSplitReconnect = AtomicReference(false)
                        val result = coroutineScope {
                            val guard = launch {
                                var lastStorageCheck = elapsedMs()
                                while (isActive) {
                                    waitForWakeup(1_500L)
                                    val now = elapsedMs()
                                    val pending = waitingSplit()
                                    if (pending != null && now - pending.requestedAtMs >= guardSplitTimeoutMs) {
                                        if (segmentBytesWritten >= MIN_SEGMENT_BYTES) {
                                            if (claimSplit(pending, SplitPhase.RECONNECT, call)) {
                                                forcedSplitReconnect.set(true)
                                                call.cancel()
                                                break
                                            }
                                        } else {
                                            synchronized(splitLock) {
                                                if (waitingSplit() === pending) {
                                                    completeSplit(pending, failedSplit("当前视频分段数据太少，请稍等几秒再截断"))
                                                }
                                            }
                                        }
                                    }
                                    val checkStorage = now - lastStorageCheck >= 10_000L
                                    if (checkStorage) lastStorageCheck = now
                                    val pause = pauseReason(checkStorage) ?: continue
                                    synchronized(splitLock) {
                                        paused.set(pause)
                                        call.cancel()
                                    }
                                    break
                                }
                            }
                            try {
                                call.executeCancellable { stream ->
                                    runCatching {
                                        transferSegment(
                                            call = stream,
                                            splitBytes = splitBytes,
                                            reservePart = ::reservePart,
                                            onFinalized = ::segmentFinalized,
                                            onDiscarded = { nextPart-- },
                                            isPaused = { paused.get() != null },
                                        )
                                    }
                                }
                            } finally {
                                guard.cancel()
                            }
                        }
                        if (totalBytesWritten - before >= MIN_SEGMENT_BYTES) backoffMs = 2_000L
                        if (paused.get() != null || forcedSplitReconnect.get() || result.getOrNull() == true) {
                            restartImmediately = true
                            break
                        }
                        error = result.exceptionOrNull()?.message ?: "视频线路已断开"
                    }
                    if (restartImmediately) continue
                }
                failPendingSplit("视频连接中断，未能完成本次截断")
                setState("视频重连中", error)
                logger?.warn(TAG, "Room ${status.roomId}: $error")
                waitForWakeup(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        } finally {
            failPendingSplit("视频录制已停止")
            // The capture coroutine can be cancelled while the last segment is being closed.
            withContext(NonCancellable) { autoRemuxJobs.joinAll() }
            setState("视频已停止")
        }
    }

    private fun failPendingSplit(reason: String) {
        val request = synchronized(splitLock) { pendingSplit } ?: return
        completeSplit(request, failedSplit(reason))
    }

    /**
     * Streams an HTTP-FLV connection to disk.
     * Supports zero-drop, zero-reconnect keyframe-aligned mid-stream splitting when requested via [splitSegmentNow],
     * while preserving exact size-limit splitting and tag-boundary truncation semantics.
     */
    private fun transferSegment(
        call: Call,
        splitBytes: Long,
        reservePart: () -> File,
        onFinalized: (File) -> Boolean,
        onDiscarded: () -> Unit,
        isPaused: () -> Boolean,
    ): Boolean {
        var staging: File? = null
        var output: BufferedOutputStream? = null
        var outputFile: FileOutputStream? = null
        var continuation: Pair<SplitRequest, VideoSplitResult>? = null
        var continuationCommitted = false
        var isContinuationPart = false
        val inspector = FlvStreamInspector(keyframeSplitTimeoutMs, noConfigSplitTimeoutMs)
        var partStart: Long? = null
        var cutEnd: Long? = null
        var fallbackReconnectSplit = false

        fun closeCurrentOutput() {
            val out = output ?: return
            output = null
            val file = outputFile
            outputFile = null
            try {
                out.flush()
                file?.fd?.sync()
            } finally {
                runCatching { out.close() }
            }
        }

        fun publishCurrentStaging(truncateOffset: Long): Pair<File?, Boolean> {
            val current = staging ?: return null to false
            staging = null
            if (isContinuationPart && !continuationCommitted) {
                try {
                    closeCurrentOutput()
                } finally {
                    if (Files.deleteIfExists(current.toPath())) onDiscarded()
                }
                return null to false
            }
            closeCurrentOutput()
            if (truncateOffset > 0 && truncateOffset < current.length()) {
                RandomAccessFile(current, "rw").use { file -> file.setLength(truncateOffset) }
            }
            return if (current.length() >= MIN_SEGMENT_BYTES || (isContinuationPart && continuationCommitted)) {
                publishVideo(videoDir, current) { published ->
                    segmentCount++
                    val start = partStart ?: inspector.mediaStart
                    val finish = cutEnd ?: inspector.lastMediaWallClockMs
                    if (start != null && finish != null && finish > start)
                        onSpan?.invoke(VideoSpan(published.name,start,finish))
                    onFinalized(published)
                }
            } else {
                if (Files.deleteIfExists(current.toPath())) onDiscarded()
                null to false
            }
        }

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("视频线路 HTTP ${response.code}")
                val input = response.body?.byteStream() ?: throw IOException("视频响应为空")
                if (appCfg.replayMinutes > 0) {
                    val dir = File(videoDir,".replay/" + java.util.UUID.randomUUID())
                    ReplayRing(dir,appCfg.replayMinutes*60000L).use { buffer ->
                        ring = buffer
                        isActivelyRecording = true
                        setState("回溯缓存中 · " + appCfg.replayMinutes + " 分钟","")
                        var update = elapsedMs()
                        try {
                            buffer.consume(input) { n ->
                                totalBytesWritten += n
                                if (elapsedMs()-update >= 1000) { update = elapsedMs(); onStateChanged() }
                            }
                        } finally { ring = null }
                    }
                    return false
                }
                if (!hasValidFlvHeader(input)) throw IOException("视频响应缺少 FLV 文件头")
                if (call.isCanceled()) return false

                val initialFile = reservePart().also { staging = it }
                outputFile = initialFile.outputStream()
                output = BufferedOutputStream(outputFile!!, 64 * 1024)
                output!!.write(FLV_HEADER)
                segmentBytesWritten = FLV_HEADER.size.toLong()
                totalBytesWritten += FLV_HEADER.size
                stagingFileName = initialFile.name
                isActivelyRecording = true
                stateText = "录制视频中"
                lastError = ""
                onStateChanged()

                val buffer = ByteArray(32 * 1024)
                var lastFlushMs = elapsedMs()
                var lastFlushBytes = segmentBytesWritten
                var lastSampleMs = lastFlushMs
                var lastSampleBytes = segmentBytesWritten

                fun writeActive(data: ByteArray, offset: Int, length: Int) {
                    if (length <= 0) return
                    output!!.write(data, offset, length)
                    segmentBytesWritten += length
                    totalBytesWritten += length
                }

                fun startRollover(point: VideoCutPoint, request: SplitRequest): Boolean {
                    if (!claimSplit(request, SplitPhase.COMMITTING, call)) return false
                    cutEnd = point.wallClockMs
                    val (published, remuxQueued) = publishCurrentStaging(inspector.lastCompleteOffset)
                    partStart = cutEnd
                    cutEnd = null
                    if (published == null) throw IOException("当前视频分段数据不足，未能生成文件")
                    val result = VideoSplitResult(
                        published, point.wallClockMs, remuxQueued, CutStatus.SEAMLESS, mediaClock = point,
                    )
                    continuation = request to result
                    continuationCommitted = false
                    isContinuationPart = true

                    val nextFile = reservePart().also { staging = it }
                    outputFile = nextFile.outputStream()
                    output = BufferedOutputStream(outputFile!!, 64 * 1024)
                    val prologue = inspector.buildContinuationPrologue(point.keyframeDts)
                    segmentBytesWritten = 0
                    writeActive(prologue, 0, prologue.size)
                    inspector.resetForNewSegment(segmentBytesWritten)
                    stagingFileName = nextFile.name
                    lastFlushMs = elapsedMs()
                    lastFlushBytes = segmentBytesWritten
                    lastSampleMs = lastFlushMs
                    lastSampleBytes = segmentBytesWritten
                    onStateChanged()
                    return true
                }

                fun confirmRollover() {
                    val (request, result) = checkNotNull(continuation)
                    output!!.flush()
                    outputFile!!.fd.sync()
                    continuationCommitted = true
                    synchronized(splitLock) {
                        if (call.isCanceled()) throw IOException("新段关键帧写入时视频连接已停止或暂停")
                        continuation = null
                        completeSplit(request, result)
                    }
                    logger?.info(TAG, "Mid-stream keyframe split published ${result.file?.name}")
                }

                while (!call.isCanceled() && segmentBytesWritten < splitBytes && !fallbackReconnectSplit) {
                    val count = input.read(buffer)
                    if (count < 0) break

                    val action = inspector.processChunk(
                        chunk = buffer,
                        size = count,
                        write = ::writeActive,
                        pendingSplit = ::waitingSplit,
                        canSplitInStream = { segmentBytesWritten >= MIN_SEGMENT_BYTES },
                        onKeyframeSplit = ::startRollover,
                        onKeyframeWritten = ::confirmRollover,
                        onFallbackSplitNeeded = { req ->
                            if (segmentBytesWritten >= MIN_SEGMENT_BYTES && claimSplit(req, SplitPhase.RECONNECT, call)) {
                                logger?.info(TAG, "No compatible keyframe for split; reconnecting")
                                fallbackReconnectSplit = true
                            }
                            fallbackReconnectSplit
                        },
                    )
                    if (action == FlvStreamInspector.ChunkOutcome.STOP_FOR_RECONNECT_SPLIT) {
                        fallbackReconnectSplit = true
                        break
                    }

                    val now = elapsedMs()
                    if (now - lastFlushMs >= 2_000L || segmentBytesWritten - lastFlushBytes >= MIB) {
                        output?.flush()
                        lastFlushMs = now
                        lastFlushBytes = segmentBytesWritten
                    }
                    val dt = now - lastSampleMs
                    if (dt >= 1_000L) {
                        val instant = ((segmentBytesWritten - lastSampleBytes) * 8 / dt).toInt()
                        bitrateKbps = if (bitrateKbps == 0) instant else (bitrateKbps * 3 + instant) / 4
                        lastSampleMs = now
                        lastSampleBytes = segmentBytesWritten
                        onStateChanged()
                    }
                }
                return fallbackReconnectSplit || segmentBytesWritten >= splitBytes
            }
        } finally {
            synchronized(splitLock) { isActivelyRecording = false }
            var publishedInFinally: Pair<File?, Boolean> = null to false
            var publishError: Throwable? = null
            try {
                publishedInFinally = publishCurrentStaging(inspector.lastCompleteOffset)
            } catch (err: Throwable) {
                publishError = err
                throw err
            } finally {
                val pending = synchronized(splitLock) { pendingSplit }
                if (pending != null) {
                    val interrupted = continuation?.second
                    val published = interrupted?.file ?: publishedInFinally.first
                    if (published != null) {
                        pending.operation.beginCommit()
                    }
                    val status = when {
                        published == null -> CutStatus.FAILED
                        isPaused() -> CutStatus.SAVED_ON_STOP_OR_PAUSE
                        pending.phase == SplitPhase.RECONNECT -> CutStatus.RECONNECT_SPLIT
                        call.isCanceled() -> CutStatus.SAVED_ON_STOP_OR_PAUSE
                        interrupted != null -> CutStatus.RECONNECT_SPLIT
                        else -> CutStatus.SAVED_ON_DISCONNECT
                    }
                    val result = VideoSplitResult(
                        file = published,
                        cutWallClockMs = interrupted?.cutWallClockMs ?: inspector.lastMediaWallClockMs
                            ?: System.currentTimeMillis(),
                        autoRemuxQueued = interrupted?.autoRemuxQueued ?: publishedInFinally.second,
                        status = status,
                        error = if (status == CutStatus.FAILED) {
                            publishError?.message ?: "当前视频分段数据不足，未能完成截断"
                        } else "",
                        mediaClock = interrupted?.mediaClock,
                    )
                    completeSplit(pending, result)
                }
                stagingFileName = null
                segmentBytesWritten = 0
                bitrateKbps = 0
                onStateChanged()
            }
        }
    }

    internal fun reportFailure(error: Throwable) {
        setState("视频录制失败", error.message ?: error.javaClass.simpleName)
    }

    private fun setState(text: String, error: String = lastError) {
        stateText = text
        lastError = error
        isActivelyRecording = false
        bitrateKbps = 0
        onStateChanged()
    }

    private suspend fun waitForWakeup(ms: Long) {
        withTimeoutOrNull(ms) { wakeupChannel.receive() }
    }

    companion object {
        private const val TAG = "LiveVideoRecorder"
        private const val STAGING_DIR = ".recording"
        private const val MIN_SEGMENT_BYTES = 4_096L
        private const val MIB = 1_048_576L
        internal const val KEYFRAME_SPLIT_TIMEOUT_MS = 6_000L
        internal const val NO_CONFIG_SPLIT_TIMEOUT_MS = 2_000L
        internal const val GUARD_SPLIT_TIMEOUT_MS = 8_000L
        private const val MAX_CONFIG_TAG_BYTES = 64 * 1024
        private const val MAX_SCRIPT_TAG_BYTES = 256 * 1024
        private val fileLock = Any()
        private val standaloneRemuxQueue = VideoRemuxQueue(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        private val FLV_HEADER = byteArrayOf(0x46, 0x4C, 0x56)
        private val METADATA_NAME = byteArrayOf(2, 0, 10) + "onMetaData".toByteArray(Charsets.US_ASCII)
        private val CLEAN_METADATA_TAG = (
            byteArrayOf(18, 0, 0, 21, 0, 0, 0, 0, 0, 0, 0) +
                METADATA_NAME + byteArrayOf(8, 0, 0, 0, 0, 0, 0, 9, 0, 0, 0, 32)
            )
        private val videoNamePattern = Regex("""^(.+?)_\d+_\d{8}-\d{6}_(.+)_p\d+(?:_\d+)*$""")

        private fun elapsedMs(): Long = System.nanoTime() / 1_000_000L

        private fun hasValidFlvHeader(input: InputStream): Boolean =
            FLV_HEADER.all { input.read() == it.toInt() }

        fun hasValidFlvHeader(file: File): Boolean = runCatching {
            file.inputStream().buffered().use { hasValidFlvHeader(it) }
        }.getOrDefault(false)

        internal fun <T> publishVideo(
            videoDir: File,
            staging: File,
            onPublished: (File) -> T,
        ): Pair<File, T> = synchronized(fileLock) {
            val stem = staging.name.removeSuffix(".flv.recording")
            var target = File(videoDir, "$stem.flv")
            var suffix = 2
            while (target.exists() || File(videoDir, "${target.nameWithoutExtension}.mp4").exists()) {
                target = File(videoDir, "${stem}_${suffix++}.flv")
            }
            try {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (err: IOException) {
                if (!staging.renameTo(target)) throw err
            }
            target to onPublished(target)
        }

        fun recoverOrphanedVideos(videoDir: File, logger: RecorderLogger? = null): List<File> {
            videoDir.listFiles { file -> file.isFile && file.name.endsWith(".mp4.remuxing", ignoreCase = true) }
                .orEmpty().forEach { staging ->
                    runCatching { Files.deleteIfExists(staging.toPath()) }.onFailure {
                        logger?.warn(TAG, "MP4 暂存文件清理失败：${staging.name} · ${it.message}")
                    }
                }
            return File(videoDir, STAGING_DIR).listFiles { file ->
                file.isFile && file.name.endsWith(".flv.recording")
            }.orEmpty().mapNotNull { staging ->
                runCatching {
                    if (staging.length() >= MIN_SEGMENT_BYTES && hasValidFlvHeader(staging)) {
                        publishVideo(videoDir, staging) { logger?.info(TAG, "Recovered ${it.name}") }.first
                    } else {
                        Files.deleteIfExists(staging.toPath())
                        null
                    }
                }.onFailure { logger?.warn(TAG, "Video recovery failed for ${staging.name}: ${it.message}") }
                    .getOrNull()
            }
        }

        fun listRecordedVideos(videoDir: File): List<RecordedVideoInfo> =
            synchronized(fileLock) {
                videoDir.listFiles { file ->
                    file.isFile && (file.extension.equals("flv", true) || file.extension.equals("mp4", true))
                }.orEmpty()
            }
                .map { file ->
                    val name = videoNamePattern.matchEntire(file.nameWithoutExtension)
                    RecordedVideoInfo(
                        file.name, file.absolutePath, file.length(), file.lastModified(),
                        userName = name?.groupValues?.get(1).orEmpty(),
                        roomTitle = name?.groupValues?.get(2).orEmpty(),
                    )
                }
                .sortedByDescending { it.modifiedAtMs }
    }

    /**
     * Chunk-driven FLV tag parser that:
     * 1. Tracks exact complete-tag byte offsets (for safe truncation on abort / size split).
     * 2. Caches the FLV header and codec configuration for supported single-track streams.
     * 3. Holds the tag header and codec prefix when a manual split is pending so a split occurs
     *    cleanly right before the next video IDR keyframe with zero dropped or duplicated frames.
     */
    private class FlvStreamInspector(
        private val keyframeTimeoutMs: Long,
        private val noConfigTimeoutMs: Long,
    ) {
        enum class ChunkOutcome { CONTINUE, STOP_FOR_RECONNECT_SPLIT }
        private enum class Phase { FILE_HEADER_BASE, FILE_HEADER_TAIL, TAG_HEADER, TAG_PREFIX, TAG_BODY }
        private enum class CaptureKind { NONE, SCRIPT, VIDEO_CONFIG, AUDIO_CONFIG }

        private var phase = Phase.FILE_HEADER_BASE
        private var supported = true
        private var position = 3L
        var lastCompleteOffset = 0L
            private set

        // File header assembly (caller already consumed "FLV").
        private val fileHeaderBase = ByteArray(9).apply {
            this[0] = 0x46; this[1] = 0x4C; this[2] = 0x56
        }
        private var fileHeaderPos = 3
        private var fileHeaderFull: ByteArray? = null
        private var fileHeaderRemaining = 0

        // Cached prologue elements for seamless mid-stream continuation.
        private var cachedFileHeader: ByteArray? = null
        private var hasStandardMetadata = false
        private var cachedVideoConfig: ByteArray? = null
        private var cachedAudioConfig: ByteArray? = null
        private var completedMediaTagsInSegment = 0
        private var compatibleTracks = true
        private var sawAudio = false
        private var videoEncoding: String? = null
        private var tagTrailer = 0
        private var rolloverKeyframe = false
        val mediaStart get() = firstMediaDts?.let { firstMediaWallClockMs }
        private var firstMediaDts: Long? = null
        private var firstMediaWallClockMs = 0L
        var lastMediaWallClockMs: Long? = null
            private set

        // Current tag state.
        private val tagHeader = ByteArray(11)
        private var tagHeaderPos = 0
        private val tagPrefix = ByteArray(5)
        private var tagPrefixNeeded = 0
        private var tagPrefixPos = 0
        private var tagType = 0
        private var tagDataSize = 0
        private var tagDts = 0L
        private var tagBodyRemaining = 0
        private var currentTagIsMedia = false
        private var holdingForSplit = false
        private var holdingConfig = false

        // Optional capture buffer for script/config tags (small, <= 256 KB).
        private var captureKind = CaptureKind.NONE
        private var captureBuf: ByteArray? = null
        private var capturePos = 0

        fun resetForNewSegment(prologueLength: Long) {
            position = prologueLength
            lastCompleteOffset = prologueLength
            completedMediaTagsInSegment = 0
        }

        fun buildContinuationPrologue(keyframeDts: Long): ByteArray {
            val header = cachedFileHeader ?: throw IOException("缺少 FLV 文件头缓存")
            // Keep this fresh metadata tag at zero so demuxers recognize it as file metadata.
            val script = CLEAN_METADATA_TAG.takeIf { hasStandardMetadata }
            val videoCfg = cachedVideoConfig?.let { patchTagTimestamp(it, keyframeDts) }
                ?: throw IOException("缺少视频编码配置缓存")
            val audioCfg = cachedAudioConfig?.let { patchTagTimestamp(it, keyframeDts) }
            val totalSize = header.size + (script?.size ?: 0) + videoCfg.size + (audioCfg?.size ?: 0)
            val out = ByteArray(totalSize)
            var p = 0
            header.copyInto(out, p); p += header.size
            if (script != null) { script.copyInto(out, p); p += script.size }
            videoCfg.copyInto(out, p); p += videoCfg.size
            if (audioCfg != null) { audioCfg.copyInto(out, p); p += audioCfg.size }
            return out
        }

        fun processChunk(
            chunk: ByteArray,
            size: Int,
            write: (ByteArray, Int, Int) -> Unit,
            pendingSplit: () -> SplitRequest?,
            canSplitInStream: () -> Boolean,
            onKeyframeSplit: (VideoCutPoint, SplitRequest) -> Boolean,
            onKeyframeWritten: () -> Unit,
            onFallbackSplitNeeded: (SplitRequest) -> Boolean,
        ): ChunkOutcome {
            var offset = 0
            while (offset < size) {
                if (!supported) {
                    val req = pendingSplit()
                    if (req != null && onFallbackSplitNeeded(req)) {
                        return ChunkOutcome.STOP_FOR_RECONNECT_SPLIT
                    }
                    write(chunk, offset, size - offset)
                    position += (size - offset)
                    return ChunkOutcome.CONTINUE
                }

                when (phase) {
                    Phase.FILE_HEADER_BASE -> {
                        val n = minOf(9 - fileHeaderPos, size - offset)
                        chunk.copyInto(fileHeaderBase, fileHeaderPos, offset, offset + n)
                        write(chunk, offset, n)
                        fileHeaderPos += n
                        offset += n
                        position += n
                        if (fileHeaderPos == 9) {
                            val version = fileHeaderBase[3].toInt() and 0xFF
                            val dataOffset = ((fileHeaderBase[5].toInt() and 0xFF) shl 24) or
                                ((fileHeaderBase[6].toInt() and 0xFF) shl 16) or
                                ((fileHeaderBase[7].toInt() and 0xFF) shl 8) or
                                (fileHeaderBase[8].toInt() and 0xFF)
                            supported = version == 1 && dataOffset in 9..65_536
                            if (supported) {
                                val full = ByteArray(dataOffset + 4)
                                fileHeaderBase.copyInto(full, 0, 0, 9)
                                fileHeaderFull = full
                                fileHeaderRemaining = dataOffset - 9 + 4
                                phase = Phase.FILE_HEADER_TAIL
                            }
                        }
                    }

                    Phase.FILE_HEADER_TAIL -> {
                        val full = fileHeaderFull!!
                        val n = minOf(fileHeaderRemaining, size - offset)
                        val destPos = full.size - fileHeaderRemaining
                        chunk.copyInto(full, destPos, offset, offset + n)
                        write(chunk, offset, n)
                        fileHeaderRemaining -= n
                        offset += n
                        position += n
                        if (fileHeaderRemaining == 0) {
                            if ((full.size - 4 until full.size).any { full[it] != 0.toByte() }) {
                                throw IOException("FLV 文件头的 PreviousTagSize 无效")
                            }
                            cachedFileHeader = full
                            fileHeaderFull = null
                            lastCompleteOffset = position
                            phase = Phase.TAG_HEADER
                            tagHeaderPos = 0
                            holdingForSplit = pendingSplit() != null
                        }
                    }

                    Phase.TAG_HEADER -> {
                        if (tagHeaderPos == 0 && !holdingForSplit && pendingSplit() != null) {
                            holdingForSplit = true
                        }
                        val n = minOf(11 - tagHeaderPos, size - offset)
                        chunk.copyInto(tagHeader, tagHeaderPos, offset, offset + n)
                        if (!holdingForSplit) {
                            write(chunk, offset, n)
                            position += n
                        }
                        tagHeaderPos += n
                        offset += n
                        if (tagHeaderPos == 11) {
                            tagType = tagHeader[0].toInt() and 0xFF
                            tagDataSize = ((tagHeader[1].toInt() and 0xFF) shl 16) or
                                ((tagHeader[2].toInt() and 0xFF) shl 8) or
                                (tagHeader[3].toInt() and 0xFF)
                            tagDts = ((tagHeader[7].toInt() and 0xFF).toLong() shl 24) or
                                ((tagHeader[4].toInt() and 0xFF).toLong() shl 16) or
                                ((tagHeader[5].toInt() and 0xFF).toLong() shl 8) or
                                (tagHeader[6].toInt() and 0xFF).toLong()

                            if (tagType == 8) sawAudio = true
                            if ((tagType == 8 || tagType == 9) && tagDataSize == 0 ||
                                (8..10).any { tagHeader[it] != 0.toByte() } || tagType and 0xe0 != 0
                            ) compatibleTracks = false
                            tagTrailer = 0
                            tagPrefixNeeded = when (tagType) {
                                9 -> minOf(tagDataSize, 5)
                                8 -> minOf(tagDataSize, 2)
                                else -> 0
                            }
                            if (tagPrefixNeeded > 0) {
                                tagPrefixPos = 0
                                phase = Phase.TAG_PREFIX
                            } else {
                                if (holdingForSplit) {
                                    val req = pendingSplit()
                                    if (req != null && isFallbackTimeoutReached(req)) {
                                        holdingForSplit = false
                                        tagHeaderPos = 0
                                        if (onFallbackSplitNeeded(req)) {
                                            return ChunkOutcome.STOP_FOR_RECONNECT_SPLIT
                                        }
                                    }
                                    write(tagHeader, 0, 11)
                                    position += 11
                                    holdingForSplit = false
                                }
                                currentTagIsMedia = false
                                if (tagType == 18 && tagDataSize in 1..MAX_SCRIPT_TAG_BYTES) {
                                    captureKind = CaptureKind.SCRIPT
                                    captureBuf = ByteArray(11 + tagDataSize + 4).also { tagHeader.copyInto(it, 0, 0, 11) }
                                    capturePos = 11
                                } else {
                                    captureKind = CaptureKind.NONE
                                    captureBuf = null
                                    capturePos = 0
                                }
                                tagBodyRemaining = tagDataSize + 4
                                phase = Phase.TAG_BODY
                            }
                        }
                    }

                    Phase.TAG_PREFIX -> {
                        val n = minOf(tagPrefixNeeded - tagPrefixPos, size - offset)
                        chunk.copyInto(tagPrefix, tagPrefixPos, offset, offset + n)
                        if (!holdingForSplit) {
                            write(chunk, offset, n)
                            position += n
                        }
                        tagPrefixPos += n
                        offset += n
                        if (tagPrefixPos == tagPrefixNeeded) {
                            var isVideoConfig = false
                            var isAudioConfig = false
                            var isVideoKeyframe = false
                            var isMedia = false

                            val observedWallClock = System.currentTimeMillis()
                            if (tagType == 9) {
                                val flags = tagPrefix[0].toInt() and 0xff
                                val enhanced = flags and 0x80 != 0
                                val frameType = (flags ushr 4) and 7
                                if (frameType != 5) {
                                    if (enhanced) {
                                        val packet = flags and 15
                                        if (packet in 0..3 && tagPrefixNeeded == 5) {
                                            val codec = String(tagPrefix, 1, 4, Charsets.US_ASCII)
                                            trackVideoEncoding("enhanced:$codec", codec == "avc1" || codec == "hvc1")
                                            isVideoConfig = packet == 0 && tagDataSize > 5
                                            if (packet == 0 && !isVideoConfig) compatibleTracks = false
                                            isMedia = (packet == 1 && tagDataSize > 8) || (packet == 3 && tagDataSize > 5)
                                        } else if (packet !in 4..5) {
                                            // Includes Enhanced FLV multitrack, modifiers, and incomplete FourCC.
                                            compatibleTracks = false
                                        }
                                    } else {
                                        val codec = flags and 15
                                        val supportedCodec = codec == 7 || codec == 12
                                        trackVideoEncoding("legacy:$codec", supportedCodec)
                                        val packet = if (tagPrefixNeeded >= 2) tagPrefix[1].toInt() and 0xff else -1
                                        isVideoConfig = supportedCodec && packet == 0 && tagDataSize > 5
                                        if (supportedCodec && packet == 0 && !isVideoConfig) compatibleTracks = false
                                        isMedia = if (supportedCodec) packet == 1 && tagDataSize > 5 else true
                                    }
                                    isVideoKeyframe = frameType == 1 && isMedia
                                }
                            } else {
                                val soundFormat = (tagPrefix[0].toInt() and 0xff) ushr 4
                                if (soundFormat == 10 && tagPrefixNeeded == 2) {
                                    val packet = tagPrefix[1].toInt() and 0xff
                                    isAudioConfig = packet == 0 && tagDataSize >= 4
                                    isMedia = packet == 1 && tagDataSize > 2
                                    if (!isAudioConfig && !isMedia) compatibleTracks = false
                                } else {
                                    compatibleTracks = false
                                    isMedia = true
                                }
                            }
                            if (isMedia && firstMediaDts == null) {
                                firstMediaDts = tagDts
                                firstMediaWallClockMs = observedWallClock
                            }

                            if (holdingForSplit) {
                                val req = pendingSplit()
                                val canSeamless = req != null && isVideoKeyframe &&
                                    cachedFileHeader != null && readyTracks() &&
                                    completedMediaTagsInSegment > 0 && canSplitInStream()
                                if (canSeamless) {
                                    val point = VideoCutPoint(
                                        firstMediaDts!!, firstMediaWallClockMs, tagDts, observedWallClock,
                                    )
                                    rolloverKeyframe = onKeyframeSplit(point, req!!)
                                }
                                if (!rolloverKeyframe && req != null && isFallbackTimeoutReached(req) &&
                                    onFallbackSplitNeeded(req)
                                ) return ChunkOutcome.STOP_FOR_RECONNECT_SPLIT
                                holdingConfig = req != null && tagDataSize <= MAX_CONFIG_TAG_BYTES &&
                                    ((isVideoConfig && cachedVideoConfig != null) ||
                                        (isAudioConfig && cachedAudioConfig != null))
                                if (!holdingConfig) {
                                    write(tagHeader, 0, tagHeader.size)
                                    write(tagPrefix, 0, tagPrefixNeeded)
                                    position += tagHeader.size + tagPrefixNeeded
                                }
                                holdingForSplit = false
                            }

                            currentTagIsMedia = isMedia
                            val kind = when {
                                isVideoConfig && tagDataSize <= MAX_CONFIG_TAG_BYTES -> CaptureKind.VIDEO_CONFIG
                                isAudioConfig && tagDataSize <= MAX_CONFIG_TAG_BYTES -> CaptureKind.AUDIO_CONFIG
                                else -> CaptureKind.NONE
                            }
                            if (kind != CaptureKind.NONE) {
                                captureKind = kind
                                captureBuf = ByteArray(11 + tagDataSize + 4).also {
                                    tagHeader.copyInto(it, 0, 0, 11)
                                    tagPrefix.copyInto(it, 11, 0, tagPrefixNeeded)
                                }
                                capturePos = 11 + tagPrefixNeeded
                            } else {
                                captureKind = CaptureKind.NONE
                                captureBuf = null
                                capturePos = 0
                            }
                            tagBodyRemaining = (tagDataSize - tagPrefixNeeded) + 4
                            phase = Phase.TAG_BODY
                        }
                    }

                    Phase.TAG_BODY -> {
                        val n = minOf(tagBodyRemaining, size - offset)
                        if (!holdingConfig) {
                            write(chunk, offset, n)
                            position += n
                        }
                        captureBuf?.let { buf ->
                            chunk.copyInto(buf, capturePos, offset, offset + n)
                            capturePos += n
                        }
                        val trailerBytes = (n - (tagBodyRemaining - 4).coerceAtLeast(0)).coerceAtLeast(0)
                        for (i in offset + n - trailerBytes until offset + n) {
                            tagTrailer = (tagTrailer shl 8) or (chunk[i].toInt() and 0xff)
                        }
                        tagBodyRemaining -= n
                        offset += n
                        if (tagBodyRemaining == 0) {
                            if (tagTrailer != tagHeader.size + tagDataSize) {
                                throw IOException("FLV PreviousTagSize 无效")
                            }
                            if (holdingConfig) {
                                val config = checkNotNull(captureBuf)
                                val previous = if (captureKind == CaptureKind.VIDEO_CONFIG) cachedVideoConfig else cachedAudioConfig
                                val request = pendingSplit()
                                if (request != null && configChanged(previous, config) && onFallbackSplitNeeded(request)) {
                                    return ChunkOutcome.STOP_FOR_RECONNECT_SPLIT
                                }
                                write(config, 0, config.size)
                                position += config.size
                                holdingConfig = false
                            }
                            lastCompleteOffset = position
                            if (currentTagIsMedia) {
                                completedMediaTagsInSegment++
                                lastMediaWallClockMs = firstMediaWallClockMs + (tagDts - firstMediaDts!!).toInt()
                            }
                            val captured = captureBuf
                            if (captured != null && capturePos == captured.size) {
                                when (captureKind) {
                                    CaptureKind.SCRIPT -> hasStandardMetadata = hasStandardMetadata ||
                                        hasMetadataName(captured, tagDataSize)
                                    CaptureKind.VIDEO_CONFIG -> cachedVideoConfig = checkedConfig(cachedVideoConfig, captured)
                                    CaptureKind.AUDIO_CONFIG -> cachedAudioConfig = checkedConfig(cachedAudioConfig, captured)
                                    CaptureKind.NONE -> Unit
                                }
                            }
                            if (rolloverKeyframe) {
                                onKeyframeWritten()
                                rolloverKeyframe = false
                            }
                            captureKind = CaptureKind.NONE
                            captureBuf = null
                            capturePos = 0
                            tagHeaderPos = 0
                            phase = Phase.TAG_HEADER
                            holdingForSplit = pendingSplit() != null
                        }
                    }
                }
            }
            return ChunkOutcome.CONTINUE
        }

        private fun trackVideoEncoding(encoding: String, supported: Boolean) {
            if (!supported || (videoEncoding != null && videoEncoding != encoding)) compatibleTracks = false
            videoEncoding = encoding
        }

        private fun readyTracks(): Boolean =
            compatibleTracks && cachedVideoConfig != null && (!sawAudio || cachedAudioConfig != null)

        private fun configChanged(previous: ByteArray?, current: ByteArray): Boolean =
            previous != null && (previous.size != current.size ||
                (11 until current.size - 4).any { previous[it] != current[it] })

        private fun checkedConfig(previous: ByteArray?, current: ByteArray): ByteArray {
            if (configChanged(previous, current)) compatibleTracks = false
            return current
        }

        private fun isFallbackTimeoutReached(req: SplitRequest): Boolean {
            val waitedMs = elapsedMs() - req.requestedAtMs
            return !compatibleTracks || waitedMs >= keyframeTimeoutMs ||
                (!readyTracks() && waitedMs >= noConfigTimeoutMs)
        }

        private fun hasMetadataName(tag: ByteArray, size: Int): Boolean =
            size >= METADATA_NAME.size && METADATA_NAME.indices.all { tag[11 + it] == METADATA_NAME[it] }

        private fun patchTagTimestamp(tagBytes: ByteArray, dts: Long): ByteArray {
            val copy = tagBytes.copyOf()
            copy[4] = ((dts ushr 16) and 0xFF).toByte()
            copy[5] = ((dts ushr 8) and 0xFF).toByte()
            copy[6] = (dts and 0xFF).toByte()
            copy[7] = ((dts ushr 24) and 0xFF).toByte()
            return copy
        }
    }
}
