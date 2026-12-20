package com.mumaomeme.bilidanmaku.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.ArrayDeque
import kotlin.math.abs

class BoundedDedup(private val maxSize: Int = 500) {
    private val queue = ArrayDeque<String>(maxSize)
    private val seen = HashSet<String>(maxSize)

    operator fun contains(key: String): Boolean = key in seen

    fun keys(): List<String> = queue.toList()

    fun seed(key: String) {
        if (seen.contains(key)) return
        if (queue.size >= maxSize) {
            val oldest = queue.removeFirst()
            seen.remove(oldest)
        }
        queue.addLast(key)
        seen.add(key)
    }
}

data class SessionMetadata(
    val sessionKey: String,
    var userName: String,
    var uid: Long,
    val roomId: Int,
    var roomTitle: String,
    var area: String,
    var parentArea: String,
    var liveStartTimeMs: Long,
    var broadcastStartProvisional: Boolean,
    var recordStartTimeMs: Long,
    var lastEventTimeMs: Long,
    var danmakuCount: Int = 0,
    var scCount: Int = 0,
    var giftCount: Int = 0,
    var published: Boolean = false,
    var targetFileName: String = "",
    var broadcastStartTimeMs: Long = liveStartTimeMs,
    var segmentIndex: Int = 0,
    var frozen: Boolean = false,
    var priorDanmakuCount: Int = 0,
    var priorScCount: Int = 0,
    var priorGiftCount: Int = 0,
    val recentDanmakuKeys: List<String> = emptyList(),
    val recentScKeys: List<String> = emptyList(),
    var chapters: List<Chapter> = emptyList(),
    var spans: List<VideoSpan> = emptyList(),
    var marks: List<Long> = emptyList(),
    var lastMarkMs: Long = 0,
    val recentGiftKeys: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("session_key", sessionKey)
        put("chapters",JSONArray(chapters.map { it.json() }))
        put("spans",JSONArray(spans.map { it.json() }))
        put("marks_ms", JSONArray(marks))
        put("last_mark_ms", lastMarkMs)
        put("user_name", userName)
        put("uid", uid)
        put("room_id", roomId)
        put("room_title", roomTitle)
        put("area", area)
        put("parent_area", parentArea)
        put("live_start_time_ms", liveStartTimeMs)
        put("broadcast_start_time_ms", broadcastStartTimeMs)
        put("broadcast_start_provisional", broadcastStartProvisional)
        put("record_start_time_ms", recordStartTimeMs)
        put("last_event_time_ms", lastEventTimeMs)
        put("published", published)
        put("segment_index", segmentIndex)
        if (frozen) {
            put("frozen", true)
        }
        if (targetFileName.isNotEmpty()) {
            put("target_filename", targetFileName)
        }
        put(
            "counts",
            JSONObject().apply {
                put("d", danmakuCount)
                put("sc", scCount)
                put("gift", giftCount)
            }
        )
        if (recentDanmakuKeys.isNotEmpty()) put("recent_d", JSONArray(recentDanmakuKeys))
        if (recentScKeys.isNotEmpty()) put("recent_sc", JSONArray(recentScKeys))
        if (recentGiftKeys.isNotEmpty()) put("recent_gift", JSONArray(recentGiftKeys))
        if (priorDanmakuCount > 0 || priorScCount > 0 || priorGiftCount > 0) {
            put(
                "prior_counts",
                JSONObject().apply {
                    put("d", priorDanmakuCount)
                    put("sc", priorScCount)
                    put("gift", priorGiftCount)
                }
            )
        }
    }

    companion object {
        fun fromJson(obj: JSONObject, fallbackKey: String): SessionMetadata {
            val counts = obj.optJSONObject("counts")
            val prior = obj.optJSONObject("prior_counts")
            val now = System.currentTimeMillis()
            val liveStart = obj.optLong("live_start_time_ms", now)
            val broadcastStart = obj.optLong("broadcast_start_time_ms", liveStart).takeIf { it > 0L } ?: liveStart
            fun keys(name: String): List<String> {
                val array = obj.optJSONArray(name) ?: return emptyList()
                return (maxOf(0, array.length() - 500) until array.length()).mapNotNull { array.opt(it) as? String }
            }
            return SessionMetadata(
                chapters = obj.rows("chapters").mapNotNull {
                    val time = it.optLong("ms", -1L)
                    if (time < 0) null else Chapter(time, it.optString("title"), it.optString("area"), it.optString("parent_area"))
                },
                spans = obj.rows("spans").mapNotNull {
                    val file = it.optString("file")
                    val start = it.optLong("start", -1L)
                    val end = it.optLong("end", -1L)
                    if (file.isBlank() || start < 0 || end <= start) null else VideoSpan(file, start, end)
                },
                sessionKey = obj.optString("session_key", fallbackKey).ifBlank { fallbackKey },
                userName = obj.optString("user_name", "").ifBlank { obj.optLong("uid", 0L).toString() },
                uid = obj.optLong("uid", 0L),
                roomId = obj.optInt("room_id", 0),
                roomTitle = obj.optString("room_title", "live"),
                area = obj.optString("area", ""),
                parentArea = obj.optString("parent_area", ""),
                liveStartTimeMs = liveStart,
                broadcastStartProvisional = obj.optBoolean("broadcast_start_provisional", obj.optBoolean("live_start_provisional", false)),
                recordStartTimeMs = obj.optLong("record_start_time_ms", now),
                lastEventTimeMs = obj.optLong("last_event_time_ms", now),
                danmakuCount = counts?.optInt("d", 0) ?: 0,
                scCount = counts?.optInt("sc", 0) ?: 0,
                giftCount = counts?.optInt("gift", 0) ?: 0,
                published = obj.optBoolean("published", false),
                targetFileName = obj.optString("target_filename", ""),
                broadcastStartTimeMs = broadcastStart,
                segmentIndex = obj.optInt("segment_index", 0).coerceAtLeast(0),
                frozen = obj.optBoolean("frozen", false),
                priorDanmakuCount = prior?.optInt("d", 0)?.coerceAtLeast(0) ?: 0,
                priorScCount = prior?.optInt("sc", 0)?.coerceAtLeast(0) ?: 0,
                priorGiftCount = prior?.optInt("gift", 0)?.coerceAtLeast(0) ?: 0,
                recentDanmakuKeys = keys("recent_d"),
                recentScKeys = keys("recent_sc"),
                marks = obj.optJSONArray("marks_ms")?.let { a ->
                    (0 until a.length()).mapNotNull { a.optLong(it, -1L).takeIf { ms -> ms >= 0 } }
                }.orEmpty(),
                lastMarkMs = obj.optLong("last_mark_ms", 0),
                recentGiftKeys = keys("recent_gift"),
            )
        }
    }
}

class XmlSessionWriter private constructor(
    private val outputDir: File,
    initialMeta: SessionMetadata,
    private val eventsJsonlFile: File,
    private val metaFile: File,
    private val logger: RecorderLogger? = null,
    private val flushIntervalMs: Long = 2000L,
    private val onDiskFlushed: (() -> Unit)? = null,
    private val fault: ((String) -> Unit)? = null,
) {
    private val ioLock = Any()
    @Volatile var meta: SessionMetadata = initialMeta
        private set
    private var stream: RandomAccessFile? = null
    private var appendOffset = 0L
    private val stagingDir = requireNotNull(eventsJsonlFile.parentFile)
    private val journal = File(stagingDir, "${meta.sessionKey}.cut.json")
    private val danmakuDedup = BoundedDedup(500)
    private val scDedup = BoundedDedup(500)
    private val giftDedup = BoundedDedup(500)

    private var flushRetryRequired = false
    private var eventsSinceDiskFlush = 0
    private var eventsSinceMetaFlush = 0
    private var lastMetaFlushMs = System.currentTimeMillis()
    @Volatile
    private var closed = false

    private val flushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushJob: Job

    init {
        meta.recentDanmakuKeys.forEach(danmakuDedup::seed)
        meta.recentScKeys.forEach(scDedup::seed)
        meta.recentGiftKeys.forEach(giftDedup::seed)
        sanitizeAndSeedFromExisting()
        appendOffset = eventsJsonlFile.length()
        writeMetadata(metaFile, meta)
        flushJob = flushScope.launch {
            while (isActive && !closed) {
                delay(flushIntervalMs)
                if (!closed) {
                    flushEvents()
                }
            }
        }
    }

    private fun sanitizeAndSeedFromExisting() {
        if (!eventsJsonlFile.isFile || eventsJsonlFile.length() == 0L) {
            meta.danmakuCount = 0
            meta.scCount = 0
            meta.giftCount = 0
            return
        }
        var needsRewrite = RandomAccessFile(eventsJsonlFile, "r").use { file ->
            file.seek(file.length() - 1L)
            file.read() != '\n'.code
        }
        var danmakuCount = 0
        var scCount = 0
        var giftCount = 0
        eventsJsonlFile.useLines(StandardCharsets.UTF_8) { lines ->
            lines.forEach { line ->
                when (val event = parseJsonlEvent(line)) {
                    is ParsedEvent.Danmaku -> {
                        danmakuDedup.seed(event.dedupKey)
                        danmakuCount++
                    }
                    is ParsedEvent.SuperChat -> {
                        scDedup.seed(event.scId)
                        scCount++
                    }
                    is ParsedEvent.Gift -> {
                        giftDedup.seed(event.dedupKey)
                        giftCount++
                    }
                    else -> needsRewrite = true
                }
            }
        }
        if (needsRewrite) {
            val temporary = File(stagingDir, "${eventsJsonlFile.name}.xml-write")
            try {
                FileOutputStream(temporary).use { file ->
                    val repaired = file.bufferedWriter(StandardCharsets.UTF_8)
                    eventsJsonlFile.useLines(StandardCharsets.UTF_8) { lines ->
                        lines.filter { parseJsonlEvent(it) != null }.forEach {
                            repaired.write(it)
                            repaired.write("\n")
                        }
                    }
                    repaired.flush()
                    file.fd.sync()
                }
                moveAtomic(temporary, eventsJsonlFile)
                logger?.warn("XmlWriter", "Sanitized incomplete JSONL tail in ${eventsJsonlFile.name}")
            } finally {
                Files.deleteIfExists(temporary.toPath())
            }
        }
        meta.danmakuCount = danmakuCount
        meta.scCount = scCount
        meta.giftCount = giftCount
    }

    val liveStartMs: Long get() = meta.liveStartTimeMs
    val broadcastStartMs: Long get() = meta.broadcastStartTimeMs
    val isBroadcastStartProvisional: Boolean get() = meta.broadcastStartProvisional
    val completedSegments: Int get() = if (meta.segmentIndex > 1) meta.segmentIndex - 1 else 0
    val totalDanmakuCount: Int get() = meta.priorDanmakuCount + meta.danmakuCount
    val totalScCount: Int get() = meta.priorScCount + meta.scCount
    val totalGiftCount: Int get() = meta.priorGiftCount + meta.giftCount

    fun stagingFileBytes(): Long = runCatching {
        if (eventsJsonlFile.isFile) eventsJsonlFile.length() else 0L
    }.getOrDefault(0L)

    fun calibrateLiveStartTime(authoritativeStartMs: Long): Boolean {
        synchronized(ioLock) {
            if (closed || authoritativeStartMs <= 1_000_000_000_000L) return false
            finishPendingCut()
            if (!meta.broadcastStartProvisional) return false
            val updated = meta.copy(
                broadcastStartTimeMs = authoritativeStartMs,
                liveStartTimeMs = if (meta.segmentIndex == 0) authoritativeStartMs else meta.liveStartTimeMs,
                broadcastStartProvisional = false,
            )
            writeMetadata(metaFile, updated)
            meta = updated
            return true
        }
    }

    fun recordSpan(span: VideoSpan) = synchronized(ioLock) {
        if (!closed) {
            finishPendingCut()
            val updated = meta.copy(spans = meta.spans + span)
            writeMetadata(metaFile,updated)
            meta = updated
        }
    }

    fun updateMetadata(
        roomTitle: String? = null,
        area: String? = null,
        parentArea: String? = null,
        userName: String? = null,
        chapterMs: Long? = null,
    ) {
        synchronized(ioLock) {
            if (closed) return
            finishPendingCut()
            val updated = meta.copy(
                roomTitle = roomTitle ?: meta.roomTitle,
                area = area ?: meta.area,
                parentArea = parentArea ?: meta.parentArea,
                userName = userName?.takeIf { it.isNotBlank() } ?: meta.userName,
            )
            if (updated != meta) {
                if (chapterMs != null && (updated.roomTitle != meta.roomTitle || updated.area != meta.area || updated.parentArea != meta.parentArea))
                    updated.chapters = meta.chapters + Chapter(chapterMs,updated.roomTitle,updated.area,updated.parentArea)
                writeMetadata(metaFile, updated)
                meta = updated
            }
        }
    }

    private fun activeStream(): RandomAccessFile {
        val file = stream ?: RandomAccessFile(eventsJsonlFile, "rw").also { stream = it }
        val length = file.length()
        if (length < appendOffset) throw IOException("XML staging ended before the last committed byte")
        if (length > appendOffset) file.setLength(appendOffset)
        file.seek(appendOffset)
        return file
    }

    private fun closeActiveStream() {
        val file = stream
        stream = null
        file?.close()
    }

    private fun flushActive() {
        try {
            val file = activeStream()
            fault?.invoke("flush")
            file.fd.sync()
            eventsSinceDiskFlush = 0
            flushRetryRequired = false
        } catch (err: IOException) {
            flushRetryRequired = true
            runCatching { closeActiveStream() }.onFailure(err::addSuppressed)
            throw err
        }
    }

    fun writeEvent(event: ParsedEvent): Boolean = synchronized(ioLock) {
        if (closed) return false
        finishPendingCut()
        val (dedup, key, line) = when (event) {
            is ParsedEvent.Danmaku -> Triple(danmakuDedup, event.dedupKey, event.toJson())
            is ParsedEvent.SuperChat -> Triple(scDedup, event.scId, event.toJson())
            is ParsedEvent.Gift -> Triple(giftDedup, event.dedupKey, event.toJson())
            else -> return false
        }
        if (flushRetryRequired) flushActive()
        if (key in dedup) return false

        val bytes = (line.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
        val file = activeStream()
        try {
            if (fault == null) {
                file.write(bytes)
            } else {
                val half = bytes.size / 2
                file.write(bytes, 0, half)
                fault.invoke("write-event")
                file.write(bytes, half, bytes.size - half)
            }
            if (eventsSinceDiskFlush >= 29) {
                fault?.invoke("flush")
                file.fd.sync()
                eventsSinceDiskFlush = 0
            } else {
                eventsSinceDiskFlush++
            }
        } catch (err: IOException) {
            runCatching { file.setLength(appendOffset) }.onFailure(err::addSuppressed)
            runCatching { closeActiveStream() }.onFailure(err::addSuppressed)
            throw err
        }
        appendOffset += bytes.size
        dedup.seed(key)
        when (event) {
            is ParsedEvent.Danmaku -> meta.danmakuCount++
            is ParsedEvent.SuperChat -> meta.scCount++
            is ParsedEvent.Gift -> meta.giftCount++
            else -> Unit
        }
        val now = System.currentTimeMillis()
        meta.lastEventTimeMs = now
        eventsSinceMetaFlush++
        if (eventsSinceMetaFlush >= 100 || now - lastMetaFlushMs >= 30_000L) {
            // The event is already committed. Retry a failed checkpoint on a later event.
            try {
                writeMetadata(metaFile, meta)
                eventsSinceMetaFlush = 0
                lastMetaFlushMs = now
            } catch (err: IOException) {
                if (eventsSinceMetaFlush == 100 || now - lastMetaFlushMs >= 30_000L) {
                    logger?.warn("XmlWriter", "Metadata checkpoint failed: ${err.message}")
                    lastMetaFlushMs = now
                }
                eventsSinceMetaFlush = 0
            }
        }
        true
    }

    fun bookmark(now: Long): Boolean = synchronized(ioLock) {
        if (closed) return false
        finishPendingCut()
        if (meta.lastMarkMs > 0 && now - meta.lastMarkMs < 3000) return false
        val updated = meta.copy(marks = meta.marks + now, lastMarkMs = now,
            lastEventTimeMs = maxOf(meta.lastEventTimeMs, now))
        writeMetadata(metaFile, updated)
        meta = updated
        true
    }

    fun flushEvents() {
        val flushed = synchronized(ioLock) {
            if (closed || eventsSinceDiskFlush <= 0) return
            runCatching {
                flushActive()
                closeActiveStream()
            }.isSuccess
        }
        if (flushed) onDiskFlushed?.invoke()
    }

    /** Freeze a byte boundary, then stream the requested interval outside the writer lock.
     * The open descriptor survives normal staging cleanup on Android. */
    fun exportReplay(start: Long, end: Long, xml: File) {
        require(end > start && !xml.exists())
        val (info,input,size) = synchronized(ioLock) {
            check(!closed)
            finishPendingCut()
            val info = meta.copy(liveStartTimeMs=start,recordStartTimeMs=start,lastEventTimeMs=end,
                marks=meta.marks.filter { it in start until end },
                chapters=meta.chapters.filter { it.ms in start until end }, spans=emptyList(),segmentIndex=0)
            Triple(info,eventsJsonlFile.inputStream(),appendOffset)
        }
        val temp = File(xml.parentFile,xml.name+".assembling")
        try {
            input.use { stream ->
                val limited = object: java.io.FilterInputStream(stream) {
                    var remaining = size
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (remaining==0L) return -1
                        val n = super.read(b,off,minOf(len.toLong(),remaining).toInt())
                        if (n>0) remaining -= n
                        return n
                    }
                }
                temp.bufferedWriter().use { out ->
                    out.write(renderXmlHeader(info,end))
                    limited.bufferedReader().forEachLine { line ->
                        val text = when (val ev = parseJsonlEvent(line)) {
                            is ParsedEvent.Danmaku -> if (ev.tsMs in start until end) ev.toXmlLine(start) else ""
                            is ParsedEvent.SuperChat -> if (ev.tsMs in start until end) ev.toXmlLine(start) else ""
                            is ParsedEvent.Gift -> if (ev.tsMs in start until end) ev.toXmlLine(start) else ""
                            else -> ""
                        }
                        out.write(text)
                    }
                    out.write("</i>\n")
                }
            }
            moveAtomic(temp,xml)
            PocketSession.publish(xml,info)
        } finally { temp.delete() }
    }

    /**
     * Non-destructively exports a complete XML snapshot of all events collected so far in the current segment,
     * without clearing staging or interrupting live recording.
     */
    fun exportSnapshot(snapshotTimeMs: Long = System.currentTimeMillis()): File {
        val tempCopy = File(stagingDir, "${meta.sessionKey}.snap_${snapshotTimeMs}_${System.nanoTime()}.tmp")
        return try {
            val snapshotMeta = synchronized(ioLock) {
                check(!closed) { "XmlSessionWriter already finalized" }
                finishPendingCut()
                flushActive()
                eventsJsonlFile.inputStream().buffered(32768).use { input ->
                    tempCopy.outputStream().buffered(32768).use { out ->
                        fault?.invoke("snapshot-copy")
                        input.copyTo(out)
                    }
                }
                meta.copy(lastEventTimeMs = snapshotTimeMs)
            }
            val filename = DanmakuParser.buildXmlSnapshotFilename(
                snapshotMeta.userName,
                snapshotMeta.uid,
                snapshotMeta.broadcastStartTimeMs,
                snapshotMeta.roomTitle,
                snapshotTimeMs,
            )
            val target = uniqueXmlFile(outputDir, filename)
            assembleXmlFile(outputDir, snapshotMeta, tempCopy, snapshotTimeMs, preselectedTarget = target)
        } finally {
            runCatching { Files.deleteIfExists(tempCopy.toPath()) }
        }
    }

    /**
     * Cuts the active danmaku recording into a completed numbered part XML (`_p01.xml`, `_p02.xml`, ...)
     * and seamlessly rotates staging to the next segment starting at [cutTimeMs] without closing WebSocket
     * or dropping events.
     */
    fun splitSegment(
        cutTimeMs: Long = System.currentTimeMillis(),
        partitionByEventTime: Boolean = false,
    ): File {
        val published = synchronized(ioLock) {
            check(!closed) { "XmlSessionWriter already finalized" }
            finishPendingCut()
            flushActive()
            closeActiveStream()

            synchronized(transactionLock) {
                val part = meta.segmentIndex.coerceAtLeast(1)
                val frozenKey = "${meta.sessionKey}_cut_${part}_${cutTimeMs}_${System.nanoTime()}"
                val old = meta.copy()
                val frozen = old.copy(
                    chapters = old.chapters.filter { it.ms < cutTimeMs },
                    spans = old.spans.filter { it.start < cutTimeMs },
                    marks = old.marks.filter { it < cutTimeMs },
                    sessionKey = frozenKey, lastEventTimeMs = cutTimeMs,
                    published = false, targetFileName = "", segmentIndex = part, frozen = true,
                )
                val next = old.copy(
                    chapters = old.chapters.filter { it.ms >= cutTimeMs },
                    spans = old.spans.filter { it.end > cutTimeMs },
                    marks = old.marks.filter { it >= cutTimeMs },
                    liveStartTimeMs = cutTimeMs, recordStartTimeMs = cutTimeMs,
                    lastEventTimeMs = cutTimeMs, targetFileName = "", segmentIndex = part + 1,
                    danmakuCount = 0, scCount = 0, giftCount = 0,
                    recentDanmakuKeys = danmakuDedup.keys(),
                    recentScKeys = scDedup.keys(),
                    recentGiftKeys = giftDedup.keys(),
                )
                val cut = CutTransaction(stagingDir, old, frozen, next, partitionByEventTime)
                try {
                    if (partitionByEventTime) {
                        frozen.danmakuCount = 0
                        frozen.scCount = 0
                        frozen.giftCount = 0
                        cut.partitionEvents()
                    } else {
                        FileOutputStream(cut.preparedNext).use { it.fd.sync() }
                    }
                    next.priorDanmakuCount += frozen.danmakuCount
                    next.priorScCount += frozen.scCount
                    next.priorGiftCount += frozen.giftCount
                    writeDurableText(journal, cut.toJson().toString(2))
                    cut.commit(fault)
                } catch (err: Exception) {
                    if (journal.isFile) {
                        runCatching { cut.rollback(fault) }.onFailure(err::addSuppressed)
                    } else {
                        runCatching { cut.removePreparedFiles() }.onFailure(err::addSuppressed)
                    }
                    throw err
                }
                adoptCommittedCut(next)
                cut.finish()
                fault?.invoke("before-xml-publish")
                cut.publish(outputDir, logger)
            }
        }
        onDiskFlushed?.invoke()
        return published
    }

    private fun adoptCommittedCut(next: SessionMetadata) {
        meta = next
        appendOffset = eventsJsonlFile.length()
        eventsSinceDiskFlush = 0
        eventsSinceMetaFlush = 0
        lastMetaFlushMs = System.currentTimeMillis()
    }

    private fun finishPendingCut() {
        if (!journal.isFile) return
        synchronized(transactionLock) {
            if (!journal.isFile) return
            val cut = CutTransaction.read(stagingDir, journal)
            cut.commit()
            adoptCommittedCut(cut.next)
            cut.finish()
            runCatching { cut.publish(outputDir, logger) }.onFailure {
                logger?.warn("XmlWriter", "Deferred XML publication: ${it.message}")
            }
        }
    }

    fun finalizeSession(liveEndMs: Long = System.currentTimeMillis()): File {
        synchronized(ioLock) {
            if (closed) {
                throw IllegalStateException("XmlSessionWriter already finalized")
            }
            closed = true
            flushJob.cancel()
            flushScope.cancel()
            try {
                finishPendingCut()
                flushActive()
            } finally {
                runCatching { closeActiveStream() }
            }

            if (meta.published) {
                cleanupStagingFiles()
                return findExistingOrAssemble(liveEndMs)
            }

            return publishSessionXml(
                outputDir = outputDir,
                meta = meta,
                metaFile = metaFile,
                eventsJsonlFile = eventsJsonlFile,
                liveEndMs = liveEndMs,
                logger = logger,
            )
        }
    }

    private fun findExistingOrAssemble(liveEndMs: Long): File {
        if (meta.targetFileName.isNotBlank()) {
            val existing = File(outputDir, meta.targetFileName)
            if (isCompleteXmlFile(existing)) return existing
        }
        val candidate = File(outputDir, defaultXmlFilename(meta))
        return if (isCompleteXmlFile(candidate)) candidate else assembleXmlFile(outputDir, meta, eventsJsonlFile, liveEndMs)
    }

    private fun cleanupStagingFiles() {
        for (f in listOf(eventsJsonlFile, metaFile)) {
            if (f.exists() && !f.delete()) {
                logger?.warn("XmlWriter", "Failed to delete staging file: ${f.name}")
            }
        }
    }

    private class CutTransaction(
        staging: File,
        val old: SessionMetadata,
        val frozen: SessionMetadata,
        val next: SessionMetadata,
        val partition: Boolean,
    ) {
        private val journal = File(staging, "${old.sessionKey}.cut.json")
        private val activeEvents = File(staging, "${old.sessionKey}.events.jsonl")
        private val activeMeta = File(staging, "${old.sessionKey}.meta.json")
        private val frozenEvents = File(staging, "${frozen.sessionKey}.events.jsonl")
        private val frozenMeta = File(staging, "${frozen.sessionKey}.meta.json")
        private val original = if (partition) File(staging, "${frozen.sessionKey}.original.cut-work") else frozenEvents
        private val preparedFrozen = File(staging, "${frozen.sessionKey}.old.cut-work")
        val preparedNext = File(staging, "${frozen.sessionKey}.next.cut-work")

        fun toJson(): JSONObject = JSONObject()
            .put("old", old.toJson())
            .put("frozen", frozen.toJson())
            .put("next", next.toJson())
            .put("partition", partition)

        fun partitionEvents() {
            FileOutputStream(preparedFrozen).use { oldFile ->
                FileOutputStream(preparedNext).use { nextFile ->
                    val oldOut = oldFile.buffered()
                    val nextOut = nextFile.buffered()
                    activeEvents.useLines(StandardCharsets.UTF_8) { lines ->
                        lines.forEach { line ->
                            val event = parseJsonlEvent(line)
                            val timestamp = when (event) {
                                is ParsedEvent.Danmaku -> event.tsMs
                                is ParsedEvent.SuperChat -> event.tsMs
                                is ParsedEvent.Gift -> event.tsMs
                                else -> Long.MIN_VALUE
                            }
                            val goesNext = timestamp >= next.liveStartTimeMs
                            val target = if (goesNext) next else frozen
                            when (event) {
                                is ParsedEvent.Danmaku -> target.danmakuCount++
                                is ParsedEvent.SuperChat -> target.scCount++
                                is ParsedEvent.Gift -> target.giftCount++
                                else -> Unit
                            }
                            val out = if (goesNext) nextOut else oldOut
                            out.write(line.toByteArray(StandardCharsets.UTF_8))
                            out.write('\n'.code)
                        }
                    }
                    oldOut.flush()
                    nextOut.flush()
                    oldFile.fd.sync()
                    nextFile.fd.sync()
                }
            }
        }

        private fun installedMetadata() =
            SessionMetadata.fromJson(JSONObject(activeMeta.readText(StandardCharsets.UTF_8)), old.sessionKey)

        private fun isCommitted(installed: SessionMetadata): Boolean =
            installed.segmentIndex == next.segmentIndex && installed.liveStartTimeMs == next.liveStartTimeMs

        fun commit(fault: ((String) -> Unit)? = null) {
            val installed = installedMetadata()
            if (isCommitted(installed)) return
            if (installed.segmentIndex != old.segmentIndex) throw IOException("Unexpected XML segment for ${old.sessionKey}")
            if (!original.exists()) moveAtomic(activeEvents, original)
            if (partition && !frozenEvents.exists()) moveAtomic(preparedFrozen, frozenEvents)
            fault?.invoke("before-frozen-metadata")
            writeMetadata(frozenMeta, frozen)
            if (preparedNext.exists()) {
                if (activeEvents.exists()) throw IOException("XML continuation path is occupied")
                moveAtomic(preparedNext, activeEvents)
            }
            if (!activeEvents.isFile) throw IOException("XML continuation is missing")
            fault?.invoke("before-active-metadata")
            writeMetadata(activeMeta, next)
        }

        fun rollback(fault: ((String) -> Unit)?) {
            if (isCommitted(installedMetadata())) return
            if (original.isFile) {
                if (activeEvents.exists()) {
                    // Evacuate this transaction's continuation before restoring the original.
                    if (preparedNext.exists() || !activeEvents.isFile) {
                        throw IOException("Cannot restore XML staging over an unrelated file")
                    }
                    moveAtomic(activeEvents, preparedNext)
                }
                fault?.invoke("restore-original")
                moveAtomic(original, activeEvents)
            }
            Files.deleteIfExists(frozenMeta.toPath())
            Files.deleteIfExists(journal.toPath())
            if (partition) Files.deleteIfExists(frozenEvents.toPath())
            removePreparedFiles()
        }

        fun removePreparedFiles() {
            Files.deleteIfExists(preparedFrozen.toPath())
            Files.deleteIfExists(preparedNext.toPath())
        }

        fun finish() {
            if (partition) Files.deleteIfExists(original.toPath())
            removePreparedFiles()
            Files.deleteIfExists(journal.toPath())
        }

        fun publish(outputDir: File, logger: RecorderLogger?): File =
            publishSessionXml(outputDir, frozen, frozenMeta, frozenEvents, frozen.lastEventTimeMs, logger)

        companion object {
            fun read(staging: File, journal: File): CutTransaction {
                val root = JSONObject(journal.readText(StandardCharsets.UTF_8))
                val key = journal.name.removeSuffix(".cut.json")
                val old = SessionMetadata.fromJson(root.getJSONObject("old"), key)
                val frozen = SessionMetadata.fromJson(root.getJSONObject("frozen"), "")
                val next = SessionMetadata.fromJson(root.getJSONObject("next"), key)
                check(old.sessionKey == key && next.sessionKey == key &&
                    frozen.sessionKey.startsWith("${key}_cut_") &&
                    frozen.sessionKey.none { it == '/' || it == '\\' } &&
                    next.segmentIndex == old.segmentIndex.coerceAtLeast(1) + 1
                ) { "Invalid XML cut journal: ${journal.name}" }
                return CutTransaction(staging, old, frozen, next, root.getBoolean("partition"))
            }
        }
    }

    companion object {
        const val RECORDER_TAG = "bili-danmaku-android/1.0"
        const val STAGING_DIR_NAME = ".recording"

        private val transactionLock = Any()

        private fun moveAtomic(source: File, target: File) {
            try {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        private fun writeDurableText(target: File, content: String) {
            val temporary = File(target.parentFile, "${target.name}.xml-write")
            try {
                FileOutputStream(temporary).use { file ->
                    file.write(content.toByteArray(StandardCharsets.UTF_8))
                    file.fd.sync()
                }
                moveAtomic(temporary, target)
            } finally {
                Files.deleteIfExists(temporary.toPath())
            }
        }

        private fun writeMetadata(target: File, metadata: SessionMetadata) =
            writeDurableText(target, metadata.toJson().toString(2))

        private fun replayCuts(
            outputDir: File,
            staging: File,
            logger: RecorderLogger?,
            roomId: Int? = null,
        ): MutableList<File> {
            val recovered = mutableListOf<File>()
            val journals = staging.listFiles { _, name ->
                name.endsWith(".cut.json") && (roomId == null || name.startsWith("${roomId}_"))
            }.orEmpty()
            for (journal in journals) {
                val cut = try {
                    CutTransaction.read(staging, journal).also {
                        it.commit()
                        it.finish()
                    }
                } catch (err: Exception) {
                    if (roomId != null) throw IOException("Cannot recover ${journal.name}", err)
                    logger?.error("Recovery", "Failed to replay ${journal.name}", err)
                    continue
                }
                runCatching { cut.publish(outputDir, logger) }
                    .onSuccess(recovered::add)
                    .onFailure { logger?.error("Recovery", "Failed to publish ${cut.frozen.sessionKey}", it) }
            }
            return recovered
        }

        private fun publishFrozenParts(outputDir: File, staging: File, roomId: Int, logger: RecorderLogger?) {
            staging.listFiles { _, name ->
                name.startsWith("${roomId}_") && name.contains("_cut_") && name.endsWith(".meta.json")
            }.orEmpty().forEach { file ->
                runCatching {
                    val key = file.name.removeSuffix(".meta.json")
                    val meta = SessionMetadata.fromJson(JSONObject(file.readText(StandardCharsets.UTF_8)), key)
                    val events = File(staging, "$key.events.jsonl")
                    if (meta.frozen && meta.sessionKey == key && events.isFile) {
                        publishSessionXml(outputDir, meta, file, events, meta.lastEventTimeMs, logger)
                    }
                }.onFailure { logger?.error("Recovery", "Failed to publish ${file.name}", it) }
            }
        }

        fun makeSessionKey(roomId: Int, liveStartMs: Long): String {
            return "${roomId}_${liveStartMs / 1000L}"
        }

        fun openOrResume(
            outputDir: File,
            roomId: Int,
            uid: Long,
            userName: String,
            roomTitle: String,
            area: String,
            parentArea: String,
            liveStartMs: Long,
            liveStartProvisional: Boolean = false,
            logger: RecorderLogger? = null,
            flushIntervalMs: Long = 2000L,
            onDiskFlushed: (() -> Unit)? = null,
            fault: ((String) -> Unit)? = null,
        ): XmlSessionWriter = synchronized(transactionLock) {
            outputDir.mkdirs()
            val staging = File(outputDir, STAGING_DIR_NAME)
            staging.mkdirs()
            replayCuts(outputDir, staging, logger, roomId)
            publishFrozenParts(outputDir, staging, roomId, logger)

            val sessionKey = makeSessionKey(roomId, liveStartMs)
            val exactEventsFile = File(staging, "$sessionKey.events.jsonl")
            val exactMetaFile = File(staging, "$sessionKey.meta.json")
            val now = System.currentTimeMillis()

            fun tryLoadCandidate(candMetaFile: File, fallbackKey: String): SessionMetadata? {
                if (!candMetaFile.isFile) return null
                return runCatching {
                    val raw = JSONObject(candMetaFile.readText(StandardCharsets.UTF_8))
                    SessionMetadata.fromJson(raw, fallbackKey)
                }.getOrNull()?.takeIf { !it.published && !it.frozen }
            }

            fun matchesSession(candidate: SessionMetadata): Boolean {
                if (candidate.roomId != roomId) return false
                val delta = abs(candidate.broadcastStartTimeMs - liveStartMs)
                return delta <= 120_000L ||
                    ((candidate.broadcastStartProvisional || liveStartProvisional) && delta <= 6L * 3600_000L)
            }

            var matchedMeta: SessionMetadata? = tryLoadCandidate(exactMetaFile, sessionKey)?.takeIf(::matchesSession)
            var matchedMetaFile: File = exactMetaFile
            var matchedEventsFile: File = exactEventsFile

            if (matchedMeta == null) {
                val otherCandidates = staging.listFiles { _, name -> name.endsWith(".meta.json") }
                    ?.sortedByDescending { it.lastModified() }
                    .orEmpty()
                var bestMeta: SessionMetadata? = null
                var bestMetaFile: File? = null
                for (candFile in otherCandidates) {
                    val cand = tryLoadCandidate(candFile, candFile.name.removeSuffix(".meta.json")) ?: continue
                    if (matchesSession(cand)) {
                        if (bestMeta == null || cand.lastEventTimeMs > bestMeta.lastEventTimeMs) {
                            bestMeta = cand
                            bestMetaFile = candFile
                        }
                    }
                }
                if (bestMeta != null && bestMetaFile != null) {
                    matchedMeta = bestMeta
                    matchedMetaFile = bestMetaFile
                    matchedEventsFile = File(staging, "${bestMeta.sessionKey}.events.jsonl")
                }
            }

            if (matchedMeta != null) {
                val loaded = matchedMeta.apply {
                    if (userName.isNotBlank()) this.userName = userName
                    if (uid > 0L) this.uid = uid
                    if (roomTitle.isNotBlank()) this.roomTitle = roomTitle
                    if (area.isNotBlank()) this.area = area
                    if (parentArea.isNotBlank()) this.parentArea = parentArea
                    if (!liveStartProvisional && (this.broadcastStartProvisional || abs(this.broadcastStartTimeMs - liveStartMs) <= 120_000L)) {
                        this.broadcastStartTimeMs = liveStartMs
                        if (this.segmentIndex == 0) {
                            this.liveStartTimeMs = liveStartMs
                        }
                        this.broadcastStartProvisional = false
                    }
                    this.lastEventTimeMs = now
                }
                logger?.info(
                    "XmlWriter",
                    "Resuming staging session ${loaded.sessionKey} (part=${loaded.segmentIndex}, d=${loaded.danmakuCount}, sc=${loaded.scCount}, gift=${loaded.giftCount})"
                )
                return@synchronized XmlSessionWriter(outputDir, loaded, matchedEventsFile, matchedMetaFile, logger, flushIntervalMs, onDiskFlushed, fault)
            }

            val newSessionKey = if (exactMetaFile.exists()) "${sessionKey}_${System.nanoTime()}" else sessionKey
            val meta = SessionMetadata(
                sessionKey = newSessionKey,
                userName = userName.ifBlank { uid.toString() },
                uid = uid,
                roomId = roomId,
                roomTitle = roomTitle,
                area = area,
                parentArea = parentArea,
                liveStartTimeMs = liveStartMs,
                broadcastStartProvisional = liveStartProvisional,
                recordStartTimeMs = now,
                lastEventTimeMs = now,
                broadcastStartTimeMs = liveStartMs,
            )
            XmlSessionWriter(
                outputDir, meta, File(staging, "$newSessionKey.events.jsonl"), File(staging, "$newSessionKey.meta.json"),
                logger, flushIntervalMs, onDiskFlushed, fault,
            )
        }

        private fun uniqueXmlFile(outputDir: File, filename: String): File {
            val base = File(outputDir, filename)
            if (!base.exists()) return base
            val stem = filename.removeSuffix(".xml")
            var idx = 2
            while (true) {
                val alt = File(outputDir, "${stem}_$idx.xml")
                if (!alt.exists()) return alt
                idx += 1
            }
        }

        private fun renderXmlHeader(meta: SessionMetadata, liveEndMs: Long): String {
            return buildString {
                append("<i>\n")
                append("  <chatserver>chat.bilibili.com</chatserver>\n")
                append("  <chatid>0</chatid>\n")
                append("  <mission>0</mission>\n")
                append("  <maxlimit>0</maxlimit>\n")
                append("  <state>0</state>\n")
                append("  <real_name>0</real_name>\n")
                append("  <source>e-r</source>\n")
                append("  <metadata>\n")
                append("    <user_name>${DanmakuParser.xmlEscapeText(meta.userName)}</user_name>\n")
                append("    <room_id>${meta.roomId}</room_id>\n")
                append("    <room_title>${DanmakuParser.xmlEscapeText(meta.roomTitle)}</room_title>\n")
                append("    <area>${DanmakuParser.xmlEscapeText(meta.area)}</area>\n")
                append("    <parent_area>${DanmakuParser.xmlEscapeText(meta.parentArea)}</parent_area>\n")
                append("    <live_start_time>${DanmakuParser.formatUtcIso(meta.liveStartTimeMs)}</live_start_time>\n")
                append("    <record_start_time>${DanmakuParser.formatUtcIso(meta.recordStartTimeMs)}</record_start_time>\n")
                append("    <live_end_time>${DanmakuParser.formatUtcIso(liveEndMs)}</live_end_time>\n")
                append("    <recorder>$RECORDER_TAG</recorder>\n")
                append("  </metadata>\n")
            }
        }

        fun parseJsonlEvent(line: String): ParsedEvent? {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            return runCatching {
                val obj = JSONObject(trimmed)
                when (obj.optString("t", "")) {
                    "d" -> ParsedEvent.Danmaku(
                        tsMs = obj.getLong("ts_ms"),
                        color = obj.optInt("color", 16777215),
                        uid = obj.optString("uid", "0"),
                        user = obj.optString("user", ""),
                        body = obj.optString("body", ""),
                        dedupKey = obj.optString("dedup", ""),
                    )
                    "sc" -> ParsedEvent.SuperChat(
                        scId = obj.optString("id", ""),
                        tsMs = obj.getLong("ts_ms"),
                        uid = obj.optString("uid", "0"),
                        user = obj.optString("user", ""),
                        price = obj.optString("price", "0"),
                        message = obj.optString("msg", ""),
                    )
                    "gift" -> ParsedEvent.Gift(
                        dedupKey = obj.optString("dedup", ""),
                        tsMs = obj.getLong("ts_ms"),
                        uid = obj.optString("uid", "0"),
                        user = obj.optString("user", ""),
                        giftName = obj.optString("giftname", ""),
                        giftCount = obj.optInt("giftcount", 1),
                        coinType = obj.optString("cointype", ""),
                        price = obj.optInt("price", 0),
                    )
                    else -> null
                }
            }.getOrNull()
        }

        fun isCompleteXmlFile(file: File): Boolean {
            if (!file.isFile || file.length() <= 16L) return false
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val len = raf.length()
                    val readLen = minOf(64L, len).toInt()
                    raf.seek(len - readLen)
                    val buf = ByteArray(readLen)
                    raf.readFully(buf)
                    String(buf, StandardCharsets.UTF_8).contains("</i>")
                }
            }.getOrDefault(false)
        }

        private fun defaultXmlFilename(meta: SessionMetadata): String {
            return if (meta.segmentIndex > 0) {
                DanmakuParser.buildXmlPartFilename(
                    meta.userName,
                    meta.uid,
                    meta.broadcastStartTimeMs,
                    meta.roomTitle,
                    meta.segmentIndex,
                )
            } else {
                DanmakuParser.buildXmlFilename(
                    meta.userName,
                    meta.uid,
                    meta.liveStartTimeMs,
                    meta.roomTitle,
                )
            }
        }

        private fun publishSessionXml(
            outputDir: File,
            meta: SessionMetadata,
            metaFile: File,
            eventsJsonlFile: File,
            liveEndMs: Long,
            logger: RecorderLogger? = null,
        ): File {
            outputDir.mkdirs()
            if (meta.targetFileName.isNotBlank()) {
                val existing = File(outputDir, meta.targetFileName)
                if (isCompleteXmlFile(existing)) {
                    PocketSession.publish(existing, meta)
                    meta.published = true
                    runCatching { writeMetadata(metaFile, meta) }
                    for (f in listOf(eventsJsonlFile, metaFile)) {
                        if (f.exists() && !f.delete()) {
                            logger?.warn("XmlWriter", "Failed to delete staging file: ${f.name}")
                        }
                    }
                    return existing
                }
            }

            val filename = defaultXmlFilename(meta)
            val preselected = if (meta.targetFileName.isNotBlank()) {
                val candidate = File(outputDir, meta.targetFileName)
                if (!candidate.exists()) candidate else uniqueXmlFile(outputDir, filename)
            } else {
                uniqueXmlFile(outputDir, filename)
            }

            meta.lastEventTimeMs = liveEndMs
            meta.targetFileName = preselected.name
            writeMetadata(metaFile, meta)

            val finalFile = assembleXmlFile(outputDir, meta, eventsJsonlFile, liveEndMs, preselected)
            meta.published = true
            runCatching { writeMetadata(metaFile, meta) }
            for (f in listOf(eventsJsonlFile, metaFile)) {
                if (f.exists() && !f.delete()) {
                    logger?.warn("XmlWriter", "Failed to delete staging file: ${f.name}")
                }
            }
            return finalFile
        }

        fun assembleXmlFile(
            outputDir: File,
            meta: SessionMetadata,
            eventsJsonlFile: File,
            liveEndMs: Long,
            preselectedTarget: File? = null,
        ): File {
            outputDir.mkdirs()
            val filename = defaultXmlFilename(meta)
            val finalFile = preselectedTarget ?: uniqueXmlFile(outputDir, filename)
            val assemblingFile = File(outputDir, "${finalFile.name}.assembling")
            val header = renderXmlHeader(meta, liveEndMs)
            val liveStartMs = meta.liveStartTimeMs

            try {
                FileOutputStream(assemblingFile, false).use { fos ->
                    BufferedOutputStream(fos, 32768).use { bos ->
                        bos.write(header.toByteArray(StandardCharsets.UTF_8))
                        if (eventsJsonlFile.isFile) {
                            eventsJsonlFile.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                                reader.forEachLine { line ->
                                    val ev = parseJsonlEvent(line) ?: return@forEachLine
                                    val xmlLine = when (ev) {
                                        is ParsedEvent.Danmaku -> ev.toXmlLine(liveStartMs)
                                        is ParsedEvent.SuperChat -> ev.toXmlLine(liveStartMs)
                                        is ParsedEvent.Gift -> ev.toXmlLine(liveStartMs)
                                        else -> ""
                                    }
                                    if (xmlLine.isNotEmpty()) {
                                        bos.write(xmlLine.toByteArray(StandardCharsets.UTF_8))
                                    }
                                }
                            }
                        }
                        bos.write("</i>\n".toByteArray(StandardCharsets.UTF_8))
                        bos.flush()
                        fos.fd.sync()
                    }
                }

                moveAtomic(assemblingFile, finalFile)
                PocketSession.publish(finalFile, meta)
            } finally {
                Files.deleteIfExists(assemblingFile.toPath())
            }
            return finalFile
        }

        fun recoverOrphanedSessions(
            outputDir: File,
            activeSessionKeys: Set<String> = emptySet(),
            activeRoomIds: Set<Int> = emptySet(),
            activeRoomLiveStartMs: Map<Int, Long?> = emptyMap(),
            statusQuerySucceeded: Boolean = true,
            logger: RecorderLogger? = null,
            confirmedRoomIds: Set<Int>? = null,
        ): List<File> = synchronized(transactionLock) {
            val staging = File(outputDir, STAGING_DIR_NAME)
            if (!staging.isDirectory) return@synchronized emptyList()
            val recovered = if (confirmedRoomIds == null) replayCuts(outputDir, staging, logger) else mutableListOf()
            val pendingCuts = staging.listFiles { _, name -> name.endsWith(".cut.json") }
                .orEmpty().map { it.name.removeSuffix(".cut.json") }
            // Only the startup pass can clean global scratch files or replay cut journals.
            if (confirmedRoomIds == null) {
                staging.listFiles { _, name ->
                    name.endsWith(".cut-work") || name.endsWith(".xml-write") || name.endsWith(".tmp")
                }.orEmpty().filter { file ->
                    pendingCuts.none { file.name.startsWith("${it}_cut_") }
                }.forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
            }

            val metaFiles = staging.listFiles { _, name -> name.endsWith(".meta.json") }?.sortedBy { it.name }.orEmpty()
            for (metaFile in metaFiles) {
                runCatching {
                    val raw = JSONObject(metaFile.readText(StandardCharsets.UTF_8))
                    val fallbackKey = metaFile.name.removeSuffix(".meta.json")
                    if (pendingCuts.any { fallbackKey == it || fallbackKey.startsWith("${it}_cut_") }) {
                        return@runCatching
                    }
                    val meta = SessionMetadata.fromJson(raw, fallbackKey)
                    if (confirmedRoomIds != null && meta.roomId !in confirmedRoomIds) return@runCatching
                    if (meta.sessionKey in activeSessionKeys) return@runCatching
                    val eventsFile = File(staging, "${meta.sessionKey}.events.jsonl")

                    if (meta.published) {
                        if (eventsFile.exists()) eventsFile.delete()
                        metaFile.delete()
                        return@runCatching
                    }
                    if (!meta.frozen) {
                        if (!statusQuerySucceeded) {
                            return@runCatching
                        }
                        if (meta.roomId in activeRoomIds) {
                            val activeStart = activeRoomLiveStartMs[meta.roomId]
                            val sameSession = activeStart == null ||
                                abs(meta.broadcastStartTimeMs - activeStart) <= 120_000L ||
                                (meta.broadcastStartProvisional && abs(meta.broadcastStartTimeMs - activeStart) <= 6L * 3600_000L)
                            if (sameSession) {
                                return@runCatching
                            }
                        }
                    }

                    var endMs = maxOf(meta.lastEventTimeMs, meta.marks.lastOrNull() ?: 0L)
                    if (!meta.frozen && eventsFile.isFile && eventsFile.lastModified() > endMs) {
                        endMs = eventsFile.lastModified()
                    }
                    val finalFile = publishSessionXml(outputDir, meta, metaFile, eventsFile, endMs, logger)
                    recovered.add(finalFile)
                    logger?.info("Recovery", "Recovered orphaned XML session ${meta.sessionKey} -> ${finalFile.name}")
                }.onFailure { err ->
                    logger?.error("Recovery", "Failed to recover ${metaFile.name}", err)
                }
            }
            recovered
        }
    }
}
