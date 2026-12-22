package com.mumaomeme.bilidanmaku.core

import android.util.Xml
import java.io.File
import org.xmlpull.v1.XmlPullParser

// Coarsen in pairs as the timeline grows. Memory stays fixed even for long broadcasts.
internal fun density(file: File, keepReading: () -> Boolean): IntArray {
    val bins = IntArray(1024)
    var step = 0.25
    var last = 0.0
    file.inputStream().buffered().use { input ->
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(input, "UTF-8")
        try {
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (!keepReading()) break
                if (parser.eventType != XmlPullParser.START_TAG || parser.name != "d") continue
                val time = parser.getAttributeValue(null, "p")?.substringBefore(',')?.toDoubleOrNull() ?: continue
                if (!time.isFinite() || time < 0.0) continue
                while (time / step >= bins.size) {
                    for (i in 0 until bins.size / 2) bins[i] = bins[i * 2] + bins[i * 2 + 1]
                    bins.fill(0, bins.size / 2)
                    step *= 2
                }
                bins[(time / step).toInt()]++
                last = maxOf(last, time)
            }
        } catch (_: org.xmlpull.v1.XmlPullParserException) {
            // Older interrupted recordings may end before their closing tag.
        }
    }
    val bars = IntArray(64)
    val used = (last / step).toInt() + 1
    for (i in 0 until used) bars[i * bars.size / used] += bins[i]
    return bars
}
