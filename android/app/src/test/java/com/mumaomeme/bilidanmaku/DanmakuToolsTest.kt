package com.mumaomeme.bilidanmaku

import com.mumaomeme.bilidanmaku.core.AssConvertOptions
import com.mumaomeme.bilidanmaku.core.AssEmoteMode
import com.mumaomeme.bilidanmaku.core.AssEmoteRenderer
import com.mumaomeme.bilidanmaku.core.DanmakuHighlightAnalyzer
import com.mumaomeme.bilidanmaku.core.DanmakuXmlReader
import com.mumaomeme.bilidanmaku.core.VectorEmoteAsset
import com.mumaomeme.bilidanmaku.core.VectorEmoteDrawPath
import com.mumaomeme.bilidanmaku.core.XmlToAssConverter
import com.mumaomeme.bilidanmaku.ui.LegacyStorageRequests
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DanmakuToolsTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun xmlReaderParsesMetadataOffsetRepairAndMultilineTags() {
        val xml = "\uFEFF" + """
            <i>
              <metadata>
                <user_name>沐毛&amp;Meme</user_name>
                <room_id>1967212929</room_id>
                <room_title>测试 &lt;直播&gt;</room_title>
                <area>三角洲行动</area>
                <parent_area>网游</parent_area>
                <live_start_time>2026-11-18T02:00:00.000Z</live_start_time>
                <record_start_time>2026-11-18T02:10:00.000Z</record_start_time>
                <live_end_time>2026-11-18T03:00:00.000Z</live_end_time>
                <recorder>bili-danmaku-android</recorder>
              </metadata>
              <d p="610.500,1,25,16777215,1794968056434,0,,-1" uid="101" user="A&amp;B">1 &lt; 2 & literal <3 and Q&A &#x2764;</d>
              <d p="615.000,1,25,16711680,1794968061000,0,,-1" uid="102" user="EmoteUser">
                你好 [https://i0.hdslb.com/bfs/live/test_emote.png]
              </d>
              <sc ts="620.250" uid="201" user="金主" price="50">冲呀 &amp; 加油</sc>
              <gift ts="621.000" uid="202" user="路人" giftname="辣条" giftcount="1" cointype="silver" price="100"></gift>
              <gift ts="622.000" uid="203" user="路人2" giftname="小心心" giftcount="1" cointype="silver" price="0" />
            </i>
        """.trimIndent()

        val doc = DanmakuXmlReader.parse(xml)
        assertEquals("沐毛&Meme", doc.metadata.userName)
        assertEquals(1967212929, doc.metadata.roomId)
        assertEquals("测试 <直播>", doc.metadata.roomTitle)
        assertEquals(600.0, doc.metadata.autoRecordOffsetSec, 0.001)
        assertEquals(3600.0, doc.durationSec, 0.001)

        assertEquals(2, doc.danmakus.size)
        assertEquals("1 < 2 & literal <3 and Q&A ❤", doc.danmakus[0].body)
        assertEquals("A&B", doc.danmakus[0].user)
        assertEquals(16711680, doc.danmakus[1].color)
        assertTrue(doc.danmakus[1].body.contains("[https://i0.hdslb.com/bfs/live/test_emote.png]"))

        assertEquals(1, doc.superChats.size)
        assertEquals("冲呀 & 加油", doc.superChats[0].message)
        assertEquals(50.0, doc.superChats[0].priceValue, 0.001)
        assertEquals(2, doc.giftCount)
        assertEquals(1, doc.imageEmoteCount)

        // Segment _p02 zero offset verification
        val segXml = """
            <i>
              <metadata>
                <live_start_time>2026-11-18T02:30:00Z</live_start_time>
                <record_start_time>2026-11-18T02:30:00Z</record_start_time>
                <live_end_time>2026-11-18T02:45:00Z</live_end_time>
              </metadata>
            </i>
        """.trimIndent()
        val segDoc = DanmakuXmlReader.parse(segXml)
        assertEquals(0.0, segDoc.metadata.autoRecordOffsetSec, 0.001)
        assertEquals("01:05", DanmakuXmlReader.formatClockSec(65.0))
        assertEquals("1:01:05", DanmakuXmlReader.formatClockSec(3665.0))
    }

    @Test
    fun highlightAnalyzerFindsPeaksHotwordsScsAndHandlesEmpty() {
        val emptyDoc = DanmakuXmlReader.parse("<i><metadata><live_start_time>2026-11-18T02:00:00Z</live_start_time></metadata></i>")
        val emptyReport = DanmakuHighlightAnalyzer.analyze(emptyDoc)
        assertEquals(0, emptyReport.totalDanmaku)
        assertTrue(emptyReport.moments.isEmpty())
        assertTrue(emptyReport.curveBins.isEmpty())

        val sb = StringBuilder()
        sb.append("<i><metadata>")
        sb.append("<room_title>高能测试</room_title>")
        sb.append("<live_start_time>2026-11-18T02:00:00Z</live_start_time>")
        sb.append("<record_start_time>2026-11-18T02:01:00Z</record_start_time>")
        sb.append("<live_end_time>2026-11-18T02:10:00Z</live_end_time>")
        sb.append("</metadata>")
        // Peak 1 around 120s (display 60s): laughs + emote URL + SC
        for (i in 0 until 18) {
            val t = 120.0 + i * 0.4
            val text = if (i % 3 == 0) "哈哈哈哈 [https://i0.hdslb.com/bfs/live/laugh.png]" else "哈哈哈哈哈"
            sb.append("""<d p="$t,1,25,16777215,1700000000000,0,,-1" uid="$i" user="U$i">$text</d>""")
        }
        sb.append("""<sc ts="125.0" uid="999" user="老板" price="100">笑死我了</sc>""")
        // Peak 2 around 320s (display 260s): grass + [dog]
        for (i in 0 until 10) {
            val t = 320.0 + i * 0.6
            sb.append("""<d p="$t,1,25,16777215,1700000000000,0,,-1" uid="5$i" user="V$i">草草草 [dog]</d>""")
        }
        sb.append("""<sc ts="322.0" uid="888" user="粉丝" price="30">太离谱了</sc>""")
        sb.append("</i>")

        val doc = DanmakuXmlReader.parse(sb.toString())
        val report = DanmakuHighlightAnalyzer.analyze(doc, useRecordOffset = true, topN = 5)
        assertEquals(60.0, report.recordOffsetSec, 0.001)
        assertEquals(28, report.totalDanmaku)
        assertEquals(2, report.totalSuperChat)
        assertTrue(report.moments.size >= 2)

        val top1 = report.moments[0]
        assertEquals(1, top1.rank)
        assertTrue(top1.peakXmlSec in 110.0..135.0)
        assertTrue(top1.displayStartSec < top1.xmlStartSec)
        assertTrue(top1.hotwords.any { it.contains("哈哈") })
        assertFalse(top1.hotwords.any { it.contains("https://") })

        val top2 = report.moments[1]
        assertTrue(top2.peakXmlSec in 310.0..335.0)
        assertTrue(top2.hotwords.any { it == "草" || it == "[dog]" })

        assertEquals("100", report.topSuperChats[0].priceRaw)
        assertEquals("30", report.topSuperChats[1].priceRaw)

        val summary = DanmakuHighlightAnalyzer.formatClipboardSummary(report, "高能测试")
        assertTrue(summary.contains("Top "))
        assertTrue(summary.contains("哈哈哈哈"))
        assertTrue(summary.contains("¥100"))
    }

    @Test
    fun assEmoteRendererAllowlistAndHorizontalRunEncodingWork() {
        assertTrue(AssEmoteRenderer.isAllowedEmoteUrl("https://i0.hdslb.com/bfs/live/abc.png"))
        assertTrue(AssEmoteRenderer.isAllowedEmoteUrl("https://hdslb.com/bfs/test.png"))
        assertFalse(AssEmoteRenderer.isAllowedEmoteUrl("http://i0.hdslb.com/bfs/live/abc.png"))
        assertFalse(AssEmoteRenderer.isAllowedEmoteUrl("https://example.com/a.png"))
        assertFalse(AssEmoteRenderer.isAllowedEmoteUrl("https://hdslb.com.evil.org/a.png"))

        val w = 4
        val h = 3
        val transparent = 0x00000000
        val lowAlpha = 0x10FF0000 // alpha=16 < 24 -> skipped
        val redOpaque = (0xFF shl 24) or (0xFF shl 16)
        val blueHalf = (0x80 shl 24) or 0xFF
        val pixels = intArrayOf(
            redOpaque, redOpaque, transparent, blueHalf,
            lowAlpha, redOpaque, redOpaque, transparent,
            transparent, transparent, blueHalf, blueHalf,
        )

        val asset = AssEmoteRenderer.encodeRgbaToVectorEmote(pixels, w, h)
        assertEquals(w + 4, asset.width)
        assertEquals(h, asset.height)
        assertEquals(2, asset.drawings.size)

        val redDraw = asset.drawings.first { it.rgb == 0xFF0000 || (it.rgb shr 16) > 200 }
        assertEquals(0, redDraw.alpha)
        assertTrue(redDraw.path.contains("m 0 0 l 2 0 2 1 0 1 0 0"))
        assertTrue(redDraw.path.contains("m 1 1 l 3 1 3 2 1 2 1 1"))

        val blueDraw = asset.drawings.first { (it.rgb and 0xFF) > 200 }
        assertEquals(255 - 0x80, blueDraw.alpha)
    }

    @Test
    fun xmlToAssConverterHandlesModesSlicingBurstsEscapingAndBom() {
        val sb = StringBuilder()
        sb.append("<i><metadata><room_title>ASS测试\n标题</room_title></metadata>")
        sb.append("""<d p="10.0,1,25,16746496,1700000000000,0,,-1" uid="1" user="A">\{escaped\} [https://i0.hdslb.com/bfs/live/e1.png]</d>""")
        sb.append("""<d p="11.0,1,25,16777215,1700000001000,0,,-1" uid="2" user="B">[https://i0.hdslb.com/bfs/live/e1.png]</d>""")
        sb.append("""<sc ts="12.0" uid="3" user="金主" price="50">加油</sc>""")
        // Dense burst of 36 comments at exact same second to verify no overflow crash
        for (i in 0 until 36) {
            sb.append("""<d p="30.0,1,25,16777215,1700000030000,0,,-1" uid="b$i" user="U$i">密集弹幕$i</d>""")
        }
        sb.append("</i>")

        val doc = DanmakuXmlReader.parse(sb.toString())

        // 1. Offline placeholder mode
        val placeholderRes = XmlToAssConverter.convert(
            doc,
            AssConvertOptions(fontSize = 56, lanes = 6, emoteMode = AssEmoteMode.PLACEHOLDER),
        )
        assertTrue(placeholderRes.assContent.contains("Style: Danmaku"))
        assertTrue(placeholderRes.assContent.contains("Style: SC"))
        // 0xFF8800 (16746496) -> RGB (255, 136, 0) -> BGR 0088FF
        assertTrue(placeholderRes.assContent.contains("\\c&H0088FF&"))
        assertTrue(placeholderRes.assContent.contains("＼｛escaped＼｝ [表情]"))
        assertTrue(placeholderRes.assContent.contains("SC(¥50) 金主：加油"))
        assertEquals(38, placeholderRes.commentCount)
        assertEquals(1, placeholderRes.scCount)
        assertEquals(2, placeholderRes.fallbackEmoteCount)

        // 2. Hide pure emote mode
        val hideRes = XmlToAssConverter.convert(
            doc,
            AssConvertOptions(lanes = 6, emoteMode = AssEmoteMode.HIDE_PURE_EMOTE),
        )
        assertEquals(37, hideRes.commentCount) // Pure-emote comment at 11.0s dropped; text+emote kept

        // 3. Vector drawing + slice mode rebasing to 0:00:00.00
        val fakeAsset = VectorEmoteAsset(
            width = 56,
            height = 52,
            drawings = listOf(VectorEmoteDrawPath(rgb = 0x112233, alpha = 0, dx = 1, dy = 2, path = "m 0 0 l 10 0 10 10 0 10 0 0")),
        )
        val sliceRes = XmlToAssConverter.convert(
            doc,
            AssConvertOptions(
                clipStartXmlSec = 10.0,
                clipEndXmlSec = 15.0,
                emoteMode = AssEmoteMode.VECTOR_DRAWING,
            ),
            emoteAssets = mapOf("https://i0.hdslb.com/bfs/live/e1.png" to fakeAsset),
        )
        assertEquals(2, sliceRes.commentCount)
        assertEquals(1, sliceRes.scCount)
        assertEquals(2, sliceRes.renderedVectorEmoteCount)
        assertTrue(sliceRes.assContent.contains("Dialogue: 0,0:00:00.00,"))
        assertTrue(sliceRes.assContent.contains("Dialogue: 1,0:00:00.00,"))
        assertTrue(sliceRes.assContent.contains("\\p1}"))
        assertFalse(sliceRes.assContent.contains("密集弹幕"))

        // 4. Write UTF-8 BOM file & filename generation
        val outName = XmlToAssConverter.buildAssOutputFilename(File("stream.xml"), 75.0, 130.0)
        assertEquals("stream_cut_01m15s-02m10s.ass", outName)
        val outFile = File(temp.root, outName)
        XmlToAssConverter.writeAssFile(outFile, sliceRes.assContent)
        val bytes = outFile.readBytes()
        assertEquals(0xEF.toByte(), bytes[0])
        assertEquals(0xBB.toByte(), bytes[1])
        assertEquals(0xBF.toByte(), bytes[2])
    }

    @Test
    fun sampleRealXmlIfPresentParsesAndAnalyzesCleanly() {
        val samplePath = System.getenv("BILI_SAMPLE_XML").orEmpty()
        if (samplePath.isBlank()) return
        val sample = File(samplePath)
        if (!sample.isFile) return
        val doc = DanmakuXmlReader.parse(sample)
        assertTrue(doc.danmakus.size > 1000)
        assertTrue(doc.imageEmoteCount > 100)
        val report = DanmakuHighlightAnalyzer.analyze(doc)
        assertNotNull(report)
        assertTrue(report.moments.isNotEmpty())
        val ass = XmlToAssConverter.convert(doc, AssConvertOptions(emoteMode = AssEmoteMode.PLACEHOLDER))
        assertTrue(ass.commentCount > 1000)
    }

    @Test
    fun legacyStorageRequestsStageRestoreAndConsumeAssFile() {
        val reqDir = temp.newFolder("req")
        val videoDir = temp.newFolder("video")
        val xmlDir = temp.newFolder("xml")
        val assSrcDir = temp.newFolder("ass")
        val assSrc = File(assSrcDir, "demo_cut_01m00s-02m00s.ass")
        assSrc.writeText("\uFEFF[Script Info]\nTitle: Test\n", Charsets.UTF_8)

        val original = LegacyStorageRequests(reqDir, videoDir, xmlDir)
        assertTrue(original.begin(LegacyStorageRequests.Kind.EXPORT_ASS, assSource = assSrc))
        val pending = requireNotNull(original.pending)
        assertEquals("demo_cut_01m00s-02m00s.ass", pending.assFile?.name)

        val recreated = LegacyStorageRequests(reqDir, videoDir, xmlDir)
        recreated.restore(pending.id, pending.kind.name)
        val restored = requireNotNull(recreated.consume())
        assertEquals(LegacyStorageRequests.Kind.EXPORT_ASS, restored.kind)
        val restoredFile = requireNotNull(restored.assFile)
        assertTrue(restoredFile.isFile)
        assertEquals("demo_cut_01m00s-02m00s.ass", restoredFile.name)
        assertNull(recreated.consume())
    }
}
