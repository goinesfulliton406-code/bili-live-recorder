package com.mumaomeme.bilidanmaku.core

import java.io.File
import org.json.JSONObject
import org.json.JSONArray

internal fun JSONObject.rows(key: String): List<JSONObject> {
    val a = optJSONArray(key) ?: return emptyList()
    return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}

data class Chapter(val ms: Long, val title: String, val area: String, val parent: String) {
    fun json() = JSONObject().put("ms",ms).put("title",title).put("area",area).put("parent_area",parent)
    fun export(origin: Long) = json().apply { remove("ms"); put("time_sec",maxOf(0.0,(ms-origin)/1000.0)) }
}

data class VideoSpan(val name: String, val start: Long, val end: Long) {
    fun json() = JSONObject().put("file",name).put("start",start).put("end",end)
}

object Timeline {
    data class Route(val file: File?, val origin: Double, val warning: String = "")
    fun read(xml: File): JSONObject = PocketSession.sidecar(xml).takeIf { it.isFile }?.let {
        JSONObject(it.readText()).also { data -> require(data.getInt("schema_version") in 1..2) }
    } ?: JSONObject()

    fun chapters(obj: JSONObject) = obj.rows("chapters").mapNotNull {
        val time = it.optDouble("time_sec").takeIf(Double::isFinite) ?: return@mapNotNull null
        ClipPoint(time,time,time+30,listOf(it.optString("title"),it.optString("area"))
            .filter(String::isNotBlank).joinToString(" · "))
    }

    fun resolve(xml: File, name: String): File? {
        if (name.isBlank() || name.any { it in "/\\:" } || name.substringAfterLast('.').lowercase() !in setOf("mp4","flv")) return null
        for (dir in listOf(xml.parentFile,File(xml.parentFile?.parentFile,"video"))) {
            val file = File(dir,name)
            for (f in listOf(File(dir,file.nameWithoutExtension+".mp4"),file))
                if (runCatching { f.isFile && f.canonicalFile.parentFile == dir?.canonicalFile }.getOrDefault(false)) return f
        }
        return null
    }

    fun files(xml: File, data: JSONObject = read(xml)): List<File> {
        val parts = data.rows("segments")
        if ((data.optJSONArray("segments")?.length() ?: 0) > 0) return parts.mapNotNull { resolve(xml,it.optString("video_file")) }.distinct()
        return listOfNotNull(resolve(xml,data.optString("video_file")) ?: PocketSession.video(xml))
    }

    fun route(xml: File, data: JSONObject, start: Double, end: Double, offset: Double): Route {
        val left = start + offset
        val right = end + offset
        fun blocked(msg: String) = Route(null,offset,msg)
        if (!left.isFinite() || !right.isFinite() || left >= right) return blocked("时间区间无效")
        for (key in listOf("gaps", "segments")) {
            if (!data.isNull(key) && data.optJSONArray(key)?.length() != data.rows(key).size)
                return blocked("场次时间轴损坏，无法确定视频区间")
        }
        for (g in data.rows("gaps")) {
            val from = g.optDouble("video_start_sec", g.optDouble("start_sec") - offset)
            val to = g.optDouble("video_end_sec", g.optDouble("end_sec") - offset)
            if (!from.isFinite() || !to.isFinite() || from > to) return blocked("缺口信息无效")
            if (start < to && end > from)
                return blocked("跨缺口 · 断流期间缺画面，请调整区间")
        }
        val parts = data.rows("segments")
        if (parts.isEmpty()) return Route(files(xml,data).firstOrNull(),offset)
        val part = parts.firstOrNull {
            val from = it.optDouble("xml_start_sec")
            val to = it.optDouble("xml_end_sec")
            from.isFinite() && to.isFinite() && left >= from - .0001 && right <= to + .0001
        } ?: return blocked("跨分段或缺画面，请缩短区间")
        val base = part.optDouble("record_offset_sec", part.optDouble("xml_start_sec"))
        val duration = part.optDouble("video_duration_sec", Double.POSITIVE_INFINITY)
        if (!base.isFinite() || duration.isNaN() || left < base - .0001 || right > base + duration + .001)
            return blocked("缺画面 · 超出分段")
        val name = part.optString("video_file")
        val file = resolve(xml,name) ?: return blocked("缺画面 · 找不到 $name")
        return Route(file,base)
    }

    fun install(data: JSONObject, xml: File, spans: List<VideoSpan>, origin: Long, record: Long, end: Long) {
        val parts = JSONArray()
        val gaps = JSONArray()
        var last = record
        fun seconds(ms: Long) = (ms-origin)/1000.0
        for (span in spans.sortedBy { it.start }) {
            val start = maxOf(record,span.start)
            val finish = minOf(end,span.end)
            if (finish <= start) continue
            if (start-last > 250) gaps.put(JSONObject().put("start_sec",seconds(last)).put("end_sec",seconds(start))
                .put("video_start_sec",(last-record)/1000.0).put("video_end_sec",(start-record)/1000.0)
                .put("reason",if (parts.length()==0) "等待视频" else "断流重连"))
            val name = resolve(xml,span.name)?.name ?: span.name
            parts.put(JSONObject().put("index",parts.length()+1).put("video_file",name)
                .put("xml_start_sec",seconds(start)).put("xml_end_sec",seconds(finish))
                .put("video_duration_sec",(span.end-span.start)/1000.0).put("record_offset_sec",seconds(span.start)))
            last = maxOf(last,finish)
        }
        if (parts.length()>0 && end-last>1000) gaps.put(JSONObject()
            .put("start_sec",seconds(last)).put("end_sec",seconds(end))
            .put("video_start_sec",(last-record)/1000.0).put("video_end_sec",(end-record)/1000.0)
            .put("reason","视频提前结束"))
        if (parts.length()>0) data.put("segments",parts).put("gaps",gaps).put("video_file",parts.getJSONObject(0).getString("video_file"))
    }
}

object ChatSearch {
    data class Line(val sec: Double, val user: String, val body: String, val sc: Boolean)
    data class Hit(val file: File, val line: Line, val before: List<Line>, val after: List<Line>)
    fun scan(files: List<File>, keyword: String, field: String = "all", limit: Int = 200,
             active: () -> Boolean = { true }): List<Hit> {
        val hits = mutableListOf<Hit>()
        for (file in files) {
            if (!active()) break
            val doc = runCatching { DanmakuXmlReader.parse(file) }.getOrNull() ?: continue
            val offset = runCatching { Timeline.read(file).optDouble("record_offset_sec",doc.metadata.autoRecordOffsetSec) }
                .getOrDefault(doc.metadata.autoRecordOffsetSec)
            val lines = (doc.danmakus.map { Line(it.timeSec-offset,it.user,it.body,false) } +
                doc.superChats.map { Line(it.timeSec-offset,it.user,it.message,true) }).sortedBy { it.sec }
            for ((i,line) in lines.withIndex()) {
                if (field == "sc" && !line.sc) continue
                if ((field != "user" && line.body.contains(keyword,true)) ||
                    (field != "text" && line.user.contains(keyword,true))) {
                    hits += Hit(file,line,lines.subList(maxOf(0,i-2),i).toList(),lines.subList(i+1,minOf(lines.size,i+3)).toList())
                    if (hits.size >= limit) return hits
                }
            }
        }
        return hits
    }
}
