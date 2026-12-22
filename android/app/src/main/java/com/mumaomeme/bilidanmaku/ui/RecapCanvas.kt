package com.mumaomeme.bilidanmaku.ui

import android.graphics.*
import com.mumaomeme.bilidanmaku.core.*
import java.util.Locale
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/** Two identical layout passes, the first measures text and reserves the exact canvas height. */
internal class RecapCanvas(private val doc: DanmakuDocument, private val report: HighlightReport, marks: List<ClipPoint>, private val chapters: List<ClipPoint> = emptyList()) {
    private val data = RecapData.build(doc, report, marks)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var canvas: Canvas? = null
    private val ink = Color.parseColor("#1D2129")
    private val gray = Color.parseColor("#6B7280")
    private val pink = Color.parseColor("#F75485")
    private val blue = Color.parseColor("#0EA5E9")
    private val gold = Color.parseColor("#D97706")
    private val violet = 0xff8066bd.toInt()
    private val paper = Color.parseColor("#F6F7FA")
    private val white = Color.WHITE
    private val soft = Color.parseColor("#FFF0F5")

    fun render(): Bitmap {
        val h = layout()
        require(h <= 32000 && h * 4320L < Runtime.getRuntime().maxMemory() / 2) { "战报过长，请分段生成" }
        val bitmap = Bitmap.createBitmap(RecapData.WIDTH, h, Bitmap.Config.ARGB_8888)
        canvas = Canvas(bitmap)
        canvas?.drawColor(paper)
        layout()
        return bitmap
    }

    private fun face(size: Int, bold: Boolean = false, mono: Boolean = false) {
        p.typeface = Typeface.create(if (mono) Typeface.MONOSPACE else Typeface.DEFAULT,
            if (bold) Typeface.BOLD else Typeface.NORMAL)
        p.textSize = size.toFloat()
    }

    private fun text(x: Int, y: Int, value: Any, size: Int, color: Int = ink,
                     bold: Boolean = false, center: Boolean = false, limit: Int = 0, mono: Boolean = false) {
        val s = value.toString()
        face(size, bold, mono)
        p.color = color
        p.textAlign = if (center) Paint.Align.CENTER else Paint.Align.LEFT
        if (limit > 0 && p.measureText(s) > limit) p.textSize *= limit / p.measureText(s)
        canvas?.drawText(s, x.toFloat(), y - (p.ascent() + p.descent()) / 2, p)
    }

    private fun wrap(value: String, width: Int, size: Int, bold: Boolean = false): List<String> {
        face(size, bold)
        return value.lines().flatMap { line ->
            val lines = mutableListOf<String>()
            var i = 0
            while (i < line.length) {
                var n = p.breakText(line, i, line.length, true, width.toFloat(), null)
                if (n == 0) n = Character.charCount(line.codePointAt(i))
                lines += line.substring(i, i + n)
                i += n
            }
            lines.ifEmpty { listOf("") }
        }
    }

    private fun rect(x: Int, y: Int, w: Int, h: Int, color: Int, r: Int = 30) {
        p.color = color
        canvas?.drawRoundRect(x.toFloat(), y.toFloat(), (x+w).toFloat(), (y+h).toFloat(), r.toFloat(), r.toFloat(), p)
    }

    private fun card(y: Int, h: Int, title: String = "", color: Int = pink) {
        rect(44, y+5, RecapData.CARD_WIDTH, h, 0xffeceff5.toInt(), 38)
        rect(44, y, RecapData.CARD_WIDTH, h, 0xffeaeef5.toInt(), 38)
        rect(45, y+1, RecapData.CARD_WIDTH-2, h-2, white, 37)
        if (title.isNotEmpty()) {
            rect(86,y+44,9,37,color,5)
            text(116,y+62,title,39,ink,true)
        }
    }

    private fun layout(): Int {
        val meta = doc.metadata
        val names = wrap(meta.userName.ifBlank { "直播回顾" }, 560, 76, true)
        val title = meta.roomTitle.ifBlank { "本场直播弹幕战报" }
        var size = 36
        while (wrap(title, 560, size).size > 2 && size > 24) size -= 2
        val titles = wrap(title, 560, size)
        var y = 178 + names.size * 92 + titles.size * 50
        p.shader = LinearGradient(0f,0f,1080f,0f,0xfffb7299.toInt(),0xffff8fb1.toInt(),Shader.TileMode.CLAMP)
        rect(0,0,1080,y+55,white,0)
        p.shader = null
        p.color = 0x38ffffff
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        for (r in listOf(137,196,255)) canvas?.drawCircle(917f,150f,r.toFloat(),p)
        p.style = Paint.Style.FILL
        listOf(32,72,115,58,91,44,22).forEachIndexed { i, h -> rect(838+i*24,150-h/2,13,h,0x77ffffff,7) }
        val date = (meta.recordStartMs ?: meta.liveStartMs)?.let {
            DateTimeFormatter.ofPattern("yyyy.MM.dd",Locale.US).withZone(ZoneId.of("Asia/Shanghai")).format(Instant.ofEpochMilli(it))
        } ?: "直播回顾"
        rect(72,52,444,64,0x33ffffff,32)
        rect(100,76,16,16,white)
        text(138,84,"$date    /    ${ClipPoint.clock(data.duration)}",29,white,true,limit=354)
        names.forEachIndexed { i, s -> text(72,192+i*92,s,76,white,true) }
        titles.forEachIndexed { i, s -> text(76,164+names.size*92+i*50,s,size,white) }
        card(y,342)
        val amount = java.math.BigDecimal.valueOf(doc.superChats.sumOf { it.priceValue }).stripTrailingZeros().toPlainString()
        listOf(Triple("总弹幕",report.totalDanmaku,"条"),Triple("弹幕峰值",data.rate,"条 / 分"),
            Triple("醒目留言",report.totalSuperChat,"条    ¥ $amount"),Triple("图片表情",report.totalImageEmotes,"次    礼物 ${report.totalGifts}"))
            .forEachIndexed { i, (label,n,unit) ->
                val x = 100+484*(i%2)
                val top = y+49+152*(i/2)
                rect(x,top-10,8,20,listOf(pink,0xffff806f.toInt(),gold,blue)[i],4)
                text(x+21,top,label,28,gray)
                val value = String.format(Locale.US,"%,d",n)
                text(x,top+66,value,64,if (i==2) gold else ink,true,limit=230)
                val dx = p.measureText(value).toInt()+18
                text(x+dx,top+75,unit,26,gray,limit=414-dx)
            }
        rect(95,y+170,890,2,paper)
        rect(540,y+38,2,266,paper)
        y += 342 + RecapData.GAP
        card(y,440,"弹幕热度")
        val legend = if (chapters.isEmpty()) {
            listOf(Triple(538,"高能峰",pink),Triple(698,"SC",gold),Triple(806,"手动打点",blue))
        } else {
            listOf(Triple(466,"高能峰",pink),Triple(602,"SC",gold),Triple(698,"手动打点",blue),Triple(865,"章节",violet))
        }
        for ((x, label, color) in legend) {
            rect(x-8,y+55,16,16,color)
            text(x+20,y+63,label,25,gray)
        }
        repeat(4) { rect(88,y+174+it*58,904,2,paper) }
        val max = data.bins.max().coerceAtLeast(1)
        p.shader = LinearGradient(0f,y+182f,0f,y+348f,pink,0xffffc4d6.toInt(),Shader.TileMode.CLAMP)
        data.bins.forEachIndexed { i,n ->
            val h = maxOf(6,166*n/max)
            rect(89+(i*9.82).roundToInt(),y+348-h,8,h,white,4)
        }
        p.shader = null
        fun pos(sec: Double) = (90+900*sec/data.duration).roundToInt().coerceIn(90,990)
        for (chapter in chapters) {
            val x = pos(chapter.time)
            for (dy in 210..340 step 14) rect(x-1,y+dy,3,8,0xffb6a5e0.toInt(),1)
            canvas?.save()
            canvas?.rotate(45f,x.toFloat(),y+199f)
            rect(x-6,y+193,12,12,violet,1)
            canvas?.restore()
        }
        doc.superChats.forEach { rect(pos(it.timeSec-report.recordOffsetSec)-9,y+326,18,18,gold) }
        var previous = -100
        var level = 0
        data.marks.sortedBy { it.time }.forEach {
            val x = pos(it.time)
            level = if (x-previous < 20) (level+1)%4 else 0
            previous = x
            rect(x-1,y+226+level*24,3,122-level*24,blue)
            rect(x-9,y+217+level*24,18,18,blue)
        }
        if (data.highlights.isNotEmpty()) {
            val x = pos(data.peak)
            val cx = x.coerceIn(234,846)
            rect(cx-145,y+106,290,56,pink)
            text(cx,y+134,"TOP 1   ${ClipPoint.clock(data.peak)}",26,white,true,true)
            rect(x-1,y+165,3,17,pink)
            rect(x-7,y+175,14,14,pink)
        }
        repeat(5) { text(listOf(146,315,540,765,934)[it],y+388,ClipPoint.clock(data.duration*it/4),24,gray,center=true,mono=true) }
        y += 440 + RecapData.GAP
        if (data.words.isNotEmpty()) {
            var x = 0
            var dy = 0
            val chips = data.words.mapIndexed { i, word ->
                face(30,i<3)
                val w = minOf(912,p.measureText(word).toInt()+54)
                if (x+w > 912) { dy += 82; x = 0 }
                Triple(x,dy,w).also { x += w+16 }
            }
            card(y,dy+214,"本场热词")
            chips.forEachIndexed { i,(dx,top,w) ->
                rect(86+dx,y+112+top,w,64,if (i<3) soft else paper,32)
                text(86+dx+w/2,y+144+top,data.words[i],30,if (i<3) 0xffdc4676.toInt() else 0xff4b5563.toInt(),i<3,true,w-36)
            }
            y += dy+214+RecapData.GAP
        }
        if (chapters.isNotEmpty()) {
            val lines = chapters.map { wrap(it.title,680,32,true) }
            val h = 130 + lines.sumOf { 30+it.size*44 }
            card(y,h,"直播章节",violet)
            var top = y+132
            chapters.forEachIndexed { i, c ->
                text(92,top,ClipPoint.clock(c.time),30,violet,true,limit=178,mono=true)
                for (line in lines[i]) { text(296,top,line,32,ink,true); top += 44 }
                top += 30
            }
            y += h+RecapData.GAP
        }
        for ((manual, rows) in listOf(false to data.highlights,true to data.marks)) {
            if (rows.isEmpty()) continue
            val accent = if (manual) blue else pink
            val lines = rows.map { wrap(it.title,640,32,true) }
            val h = 116 + lines.sumOf { 80+44*it.size }
            card(y,h,if (manual) "手动打点" else "高能时刻",accent)
            text(894,y+62,"${rows.size.toString().padStart(2,'0')}   /   " + if (manual) "MARKS" else "TOP",25,gray,true,true,200)
            var top = y+100
            rows.forEachIndexed { i, row ->
                if (i > 0) rect(90,top,900,2,paper)
                rect(86,top+23,54,54,if (i<3 || manual) accent else soft,18)
                text(113,top+50,(i+1).toString().padStart(2,'0'),24,if (i<3 || manual) white else pink,true,true,50)
                rect(155,top+23,170,54,if (manual) 0xffeaf8ff.toInt() else soft)
                text(240,top+50,ClipPoint.clock(row.time),30,if (manual) 0xff047ebd.toInt() else 0xffd94978.toInt(),true,true,162,true)
                lines[i].forEachIndexed { j,s -> text(352,top+46+j*44,s,32,ink,true) }
                top += 80+44*lines[i].size
                val sub = if (manual) {
                    val count = doc.danmakus.count { it.timeSec-report.recordOffsetSec in row.start..row.end }
                    "$count 条弹幕   ·   ${(row.end-row.start).toInt()} 秒片段"
                } else "${row.count} 条弹幕   ·   峰值 ${row.rate} 条/分"
                text(352,top-34,sub,25,gray)
            }
            y += h+RecapData.GAP
        }
        val messages = report.topSuperChats.take(5).map {
            Triple(it.priceRaw,wrap(it.user.ifBlank { "观众" },620,32,true),wrap(it.message,852,32))
        }
        if (messages.isNotEmpty()) {
            val h = 120+messages.sumOf { 94+45*it.second.size+48*it.third.size }
            card(y,h,"醒目留言精选",gold)
            var top = y+104
            for ((price,users,body) in messages) {
                val rh = 78+45*users.size+48*body.size
                rect(86,top,908,rh,0xfffffbeb.toInt(),24)
                rect(114,top+23,166,56,0xfffdecc3.toInt())
                text(197,top+51,"¥ $price",30,gold,true,true,150)
                users.forEachIndexed { i,s -> text(308,top+51+i*45,s,32,ink,true) }
                body.forEachIndexed { i,s -> text(115,top+64+users.size*45+i*48,s,32) }
                top += rh+16
            }
            y += h+RecapData.GAP
        }
        p.shader = LinearGradient(210f,0f,870f,0f,intArrayOf(paper,0xffc4ccdc.toInt(),paper),null,Shader.TileMode.CLAMP)
        rect(210,y+7,660,2,white,1)
        p.shader = null
        text(540,y+50,"口袋切片机 v3.0.0 · 弹幕高能战报",26,gray,center=true)
        return y+108
    }
}
