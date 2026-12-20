package com.mumaomeme.bilidanmaku.core

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class HighlightMoment(
    val rank: Int,
    val xmlStartSec: Double,
    val xmlEndSec: Double,
    val displayStartSec: Double,
    val displayEndSec: Double,
    val peakXmlSec: Double,
    val danmakuCount: Int,
    val scCount: Int,
    val peakRatePerMin: Double,
    val score: Double,
    val hotwords: List<String>,
)

data class CurveBin(
    val startXmlSec: Double,
    val endXmlSec: Double,
    val normalizedIntensity: Float,
    val danmakuCount: Int,
    val hasSuperChat: Boolean,
)

data class HighlightReport(
    val totalDanmaku: Int,
    val totalSuperChat: Int,
    val totalGifts: Int,
    val totalImageEmotes: Int,
    val durationSec: Double,
    val bucketSec: Int,
    val recordOffsetSec: Double,
    val curveBins: List<CurveBin>,
    val highlightBinIndices: List<Int>,
    val moments: List<HighlightMoment>,
    val topSuperChats: List<XmlSuperChatItem>,
)

object DanmakuHighlightAnalyzer {
    private val LAUGH_RUN_REGEX = Regex("哈{2,}")
    private val GRASS_RUN_REGEX = Regex("[草艹]{2,}")
    private val QMARK_RUN_REGEX = Regex("[？?]{2,}")
    private val SIX_RUN_REGEX = Regex("\\b6{2,}\\b")
    private val TWO33_RUN_REGEX = Regex("\\b233+\\b")
    private val W_RUN_REGEX = Regex("(?i)\\bw{3,}\\b")
    private val AWSL_REGEX = Regex("(?i)\\bawsl\\b")
    private val TEXT_EMOTE_REGEX = Regex("\\[[^\\]\\s]{1,12}]")
    private val CJK_RUN_REGEX = Regex("[\\u4E00-\\u9FFF]{2,12}")
    private val EDGE_PUNCT_REGEX = Regex("^[\\s.,!?:;~`\"'()（）【】、。，！？：；…·—\\-]+|[\\s.,!?:;~`\"'()（）【】、。，！？：；…·—\\-]+$")

    private val STOPWORDS = setOf(
        "这个", "那个", "什么", "怎么", "为什么", "不是", "就是", "可以", "有没有",
        "一下", "你们", "我们", "自己", "现在", "已经", "还是", "觉得", "感觉",
        "其实", "时候", "如果", "因为", "所以", "虽然", "但是", "然后", "应该",
        "可能", "大家", "今天", "昨天", "明天", "一个", "没有", "这样", "那样",
        "这么", "那么", "知道", "出来", "起来", "下去", "过来", "有点", "不会",
        "不能", "不要", "的话", "而且", "只是", "一样", "一直", "或者", "确实",
        "表情",
    )

    fun chooseBucketSeconds(durationSec: Double): Int = when {
        durationSec <= 180.0 -> 5
        durationSec <= 900.0 -> 10
        durationSec <= 3600.0 -> 20
        else -> 30
    }

    // Bound a speaker's contribution without suppressing a crowd repeating the same laugh.
    private val cheer = Regex("好听|好聽|安可|开口跪|天籁|打call|应援|Encore|🎵|🎶|👏", RegexOption.IGNORE_CASE)
    internal fun engagement(items: List<XmlDanmakuItem>, singing: Boolean): Double {
        val n = items.size
        if (n == 0) return 0.0
        val users = items.map { it.uid.takeUnless { id -> id.isBlank() || id == "0" } ?: it.user }.filter { it.isNotBlank() }.toSet()
        val texts = items.map { it.body.trim().lowercase() }
        val distinct = texts.toSet().size
        val speakers = users.size.takeIf { it > 0 } ?: distinct
        val diversity = distinct.toDouble() / n
        if (n >= 8 && speakers <= 2 && diversity <= .25) return 0.0
        val support = if (singing) texts.count { cheer.containsMatchIn(it) }.toDouble()/n else 0.0
        return min(n, speakers * 3) * (.55 + .30 * min(1.0, speakers.toDouble()/n) + .15 * diversity) * (1 + .35 * support)
    }

    fun analyze(
        doc: DanmakuDocument,
        useRecordOffset: Boolean = true,
        topN: Int = 5,
        preset: String = "standard",
    ): HighlightReport {
        require(preset == "standard" || preset == "singing")
        val singing = preset == "singing"
        val offsetSec = if (useRecordOffset) doc.metadata.autoRecordOffsetSec else 0.0
        val maxDanmakuTime = doc.danmakus.maxOfOrNull { it.timeSec } ?: 0.0
        val maxScTime = doc.superChats.maxOfOrNull { it.timeSec } ?: 0.0
        val timelineEnd = max(doc.durationSec, max(maxDanmakuTime, maxScTime))
        // Recovery may close an old session much later. Keep the full timeline while
        // bounding allocation, even if an epoch timestamp was stored as relative time.
        val maxBuckets = 16_384
        val bucketSec = max(chooseBucketSeconds(timelineEnd), ceil(timelineEnd / maxBuckets).toInt())

        val topSuperChats = doc.superChats
            .sortedWith(compareByDescending<XmlSuperChatItem> { it.priceValue }.thenBy { it.timeSec })
            .take(10)

        if (doc.danmakus.isEmpty() && doc.superChats.isEmpty()) {
            return HighlightReport(
                totalDanmaku = 0,
                totalSuperChat = 0,
                totalGifts = doc.giftCount,
                totalImageEmotes = doc.imageEmoteCount,
                durationSec = timelineEnd,
                bucketSec = bucketSec,
                recordOffsetSec = offsetSec,
                curveBins = emptyList(),
                highlightBinIndices = emptyList(),
                moments = emptyList(),
                topSuperChats = emptyList(),
            )
        }

        val numBuckets = max(1, ceil(max(timelineEnd, bucketSec.toDouble()) / bucketSec).toInt())
        require(numBuckets <= maxBuckets) { "弹幕时间跨度异常，请检查 XML 时间戳" }
        val dCounts = IntArray(numBuckets)
        val scCounts = IntArray(numBuckets)
        val scPrices = DoubleArray(numBuckets)
        val bucketDanmakus = Array(numBuckets) { ArrayList<XmlDanmakuItem>() }

        for (d in doc.danmakus) {
            val idx = (d.timeSec / bucketSec).toInt().coerceIn(0, numBuckets - 1)
            dCounts[idx] += 1
            bucketDanmakus[idx].add(d)
        }
        for (sc in doc.superChats) {
            val idx = (sc.timeSec / bucketSec).toInt().coerceIn(0, numBuckets - 1)
            scCounts[idx] += 1
            scPrices[idx] += sc.priceValue
        }

        val rawScores = DoubleArray(numBuckets) { i ->
            engagement(bucketDanmakus[i], singing) + scCounts[i] * 3.0 + scPrices[i] / 30.0
        }
        val smoothedScores = DoubleArray(numBuckets) { i ->
            val left = if (i > 0) rawScores[i - 1] else rawScores[i]
            val right = if (i + 1 < numBuckets) rawScores[i + 1] else rawScores[i]
            if (singing) (rawScores[max(0,i-2)] + 2*left + 3*rawScores[i] + 2*right +
                rawScores[min(numBuckets-1,i+2)]) / 9
            else 0.25 * left + 0.5 * rawScores[i] + 0.25 * right
        }

        val candidateIndices = (0 until numBuckets)
            .filter { rawScores[it] > 0 }
            .sortedWith(
                compareByDescending<Int> { smoothedScores[it] }
                    .thenByDescending { rawScores[it] }
                    .thenBy { it }
            )

        val minGapSec = if (timelineEnd < 300.0) {
            max(bucketSec * 2.0, 15.0)
        } else {
            max(bucketSec * 3.0, 60.0)
        }

        val selectedPeaks = ArrayList<Int>(topN)
        for (idx in candidateIndices) {
            if (selectedPeaks.size >= topN) break
            val centerSec = (idx + 0.5) * bucketSec
            val tooClose = selectedPeaks.any { picked ->
                val pickedCenter = (picked + 0.5) * bucketSec
                kotlin.math.abs(centerSec - pickedCenter) < minGapSec
            }
            if (!tooClose) {
                selectedPeaks.add(idx)
            }
        }

        val effectiveDuration = max(timelineEnd, bucketSec.toDouble())
        val moments = selectedPeaks.mapIndexed { pos, peakIdx ->
            val peakStart = peakIdx * bucketSec.toDouble()
            val peakEnd = min(effectiveDuration, (peakIdx + 1) * bucketSec.toDouble())
            val winStart = max(0.0, peakStart - bucketSec)
            val winEnd = min(effectiveDuration, peakEnd + bucketSec)

            val windowDanmakus = doc.danmakus.filter { it.timeSec in winStart..winEnd }
            val windowScCount = doc.superChats.count { it.timeSec in winStart..winEnd }
            val dispStart = max(0.0, winStart - offsetSec)
            val dispEnd = max(dispStart, winEnd - offsetSec)
            val peakRate = dCounts[peakIdx] * (60.0 / bucketSec)

            HighlightMoment(
                rank = pos + 1,
                xmlStartSec = winStart,
                xmlEndSec = winEnd,
                displayStartSec = dispStart,
                displayEndSec = dispEnd,
                peakXmlSec = peakStart + bucketSec * 0.5,
                danmakuCount = windowDanmakus.size,
                scCount = windowScCount,
                peakRatePerMin = peakRate,
                score = smoothedScores[peakIdx],
                hotwords = extractHotwords(windowDanmakus, maxWords = 3),
            )
        }

        val (curveBins, highlightBinIndices) = buildCurveBins(
            numBuckets = numBuckets,
            bucketSec = bucketSec,
            effectiveDuration = effectiveDuration,
            dCounts = dCounts,
            scCounts = scCounts,
            smoothedScores = smoothedScores,
            selectedPeaks = selectedPeaks,
        )

        return HighlightReport(
            totalDanmaku = doc.danmakus.size,
            totalSuperChat = doc.superChats.size,
            totalGifts = doc.giftCount,
            totalImageEmotes = doc.imageEmoteCount,
            durationSec = timelineEnd,
            bucketSec = bucketSec,
            recordOffsetSec = offsetSec,
            curveBins = curveBins,
            highlightBinIndices = highlightBinIndices,
            moments = moments,
            topSuperChats = topSuperChats,
        )
    }

    private fun buildCurveBins(
        numBuckets: Int,
        bucketSec: Int,
        effectiveDuration: Double,
        dCounts: IntArray,
        scCounts: IntArray,
        smoothedScores: DoubleArray,
        selectedPeaks: List<Int>,
    ): Pair<List<CurveBin>, List<Int>> {
        val targetBars = if (numBuckets > 72) 64 else numBuckets
        val binScores = DoubleArray(targetBars)
        val binDanmaku = IntArray(targetBars)
        val binHasSc = BooleanArray(targetBars)
        val binStart = DoubleArray(targetBars)
        val binEnd = DoubleArray(targetBars)

        for (bar in 0 until targetBars) {
            val fromBucket = (bar * numBuckets) / targetBars
            val toBucket = max(fromBucket + 1, ((bar + 1) * numBuckets) / targetBars).coerceAtMost(numBuckets)
            binStart[bar] = fromBucket * bucketSec.toDouble()
            binEnd[bar] = min(effectiveDuration, toBucket * bucketSec.toDouble())
            var maxScore = 0.0
            var countSum = 0
            var hasSc = false
            for (b in fromBucket until toBucket) {
                if (smoothedScores[b] > maxScore) maxScore = smoothedScores[b]
                countSum += dCounts[b]
                if (scCounts[b] > 0) hasSc = true
            }
            binScores[bar] = maxScore
            binDanmaku[bar] = countSum
            binHasSc[bar] = hasSc
        }

        val maxBarScore = binScores.maxOrNull()?.takeIf { it > 0.0 } ?: 1.0
        val bins = (0 until targetBars).map { bar ->
            CurveBin(
                startXmlSec = binStart[bar],
                endXmlSec = binEnd[bar],
                normalizedIntensity = (binScores[bar] / maxBarScore).toFloat().coerceIn(0f, 1f),
                danmakuCount = binDanmaku[bar],
                hasSuperChat = binHasSc[bar],
            )
        }
        val peakBarIndices = selectedPeaks.map { peakBucket ->
            ((peakBucket * targetBars) / numBuckets).coerceIn(0, targetBars - 1)
        }
        return bins to peakBarIndices
    }

    fun extractHotwords(items: List<XmlDanmakuItem>, maxWords: Int = 3): List<String> {
        if (items.isEmpty()) return emptyList()
        val counts = HashMap<String, Int>()
        val seen = HashSet<Pair<String,String>>()
        for (item in items) {
            val cleaned = normalizeMessageForHotword(item.body)
            if (cleaned.isEmpty()) continue
            val user = item.uid.takeUnless { it.isBlank() || it=="0" } ?: item.user
            if (!seen.add(user to cleaned)) continue

            for (emoteMatch in TEXT_EMOTE_REGEX.findAll(cleaned)) {
                val token = emoteMatch.value
                counts[token] = (counts[token] ?: 0) + 2
            }

            val withoutEmotes = TEXT_EMOTE_REGEX.replace(cleaned, " ").trim().replace(Regex("\\s+"), " ")
            if (withoutEmotes.isNotEmpty() && withoutEmotes.length <= 16 && withoutEmotes !in STOPWORDS) {
                counts[withoutEmotes] = (counts[withoutEmotes] ?: 0) + 2
            }

            for (cjkMatch in CJK_RUN_REGEX.findAll(withoutEmotes)) {
                val run = cjkMatch.value
                if (run.length <= 4) {
                    if (run !in STOPWORDS) {
                        counts[run] = (counts[run] ?: 0) + 1
                    }
                } else {
                    for (n in 2..4) {
                        for (start in 0..(run.length - n)) {
                            val gram = run.substring(start, start + n)
                            if (gram !in STOPWORDS) {
                                counts[gram] = (counts[gram] ?: 0) + 1
                            }
                        }
                    }
                }
            }
        }

        val ranked = counts.entries
            .filter { it.value >= 2 }
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }
                    .thenByDescending { it.key.length.coerceAtMost(8) }
                    .thenBy { it.key }
            )
            .map { it.key }

        val picked = ArrayList<String>(maxWords)
        for (word in ranked) {
            if (picked.size >= maxWords) break
            val overlaps = picked.any { existing ->
                existing.contains(word) || word.contains(existing)
            }
            if (!overlaps) {
                picked.add(word)
            }
        }
        return picked
    }

    internal fun normalizeMessageForHotword(raw: String): String {
        var s = DanmakuXmlReader.IMAGE_EMOTE_REGEX.replace(raw, " ")
        s = s.trim().replace(Regex("\\s+"), " ")
        s = EDGE_PUNCT_REGEX.replace(s, "")
        if (s.isEmpty()) return ""
        s = LAUGH_RUN_REGEX.replace(s, "哈哈哈哈")
        s = GRASS_RUN_REGEX.replace(s, "草")
        s = QMARK_RUN_REGEX.replace(s, "？")
        s = SIX_RUN_REGEX.replace(s, "666")
        s = TWO33_RUN_REGEX.replace(s, "2333")
        s = W_RUN_REGEX.replace(s, "www")
        s = AWSL_REGEX.replace(s, "AWSL")
        if (s == "?") s = "？"
        return s.trim()
    }

    fun formatClipboardSummary(report: HighlightReport, title: String = ""): String = buildString {
        if (title.isNotBlank()) {
            append(title).append('\n')
        }
        append(
            String.format(
                Locale.US,
                "总时长 %s · 弹幕 %d 条 · SC %d 条 · 礼物 %d 次",
                DanmakuXmlReader.formatClockSec(report.durationSec),
                report.totalDanmaku,
                report.totalSuperChat,
                report.totalGifts,
            )
        )
        if (report.recordOffsetSec > 0.5) {
            append(
                String.format(
                    Locale.US,
                    "（已按录播起点对齐 -%ds）",
                    report.recordOffsetSec.roundToInt(),
                )
            )
        }
        append('\n')
        if (report.moments.isEmpty()) {
            append("暂无高能弹幕片段\n")
        } else {
            append("\nTop ${report.moments.size} 高能时刻：\n")
            for (m in report.moments) {
                val startStr = DanmakuXmlReader.formatClockSec(m.displayStartSec)
                val endStr = DanmakuXmlReader.formatClockSec(m.displayEndSec)
                append("${m.rank}. [$startStr - $endStr] ${m.danmakuCount}条弹幕")
                if (m.scCount > 0) append(" · ${m.scCount}条SC")
                append("（峰值 ${m.peakRatePerMin.roundToInt()}条/分）")
                if (m.hotwords.isNotEmpty()) {
                    append(" · 热词: ${m.hotwords.joinToString(" / ")}")
                }
                append('\n')
            }
        }
        if (report.topSuperChats.isNotEmpty()) {
            append("\n醒目留言 (SC)：\n")
            for (sc in report.topSuperChats.take(5)) {
                val ts = DanmakuXmlReader.formatClockSec(max(0.0, sc.timeSec - report.recordOffsetSec))
                val user = sc.user.ifBlank { "匿名" }
                append("- [$ts] ¥${sc.priceRaw} $user: ${sc.message}\n")
            }
        }
    }.trimEnd()
}
