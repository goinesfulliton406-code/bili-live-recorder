package com.mumaomeme.bilidanmaku.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PocketTest {
    @get:Rule val temp = TemporaryFolder()
    private fun writer() = XmlSessionWriter.openOrResume(temp.root, 1, 2L, "主播", "标题", "", "", System.currentTimeMillis() - 60000)
    private fun session(xml: File) = JSONObject(PocketSession.sidecar(xml).readText())

    @Test fun marksPartitionAtExactCutAndSurviveJournal() {
        val w = writer()
        val now = w.meta.recordStartTimeMs
        assertTrue(w.bookmark(now + 1000))
        assertFalse(w.bookmark(now + 3999))
        assertTrue(w.bookmark(now + 4000))
        val part = session(w.splitSegment(now + 4000, true))
        assertEquals(1, part.getInt("segment_index"))
        assertEquals(1.0, PocketSession.bookmarks(part).single().time, 0.001)
        assertFalse(w.bookmark(now + 5000))
        val second = session(w.finalizeSession(now + 6000))
        assertEquals(0.0, PocketSession.bookmarks(second).single().time, 0.001)
        assertEquals(2, second.getInt("segment_index"))
        assertTrue(second.has("super_chats") && second.has("highlights"))
    }

    @Test fun markAdjustmentSurvivesReanalysisAndExport() {
        val w = writer()
        val now = w.meta.recordStartTimeMs
        w.bookmark(now + 2500)
        val xml = w.finalizeSession(now + 8000)
        val point = ClipPoint(2.5,1.75,7.25,"笑出声")
        PocketSession.updateMark(xml,point)
        val doc = DanmakuXmlReader.parse(xml)
        assertEquals(point,PocketSession.refresh(xml,doc,DanmakuHighlightAnalyzer.analyze(doc)).single())
        assertEquals("session.json",PocketSession.exportJson(xml,temp.newFolder()).name)
        assertTrue(PocketSession.delete(xml))
        assertFalse(PocketSession.sidecar(xml).exists())
    }

    @Test fun durableMarksRecoverWithoutFinalization() {
        val w = writer()
        w.bookmark(w.meta.recordStartTimeMs + 1300)
        val recovered = XmlSessionWriter.recoverOrphanedSessions(temp.root).single()
        assertEquals(1.3, PocketSession.bookmarks(session(recovered)).single().time, .001)
    }

    @Test fun cutXmlAssUseActualOrigin() {
        val doc = DanmakuXmlReader.parse("""<i><d p="1.999,1,25,1,0,0,,-1">旧</d>
            <d p="2.125,1,25,1,0,0,,-1">A&amp;B</d>
            <sc ts="2.500" price="10" user="A">好</sc><sc ts="3.000" price="10">尾</sc></i>""")
        val file = temp.newFile()
        ClipXml.write(doc, file, 2.0, 3.0)
        val clipped = DanmakuXmlReader.parse(file)
        assertEquals(.125, clipped.danmakus.single().timeSec, .0001)
        assertEquals("A&B", clipped.danmakus.single().body)
        assertEquals(.5, clipped.superChats.single().timeSec, .0001)
        val ass = XmlToAssConverter.convert(clipped)
        assertTrue(ass.assContent.contains("0:00:00.50"))
        assertEquals(2, ass.eventCount)
    }

    @Test fun recapUsesVideoClockAndFixedGrid() {
        val doc = DanmakuXmlReader.parse("""<i><d p="9.1,1,25,1,0,0,,-1">哈哈哈哈</d></i>""")
        val model = RecapData.build(doc, DanmakuHighlightAnalyzer.analyze(doc), listOf(ClipPoint.mark(3.0, "收藏")))
        assertEquals(1080, RecapData.WIDTH)
        assertEquals(992, RecapData.CARD_WIDTH)
        assertEquals(92, model.bins.size)
        assertEquals(1, model.bins.sum())
        assertEquals(12, model.rate)
        assertEquals(1, model.highlights.size)
        assertEquals("收藏", model.marks.single().title)
        assertTrue(model.words.size <= 10)
    }

    @Test fun commentAndWindow() {
        val mark = ClipPoint.mark(5730.0, "哈哈哈哈 / 不疼")
        assertEquals("01:35:30 哈哈哈哈 / 不疼", mark.comment)
        assertEquals(5685.0, mark.start, 0.0)
        assertEquals(5745.0, mark.end, 0.0)
        assertEquals(0.0, ClipPoint.mark(2.0, "").start, 0.0)
    }

    @Test fun lateVideoPublicationDoesNotReplaceAdjustedMarks() {
        val w = writer()
        val now = w.meta.recordStartTimeMs
        w.bookmark(now + 3100)
        val xml = w.finalizeSession(now + 8000)
        assertEquals("",session(xml).getString("video_file"))
        val video = temp.newFile(xml.nameWithoutExtension + "_p01.flv")
        PocketSession.refreshVideo(xml)
        assertEquals(video.name,session(xml).getString("video_file"))
        assertEquals(3.1,PocketSession.bookmarks(session(xml)).single().time,.001)
    }

    @Test fun sessionRefreshAndSiblingMatch() {
        val xml = temp.newFile("room.xml")
        xml.writeText("<i></i>")
        temp.newFile("room_p01.mp4")
        val doc = DanmakuXmlReader.parse(xml)
        PocketSession.refresh(xml, doc, DanmakuHighlightAnalyzer.analyze(doc))
        assertEquals("room_p01.mp4", session(xml).getString("video_file"))
        assertEquals("room.xml", session(xml).getString("xml_file"))
        assertEquals(2, session(xml).getInt("schema_version"))
    }
}
