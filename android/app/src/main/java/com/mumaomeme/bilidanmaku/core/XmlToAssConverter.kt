package com.mumaomeme.bilidanmaku.core

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class AssEmoteMode {
    PLACEHOLDER,
    HIDE_PURE_EMOTE,
    VECTOR_DRAWING,
}

data class AssConvertOptions(
    val playResX: Int = 1920,
    val playResY: Int = 1080,
    val fontName: String = "Microsoft YaHei",
    val fontSize: Int = 56,
    val lanes: Int = 8,
    val speedPxPerSec: Double = 340.0,
    val gapPx: Int = 65,
    val timeOffsetSec: Double = 0.0,
    val clipStartXmlSec: Double? = null,
    val clipEndXmlSec: Double? = null,
    val includeSuperChat: Boolean = true,
    val emoteMode: AssEmoteMode = AssEmoteMode.PLACEHOLDER,
)

data class AssConvertResult(
    val assContent: String,
    val eventCount: Int,
    val commentCount: Int,
    val scCount: Int,
    val renderedVectorEmoteCount: Int,
    val fallbackEmoteCount: Int,
)

object XmlToAssConverter {

    private sealed class TimelineEvent(val timeSec: Double, val isSc: Boolean, val order: Int) {
        class Comment(val item: XmlDanmakuItem) : TimelineEvent(item.timeSec, false, item.index)
        class SuperChat(val item: XmlSuperChatItem) : TimelineEvent(item.timeSec, true, item.index)
    }

    private sealed class RenderPiece(val widthPx: Int) {
        class Text(val text: String, widthPx: Int) : RenderPiece(widthPx)
        class Emote(val asset: VectorEmoteAsset) : RenderPiece(asset.width)
    }

    fun convert(
        doc: DanmakuDocument,
        options: AssConvertOptions = AssConvertOptions(),
        emoteAssets: Map<String, VectorEmoteAsset> = emptyMap(),
        measureTextPx: (String, Int) -> Int = ::estimateTextWidthPx,
    ): AssConvertResult {
        val clipStart = options.clipStartXmlSec
        val clipEnd = options.clipEndXmlSec
        val effectiveOffset = clipStart ?: options.timeOffsetSec

        val events = ArrayList<TimelineEvent>(doc.danmakus.size + doc.superChats.size)
        for (d in doc.danmakus) {
            if (clipStart != null && d.timeSec < clipStart) continue
            if (clipEnd != null && d.timeSec > clipEnd) continue
            events.add(TimelineEvent.Comment(d))
        }
        if (options.includeSuperChat) {
            for (sc in doc.superChats) {
                if (clipStart != null && sc.timeSec < clipStart) continue
                if (clipEnd != null && sc.timeSec > clipEnd) continue
                events.add(TimelineEvent.SuperChat(sc))
            }
        }
        events.sortWith(
            compareBy<TimelineEvent> { it.timeSec }
                .thenBy { it.isSc }
                .thenBy { it.order }
        )

        val fontSize = options.fontSize.coerceIn(28, 96)
        val laneCount = options.lanes.coerceIn(1, 16)
        val speed = options.speedPxPerSec.coerceAtLeast(80.0)
        val gap = options.gapPx.coerceAtLeast(16)
        val laneHeight = max(36, (fontSize * 0.90).roundToInt())
        val topMargin = 10

        val laneFree = DoubleArray(laneCount) { Double.NEGATIVE_INFINITY }
        var nextLane = 0

        val sb = StringBuilder(4096)
        val rawTitle = doc.metadata.roomTitle.ifBlank { doc.metadata.userName }.ifBlank { "B站直播弹幕" }
        val cleanTitle = rawTitle.replace('\r', ' ').replace('\n', ' ').trim()
        sb.append(
            """[Script Info]
Title: $cleanTitle
ScriptType: v4.00+
PlayResX: ${options.playResX}
PlayResY: ${options.playResY}
ScaledBorderAndShadow: yes
WrapStyle: 2
YCbCr Matrix: TV.709

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Danmaku,${options.fontName},$fontSize,&H00FFFFFF,&H00FFFFFF,&H00000000,&H70000000,0,0,0,0,100,100,0,0,1,2.4,0.5,7,0,0,0,1
Style: Emote,${options.fontName},$fontSize,&H00FFFFFF,&H00FFFFFF,&HFF000000,&HFF000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1
Style: SC,${options.fontName},$fontSize,&H006AD5FF,&H006AD5FF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2.6,0.8,7,0,0,0,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
"""
        )

        var dialogueCount = 0
        var commentCount = 0
        var scCount = 0
        var renderedVectorEmoteCount = 0
        var fallbackEmoteCount = 0

        for (ev in events) {
            val relSec = ev.timeSec - effectiveOffset
            val rawText: String
            val styleName: String
            val colorRgb: Int

            when (ev) {
                is TimelineEvent.Comment -> {
                    rawText = ev.item.body
                    styleName = "Danmaku"
                    colorRgb = ev.item.color
                }
                is TimelineEvent.SuperChat -> {
                    val userLabel = ev.item.user.ifBlank { "观众" }
                    rawText = "SC(¥${ev.item.priceRaw}) $userLabel：${ev.item.message}"
                    styleName = "SC"
                    colorRgb = 0xFFD56A
                }
            }

            val safe = safeAssText(rawText)
            if (safe.isEmpty()) continue

            val rawPieces = ArrayList<RenderPiece>()
            var cursor = 0
            for (match in DanmakuXmlReader.IMAGE_EMOTE_REGEX.findAll(safe)) {
                if (match.range.first > cursor) {
                    val seg = safe.substring(cursor, match.range.first)
                    if (seg.isNotBlank()) {
                        rawPieces.add(RenderPiece.Text(seg, measureTextPx(seg, fontSize)))
                    }
                }
                val url = match.groupValues[1]
                when (options.emoteMode) {
                    AssEmoteMode.VECTOR_DRAWING -> {
                        val asset = emoteAssets[url]
                        if (asset != null && asset.drawings.isNotEmpty()) {
                            rawPieces.add(RenderPiece.Emote(asset))
                            renderedVectorEmoteCount += 1
                        } else {
                            val ph = "[表情]"
                            rawPieces.add(RenderPiece.Text(ph, measureTextPx(ph, fontSize)))
                            fallbackEmoteCount += 1
                        }
                    }
                    AssEmoteMode.PLACEHOLDER -> {
                        val ph = "[表情]"
                        rawPieces.add(RenderPiece.Text(ph, measureTextPx(ph, fontSize)))
                        fallbackEmoteCount += 1
                    }
                    AssEmoteMode.HIDE_PURE_EMOTE -> {
                        // Drop image emote tags in pure-text distraction-free mode.
                    }
                }
                cursor = match.range.last + 1
            }
            if (cursor < safe.length) {
                val tail = safe.substring(cursor)
                if (tail.isNotBlank()) {
                    rawPieces.add(RenderPiece.Text(tail, measureTextPx(tail, fontSize)))
                }
            }

            if (rawPieces.isEmpty()) continue

            // Coalesce adjacent text pieces so placeholder mode outputs one clean Dialogue line.
            val pieces = ArrayList<RenderPiece>(rawPieces.size)
            for (piece in rawPieces) {
                val last = pieces.lastOrNull()
                if (piece is RenderPiece.Text && last is RenderPiece.Text) {
                    val combined = last.text + piece.text
                    pieces[pieces.lastIndex] = RenderPiece.Text(combined, measureTextPx(combined, fontSize))
                } else {
                    pieces.add(piece)
                }
            }

            val totalWidth = pieces.sumOf { it.widthPx } + 16
            val life = (options.playResX + totalWidth + 16.0) / speed
            val start = max(0.0, relSec)
            val end = relSec + life
            if (end <= start) continue

            val freeIndices = (0 until laneCount).filter { laneFree[it] <= start }
            val lane = if (freeIndices.isNotEmpty()) {
                freeIndices.minBy { (it - nextLane + laneCount) % laneCount }
            } else {
                // During dense bursts, fall back to earliest-free lane instead of throwing.
                (0 until laneCount).minWith(
                    compareBy<Int> { laneFree[it] }
                        .thenBy { (it - nextLane + laneCount) % laneCount }
                )
            }
            nextLane = (lane + 1) % laneCount
            laneFree[lane] = start + (totalWidth + gap) / speed

            val startStr = formatAssTimestamp(start)
            val endStr = formatAssTimestamp(end)
            val x0 = options.playResX + 8.0 - speed * (start - relSec)
            val x1 = options.playResX + 8.0 - speed * (end - relSec)
            val y = topMargin + laneHeight * lane

            val colorHex = rgbToAssBgrHex(colorRgb)
            var dx = 0
            for (piece in pieces) {
                when (piece) {
                    is RenderPiece.Text -> {
                        val px0 = formatCoord(x0 + dx)
                        val px1 = formatCoord(x1 + dx)
                        sb.append("Dialogue: 0,")
                            .append(startStr).append(',').append(endStr).append(',')
                            .append(styleName).append(",,0,0,0,,")
                            .append("{\\an7\\q2\\c&H").append(colorHex).append("&\\move(")
                            .append(px0).append(',').append(y).append(',')
                            .append(px1).append(',').append(y).append(")}")
                            .append(piece.text).append('\n')
                        dialogueCount += 1
                    }
                    is RenderPiece.Emote -> {
                        val emoteDrawings = piece.asset.drawings
                        val dyCenter = ((fontSize - piece.asset.height) * 0.15).roundToInt().coerceAtLeast(0)
                        for (draw in emoteDrawings) {
                            val px0 = formatCoord(x0 + dx + draw.dx)
                            val px1 = formatCoord(x1 + dx + draw.dx)
                            val py = y + dyCenter + draw.dy
                            val drawColorHex = rgbToAssBgrHex(draw.rgb)
                            val alphaHex = String.format(Locale.US, "%02X", draw.alpha.coerceIn(0, 255))
                            sb.append("Dialogue: 1,")
                                .append(startStr).append(',').append(endStr).append(',')
                                .append("Emote,,0,0,0,,")
                                .append("{\\an7\\bord0\\shad0\\blur0\\1c&H").append(drawColorHex)
                                .append("&\\1a&H").append(alphaHex).append("&\\move(")
                                .append(px0).append(',').append(py).append(',')
                                .append(px1).append(',').append(py).append(")\\p1}")
                                .append(draw.path).append('\n')
                            dialogueCount += 1
                        }
                    }
                }
                dx += piece.widthPx
            }

            if (ev.isSc) scCount += 1 else commentCount += 1
        }

        return AssConvertResult(
            assContent = sb.toString(),
            eventCount = dialogueCount,
            commentCount = commentCount,
            scCount = scCount,
            renderedVectorEmoteCount = renderedVectorEmoteCount,
            fallbackEmoteCount = fallbackEmoteCount,
        )
    }

    fun writeAssFile(targetFile: File, assContent: String) {
        targetFile.parentFile?.mkdirs()
        FileOutputStream(targetFile).use { fos ->
            fos.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
            fos.write(assContent.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
        }
    }

    fun buildAssOutputFilename(
        xmlFile: File,
        clipStartSec: Double? = null,
        clipEndSec: Double? = null,
    ): String {
        val stem = xmlFile.nameWithoutExtension.ifBlank { "danmaku" }
        return if (clipStartSec == null) {
            "$stem.ass"
        } else {
            val startTag = formatFilenameClock(clipStartSec)
            val endTag = formatFilenameClock(clipEndSec ?: clipStartSec)
            "${stem}_cut_${startTag}-${endTag}.ass"
        }
    }

    fun safeAssText(text: String): String {
        val collapsed = text.trim().replace(Regex("\\s+"), " ")
        if (collapsed.isEmpty()) return ""
        return collapsed
            .replace("\\", "＼")
            .replace("{", "｛")
            .replace("}", "｝")
    }

    fun rgbToAssBgrHex(rgb: Int): String {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        return String.format(Locale.US, "%02X%02X%02X", b, g, r)
    }

    fun formatAssTimestamp(sec: Double): String {
        val cs = max(0L, (sec * 100.0).roundToLong())
        val h = cs / 360000L
        val m = (cs % 360000L) / 6000L
        val s = (cs % 6000L) / 100L
        val remCs = cs % 100L
        return String.format(Locale.US, "%d:%02d:%02d.%02d", h, m, s, remCs)
    }

    fun estimateTextWidthPx(text: String, fontSize: Int): Int {
        if (text.isEmpty()) return 0
        var width = 0.0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val step = Character.charCount(cp)
            width += when {
                cp in 0x20..0x7E -> fontSize * 0.56
                cp >= 0x1F000 -> fontSize * 1.1
                else -> fontSize * 1.0
            }
            i += step
        }
        return ceil(width).toInt()
    }

    private fun formatCoord(v: Double): String = String.format(Locale.US, "%.2f", v)

    private fun formatFilenameClock(sec: Double): String {
        val total = max(0.0, sec).roundToLong()
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%dh%02dm%02ds", h, m, s)
        } else {
            String.format(Locale.US, "%02dm%02ds", m, s)
        }
    }
}
