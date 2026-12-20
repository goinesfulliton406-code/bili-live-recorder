package com.mumaomeme.bilidanmaku.core

data class RecapData(val duration: Double, val bins: List<Int>, val peak: Double, val rate: Int,
                     val words: List<String>, val marks: List<ClipPoint>, val highlights: List<ClipPoint>) {
    companion object {
        const val WIDTH = 1080
        const val BARS = 92
        const val GAP = 26
        const val CARD_WIDTH = 992
        fun build(doc: DanmakuDocument, report: HighlightReport, marks: List<ClipPoint>): RecapData {
            val duration = maxOf(1.0, report.durationSec - report.recordOffsetSec)
            val groups = doc.danmakus.filter { it.timeSec>=report.recordOffsetSec }
                .groupBy { ((it.timeSec-report.recordOffsetSec)/report.bucketSec).toInt() }
            val buckets = groups.mapValues { it.value.size }
            val bins = MutableList(BARS) { 0 }
            fun center(i: Int) = minOf(duration, (i + .5) * report.bucketSec)
            for (i in buckets.keys) {
                val slot = (center(i) / duration * BARS).toInt().coerceIn(bins.indices)
                bins[slot] = maxOf(bins[slot], Math.ceil(DanmakuHighlightAnalyzer.engagement(groups.getValue(i),false)).toInt())
            }
            val peak = buckets.maxByOrNull { it.value }
            val highlights = report.moments.map { ClipPoint.peak(it, report.recordOffsetSec) }
            return RecapData(duration, bins, highlights.firstOrNull()?.time?.coerceAtMost(duration) ?: 0.0,
                (peak?.value ?: 0) * 60 / report.bucketSec,
                DanmakuHighlightAnalyzer.extractHotwords(doc.danmakus, 10), marks, highlights)
        }
    }
}
