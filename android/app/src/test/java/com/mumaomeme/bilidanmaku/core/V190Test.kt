package com.mumaomeme.bilidanmaku.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONObject
import java.io.File

class V190Test {
    @get:Rule val temp = TemporaryFolder()
    private fun line(at: Int, uid: Int, body: String) = """<d p="$at,1,25,1,0,0,,-1" uid="$uid" user="观众$uid">$body</d>"""
    @Test fun crowdBeatsSpam() {
        val doc = DanmakuXmlReader.parse("<i>" + (1..200).joinToString("") { line(10,1,"抽奖") } +
            (1..50).joinToString("") { line(60,it,"哈哈哈哈") } + "</i>")
        for (mode in listOf("standard","singing")) {
            val peak = DanmakuHighlightAnalyzer.analyze(doc,preset=mode).moments.single()
            assertTrue(peak.peakXmlSec > 50)
        }
        val cheer = DanmakuXmlReader.parse("<i>"+line(3,1,"好听")+"</i>").danmakus
        assertTrue(DanmakuHighlightAnalyzer.engagement(cheer,true)>DanmakuHighlightAnalyzer.engagement(cheer,false))
    }

    @Test fun chaptersPersistAndPartition() {
        val w = XmlSessionWriter.openOrResume(temp.root,1,2L,"主播","开场","音乐","",System.currentTimeMillis()-5000)
        val zero = w.meta.recordStartTimeMs
        w.updateMetadata(roomTitle="歌回",chapterMs=zero+1000)
        w.updateMetadata(roomTitle="歌回",chapterMs=zero+1500)
        w.updateMetadata(area="游戏",chapterMs=zero+2000)
        assertEquals(2,SessionMetadata.fromJson(w.meta.toJson(),"test").chapters.size)
        val first = Timeline.read(w.splitSegment(zero+2000,true))
        val second = Timeline.read(w.finalizeSession(zero+4000))
        assertEquals(1.0,Timeline.chapters(first).single().time,.001)
        assertEquals(0.0,Timeline.chapters(second).single().time,.001)
        assertTrue(Timeline.chapters(second).single().title.contains("游戏"))
    }

    @Test fun routesXmlClockAndPreservesLegacy() {
        val xml = temp.newFile("demo.xml")
        val v = temp.newFile("b.mp4")
        val data = JSONObject("""{"schema_version":1,"bookmarks":[{"time_sec":4}]}""")
        assertEquals(4.0,PocketSession.bookmarks(data).single().time,.001)
        data.put("schema_version",2)
        Timeline.install(data,xml,listOf(VideoSpan("a.mp4",10000,20000),VideoSpan(v.name,23000,33000)),0,10000,33000)
        PocketSession.sidecar(xml).writeText(data.toString())
        val saved = Timeline.read(xml)
        assertEquals(2,saved.rows("segments").size)
        assertEquals(23.0,Timeline.route(xml,saved,14.0,21.0,10.0).origin,.001)
        assertEquals(v,Timeline.route(xml,saved,13.0,23.0,10.0).file)
        assertTrue(Timeline.route(xml,saved,9.0,14.0,10.0).warning.contains("缺口"))
        assertTrue(Timeline.route(xml,saved,1.0,10.0,10.0).warning.contains("缺画面"))
    }

    @Test fun searchAllTracks() {
        val files = listOf("a","b").map { temp.newFile("$it.xml").apply {
            writeText("<i>"+line(1,1,"起因")+line(2,2,"笑了")+"""<sc ts="3" user="星" price="10">加油</sc></i>""")
        } }
        val hits = ChatSearch.scan(files,"笑")
        assertEquals(2,hits.size)
        assertEquals("起因",hits.first().before.single().body)
        assertTrue(hits.first().after.single().sc)
        assertEquals(2,ChatSearch.scan(files,"观众2","user").size)
        assertEquals(2,ChatSearch.scan(files,"加油","sc").size)
    }

    @Test fun replayDoesNotRotateXmlAndAlignsEvents() {
        val w = XmlSessionWriter.openOrResume(temp.root,1,2L,"主播","开场","音乐","",System.currentTimeMillis()-1000)
        val zero = w.meta.recordStartTimeMs
        for (n in listOf(50,500,1500,2500)) {
            w.writeEvent(ParsedEvent.Danmaku(zero+n,1,"1","听众","消息$n","id$n"))
        }
        w.updateMetadata(roomTitle="切歌",chapterMs=zero+800)
        w.bookmark(zero+1000)
        val xml = File(temp.root,"replay.xml")
        w.exportReplay(zero+500,zero+2500,xml)
        val doc = DanmakuXmlReader.parse(xml)
        assertEquals(listOf(0.0,1.0),doc.danmakus.map { it.timeSec })
        assertEquals(.3,Timeline.chapters(Timeline.read(xml)).single().time,.001)
        assertEquals(.5,PocketSession.bookmarks(Timeline.read(xml)).single().time,.001)
        assertEquals(4,DanmakuXmlReader.parse(w.finalizeSession(zero+3000)).danmakus.size)
    }

    @Test fun ringEvictsAndPinsLiveTail() {
        val file = temp.newFile("source.flv")
        val ff = runCatching { ProcessBuilder("ffmpeg","-version").start().waitFor() }.getOrNull()
        org.junit.Assume.assumeTrue("FFmpeg required",ff==0)
        fun run(vararg args: String) {
            val proc = ProcessBuilder(listOf("ffmpeg","-v","error","-y")+args).redirectErrorStream(true).start()
            val errors = proc.inputStream.bufferedReader().readText()
            assertEquals(errors,0,proc.waitFor())
            assertEquals("",errors)
        }
        run("-f","lavfi","-i","testsrc2=s=256x144:r=25","-f","lavfi","-i","sine=f=440:r=48000",
            "-t","16","-c:v","libx264","-g","25","-bf","2","-sc_threshold","0","-c:a","aac",file.path)
        val folder = temp.newFolder()
        val ring = ReplayRing(folder,8000)
        file.inputStream().use { ring.consume(it) }
        ring.snapshot().use {
            assertTrue(it.files.size >= 3)
            assertTrue(it.endMs-it.startMs in 7800L..11000L)
            ring.close()
            val mp4 = FlvToMp4Remuxer.merge(it,temp.root,"capture")
            run("-i",mp4.path,"-f","null","-")
            System.getenv("BILI_QA_DIR")?.let { path -> mp4.copyTo(File(path,"replay.mp4"),true) }
        }
        assertFalse(folder.exists())

        // The rolling writer must not invalidate an earlier snapshot as old GOPs expire.
        var pinned: ReplayRing.Lease? = null
        val folder2 = temp.newFolder()
        ReplayRing(folder2,3000).use { live ->
            var received = 0L
            file.inputStream().use { src ->
                live.consume(src) { n ->
                    received += n
                    if (received > file.length()/2 && pinned==null) pinned = live.snapshot()
                }
            }
            requireNotNull(pinned).use { frozen ->
                live.snapshot().use { latest -> assertTrue(latest.startMs>frozen.endMs) }
                run("-i",FlvToMp4Remuxer.merge(frozen,temp.root,"frozen").path,"-f","null","-")
            }
        }
        assertFalse(folder2.exists())
    }

    @Test fun fullLengthWindows() {
        val file = temp.newFile("long.flv")
        val ff = runCatching { ProcessBuilder("ffmpeg","-version").start().waitFor() }.getOrNull()
        org.junit.Assume.assumeTrue("FFmpeg required",ff==0)
        val gen = ProcessBuilder("ffmpeg","-v","error","-y","-f","lavfi","-i","color=s=160x90:r=5",
            "-f","lavfi","-i","anullsrc=r=48000:cl=stereo","-t","326","-c:v","libx264","-g","10","-bf","0",
            "-c:a","aac",file.path).start()
        assertEquals(0,gen.waitFor())
        for (m in listOf(3,5)) {
            val duration = m*60000L
            ReplayRing(temp.newFolder(),duration).use { ring ->
                file.inputStream().use { ring.consume(it) }
                ring.snapshot().use { lease ->
                    assertTrue(lease.endMs-lease.startMs in duration..duration+6050)
                    val video = FlvToMp4Remuxer.merge(lease,temp.root,"capture$m")
                    val check = ProcessBuilder("ffmpeg","-v","error","-i",video.path,"-f","null","-")
                        .redirectErrorStream(true).start()
                    val stderr = check.inputStream.bufferedReader().readText()
                    assertEquals(0,check.waitFor())
                    assertEquals("",stderr)
                    System.getenv("BILI_QA_DIR")?.let { video.copyTo(File(it,"replay$m.mp4"),true) }
                    println("Window $m minutes, "+lease.files.size+" fragments, "+(lease.endMs-lease.startMs)+" ms")
                }
            }
        }
    }

}
