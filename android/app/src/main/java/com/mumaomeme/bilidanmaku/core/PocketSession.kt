package com.mumaomeme.bilidanmaku.core

import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** All exported seconds are relative to video zero. XML timestamps include recordOffsetSec. */
data class ClipPoint(val time: Double, val start: Double, val end: Double, val title: String,
                     val count: Int = 0, val rate: Int = 0) {
    val comment get() = "${clock(time)} $title"
    fun json() = JSONObject().put("time_sec", time).put("start_sec", start).put("end_sec", end)
        .put("title", title).put("danmaku_count", count).put("peak_per_min", rate)

    companion object {
        fun clock(sec: Double): String {
            val n = sec.toLong().coerceAtLeast(0)
            return String.format(Locale.US, "%02d:%02d:%02d", n / 3600, n / 60 % 60, n % 60)
        }

        fun mark(sec: Double, title: String) = ClipPoint(sec, maxOf(0.0, sec - 45), sec + 15, title)
        fun peak(m: HighlightMoment, offset: Double) = ClipPoint(
            maxOf(0.0, m.peakXmlSec - offset), m.displayStartSec, m.displayEndSec,
            m.hotwords.joinToString(" / ").ifBlank { "高能时刻 ${m.rank}" }, m.danmakuCount, m.peakRatePerMin.toInt())
    }
}

object PocketSession {
    fun sidecar(xml: File) = File(xml.parentFile, "${xml.nameWithoutExtension}.session.json")

    fun video(xml: File): File? {
        val stem = xml.nameWithoutExtension
        val match = Regex("""_(\d+_\d{8}-\d{6})_""").find(stem)?.value
        val part = Regex("""_p\d+$""").find(stem)?.value ?: "_p01"
        val directory = xml.absoluteFile.parentFile
        val files = listOf(directory, File(directory?.parentFile, "video"))
            .flatMap { it?.listFiles().orEmpty().toList() }
            .filter { it.isFile && it.extension.lowercase() in listOf("mp4", "flv") }
            .sortedBy { !it.extension.equals("mp4", true) }
        return files.firstOrNull { it.nameWithoutExtension == stem }
            ?: files.firstOrNull { it.nameWithoutExtension == stem + part }
            ?: files.firstOrNull { match != null && it.name.contains(match) && it.nameWithoutExtension.endsWith(part) }
    }

    fun bookmarks(obj: JSONObject): List<ClipPoint> {
        require(obj.getInt("schema_version") in 1..2)
        val rows = obj.optJSONArray("bookmarks") ?: return emptyList()
        return List(rows.length()) { i ->
            val b = rows.getJSONObject(i)
            val time = b.getDouble("time_sec")
            require(time.isFinite()) { "打点时间无效" }
            val mark = ClipPoint.mark(time, b.optString("title", "手动打点 ${i+1}"))
            val start = b.optDouble("start_sec", mark.start)
            val end = b.optDouble("end_sec", mark.end)
            if (start.isFinite() && end.isFinite() && start >= 0 && end > start) mark.copy(start = start, end = end)
            else mark
        }
    }

    fun delete(xml: File): Boolean {
        if (!xml.delete()) return false
        sidecar(xml).delete()
        return true
    }

    @Synchronized
    fun updateMark(xml: File, point: ClipPoint) {
        val file = sidecar(xml)
        val data = JSONObject(file.readText())
        val marks = bookmarks(data).map { if (it.time == point.time) point else it }
        data.put("bookmarks", JSONArray(marks.map { it.json() }))
        ConfigStore.atomicWriteText(file, data.toString(2))
    }

    @Synchronized
    fun publish(xml: File, meta: SessionMetadata) {
        val doc = DanmakuXmlReader.parse(xml)
        val report = DanmakuHighlightAnalyzer.analyze(doc)
        val marks = meta.marks.mapIndexed { i, ms ->
            ClipPoint.mark(maxOf(0.0, (ms - meta.recordStartTimeMs) / 1000.0), "手动打点 ${i+1}")
        }
        write(xml, doc, report, marks, meta.uid, meta.segmentIndex, meta = meta)
    }

    @Synchronized
    fun refresh(xml: File, doc: DanmakuDocument, report: HighlightReport, preset: String? = null): List<ClipPoint> {
        val old = sidecar(xml).takeIf { it.exists() }?.let { JSONObject(it.readText()) }
        val marks = old?.let(::bookmarks).orEmpty()
        val uid = Regex("""_(\d+)_\d{8}-""").find(xml.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        write(xml, doc, report, marks, old?.optLong("uid") ?: uid, old?.optInt("segment_index") ?: 0, old, preset)
        return marks
    }

    // XML and video finalize concurrently. Recheck after both writers close and at handoff.
    @Synchronized
    fun attach(xml: File, spans: List<VideoSpan>) {
        if (spans.isEmpty() || !xml.isFile || !sidecar(xml).isFile) return
        val obj = Timeline.read(xml)
        val doc = DanmakuXmlReader.parse(xml)
        val origin = doc.metadata.liveStartMs ?: return
        Timeline.install(obj,xml,spans,origin,doc.metadata.recordStartMs ?: origin,
            doc.metadata.liveEndMs ?: origin+(doc.durationSec*1000).toLong())
        ConfigStore.atomicWriteText(sidecar(xml),obj.toString(2))
        refreshVideo(xml)
    }

    @Synchronized
    fun refreshVideo(xml: File) {
        val file = sidecar(xml)
        if (!file.isFile || !xml.isFile) return
        val data = JSONObject(file.readText())
        val parts = data.rows("segments")
        for (part in parts) Timeline.resolve(xml,part.optString("video_file"))?.let { part.put("video_file",it.name) }
        val current = parts.firstOrNull()?.optString("video_file") ?: Timeline.files(xml,data).firstOrNull()?.name.orEmpty()
        if (parts.isNotEmpty() || data.optString("video_file") != current) {
            ConfigStore.atomicWriteText(file, data.put("video_file", current).toString(2))
        }
    }

    @Synchronized
    fun exportJson(xml: File, directory: File): File {
        refreshVideo(xml)
        return sidecar(xml).copyTo(File(directory, "session.json"))
    }

    private fun write(xml: File, doc: DanmakuDocument, report: HighlightReport, marks: List<ClipPoint>,
                      uid: Long, segment: Int, old: JSONObject? = null, preset: String? = null, meta: SessionMetadata? = null, persist: Boolean = true): JSONObject {
        val m = doc.metadata
        val data = JSONObject()
            .put("schema_version", 2)
            .put("analysis_preset",preset ?: old?.optString("analysis_preset","standard") ?: "standard")
            .put("chapters",old?.optJSONArray("chapters") ?: JSONArray(meta?.chapters?.map { it.export(meta.recordStartTimeMs) }.orEmpty()))
            .put("segments",old?.optJSONArray("segments") ?: JSONArray())
            .put("gaps",old?.optJSONArray("gaps") ?: JSONArray())
            .put("room_id", m.roomId).put("uid", uid)
            .put("user_name", m.userName).put("room_title", m.roomTitle)
            .put("duration_sec", doc.durationSec).put("danmaku_count", doc.danmakus.size)
            .put("sc_count", doc.superChats.size)
            .put("live_start_time", m.liveStartTimeRaw).put("record_start_time", m.recordStartTimeRaw)
            .put("record_offset_sec", report.recordOffsetSec).put("segment_index", segment)
            .put("xml_file", xml.name).put("video_file", old?.optString("video_file")?.takeIf { it.isNotEmpty() } ?: video(xml)?.name.orEmpty())
            .put("bookmarks", JSONArray(marks.map { it.json() }))
            .put("highlights", JSONArray(report.moments.filter { it.displayEndSec > it.displayStartSec }.map { ClipPoint.peak(it, report.recordOffsetSec).json() }))
            .put("super_chats", JSONArray(doc.superChats.map {
                JSONObject().put("time_sec", it.timeSec - report.recordOffsetSec).put("user", it.user)
                    .put("uid", it.uid).put("price", it.priceValue).put("message", it.message)
            }))
        if (meta != null) Timeline.install(data,xml,meta.spans,meta.liveStartTimeMs,meta.recordStartTimeMs,
            meta.liveStartTimeMs + (doc.durationSec*1000).toLong())
        if (persist) ConfigStore.atomicWriteText(sidecar(xml), data.toString(2))
        return data
    }

    /** Older XML recordings need no side effects on the phone during a download. */
    fun forDownload(xml: File): JSONObject {
        val doc = DanmakuXmlReader.parse(xml)
        return write(xml, doc, DanmakuHighlightAnalyzer.analyze(doc), emptyList(), 0, 0, persist = false)
    }
}

object ClipXml {
    fun write(doc: DanmakuDocument, target: File, start: Double, end: Double) {
        require(start >= 0 && end > start)
        val m = doc.metadata
        fun text(s: String) = DanmakuParser.xmlEscapeText(s)
        fun attr(s: String) = DanmakuParser.xmlEscapeAttr(s)
        fun stamp(sec: Double) = String.format(Locale.US, "%.3f", sec - start)
        fun iso(sec: Double) = DanmakuParser.formatUtcIso((m.liveStartMs ?: 0L) + Math.round(sec * 1000))
        target.bufferedWriter().use { w ->
            w.appendLine("<i><chatserver>chat.bilibili.com</chatserver><chatid>0</chatid><mission>0</mission>")
            w.appendLine("<maxlimit>0</maxlimit><state>0</state><real_name>0</real_name><source>e-r</source>")
            w.appendLine("<metadata><user_name>${text(m.userName)}</user_name><room_id>${m.roomId}</room_id>")
            w.appendLine("<room_title>${text(m.roomTitle)}</room_title><area>${text(m.area)}</area><parent_area>${text(m.parentArea)}</parent_area>")
            w.appendLine("<live_start_time>${iso(start)}</live_start_time><record_start_time>${iso(start)}</record_start_time>")
            w.appendLine("<live_end_time>${iso(end)}</live_end_time><recorder>https://danmakus.com/</recorder></metadata>")
            val events = mutableListOf<Pair<Double, String>>()
            for (d in doc.danmakus) if (d.timeSec >= start && d.timeSec < end) {
                val p = "${stamp(d.timeSec)},${d.mode},${d.fontSize},${d.color},${d.tsMs},0,,-1"
                events += d.timeSec to """<d p="$p" uid="${attr(d.uid)}" user="${attr(d.user)}">${text(d.body)}</d>"""
            }
            for (s in doc.superChats) if (s.timeSec >= start && s.timeSec < end) {
                events += s.timeSec to """<sc ts="${stamp(s.timeSec)}" uid="${attr(s.uid)}" user="${attr(s.user)}" price="${attr(s.priceRaw)}">${text(s.message)}</sc>"""
            }
            events.sortedBy { it.first }.forEach { w.appendLine(it.second) }
            w.appendLine("</i>")
        }
    }
}
