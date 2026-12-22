package com.mumaomeme.bilidanmaku.core

import java.io.*
import java.net.*
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.mumaomeme.bilidanmaku.ui.ScanDecoder

class LibraryTest {
    @get:Rule val temp = TemporaryFolder()
    private val loop = InetAddress.getByName("127.0.0.1")

    @Test fun pairingFailuresHaveDistinctGuidance() {
        val peer = InetAddress.getByName("192.168.0.8")
        checkLocalInterface(peer, peer)
        val vpn = assertThrows(PairingFailure::class.java) {
            checkLocalInterface(InetAddress.getByName("198.18.0.1"), peer)
        }
        assertEquals("检测到手机正在使用 VPN 或代理，请先关闭后重试", connectionMessage(vpn))
        for (version in listOf("1.0", "1.1")) {
            checkPairingResponse("HTTP/$version 200 ")
            val denied = assertThrows(PairingFailure::class.java) { checkPairingResponse("HTTP/$version 403 ") }
            assertEquals("配对码错误或已失效，请重新扫码", connectionMessage(denied))
        }
        val other = assertThrows(IOException::class.java) { checkPairingResponse("HTTP/1.1 500 ") }
        for (error in listOf(other, SocketTimeoutException(), ConnectException(), IllegalArgumentException()))
            assertEquals("连接失败，请确认同一 Wi-Fi 和电脑防火墙设置", connectionMessage(error))
    }

    @Test fun strictCodeAndLan() {
        val valid = "bili-connect://192.168.1.5:49153?code=000123"
        assertEquals("000123",Computer.parse(valid).code)
        for (bad in listOf("127.0.0.1","198.18.1.1","8.8.8.8","010.0.0.1","10.1","localhost","10.0.0.1@8.8.8.8")) {
            assertThrows(IllegalArgumentException::class.java) { Computer.parse(valid.replace("192.168.1.5",bad)) }
        }
        for (bad in listOf(valid+"0",valid+"#x",valid.replace("49153","8011"),valid.replace("49153","65536")))
            assertThrows(IllegalArgumentException::class.java) { Computer.parse(bad) }
    }

    @Test fun lazyLibraryAndTransfer() {
        val out = temp.newFolder("output")
        val vid = temp.newFolder("video")
        val clips = temp.newFolder("pocket","片段_1")
        File(clips,"片段_01.xml").writeText("<i/>")
        File(clips,"片段_01.ass").writeText("ass")
        File(out,"live.xml").writeText("<i><metadata/></i>")
        File(out,"another.xml").writeText("<i/>")
        File(out,"live.session.json").writeText("""{"schema_version":2,"segments":[{"video_file":"part.flv"}],
            "user_name":"主播","duration_sec":90.5,"danmaku_count":270,"super_chats":[{}]}""")
        File(temp.newFolder("recap"),"live.png").writeBytes(byteArrayOf(1))
        File(out,"cookie.txt").writeText("private")
        val file = File(vid,"part.mp4").apply { writeBytes(ByteArray(700000) { it.toByte() }) }
        RandomAccessFile(File(vid,"large.flv"),"rw").use { it.setLength(4_300_000_000L) }
        val index = PhoneIndex(out, vid, temp.root)
        assertEquals(setOf("live.xml", "live.session.json", "part.mp4"),
            index.scan("live.xml").map { it.file.name }.toSet())
        assertTrue(index.scan("../live.xml").isEmpty())
        assertTrue(index.scan("gone.xml").isEmpty())
        val srv = PhoneLibraryServer(out,vid,temp.root,loop,loop,status = {
            LibraryStatus("Demo", 100, 20, listOf(LibraryStatus.Room(45, "主播", "音乐", true)), 2, true, "昵称")
        }).start()
        fun get(path: String, token: String = srv.token, range: String?=null): Pair<Int,ByteArray> {
            val http = URL("http://127.0.0.1:"+srv.port+path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            http.readTimeout = 4000
            http.setRequestProperty("Authorization","Bearer $token")
            if (range!=null) http.setRequestProperty("Range",range)
            return try {
                http.responseCode to if (http.responseCode>=400) byteArrayOf() else http.inputStream.use { it.readBytes() }
            } finally { http.disconnect() }
        }
        srv.use {
            assertEquals(403,get("/library","wrong").first)
            assertEquals(403,get("/status","wrong").first)
            assertEquals(403,get("/thumb/unknown","wrong").first)
            assertEquals(404,get("/thumb/" + "0".repeat(24)).first)
            val status = JSONObject(String(get("/status").second))
            assertEquals(3, status.getInt("protocol_version"))
            assertEquals("Demo", status.getString("device"))
            assertEquals(80, status.getInt("storage_used_bytes"))
            assertEquals(2, status.getInt("configured_rooms_count"))
            assertTrue(status.getBoolean("has_cookie"))
            assertEquals("昵称", status.getString("cookie_user"))
            assertTrue(status.rows("recording_rooms").single().getBoolean("live"))
            assertFalse(status.has("cookies"))
            val full = JSONObject(String(get("/index").second)).rows("files")
            val recap = full.single { it.getString("kind") == "recap" }
            assertTrue(recap.getBoolean("has_thumb"))
            assertEquals("png", recap.getString("ext"))
            assertEquals("主播", recap.getString("streamer"))
            assertEquals(90.5, recap.getDouble("duration_sec"), 0.0)
            assertEquals(270, recap.getInt("danmaku_count"))
            assertEquals(1, recap.getInt("sc_count"))
            assertTrue(full.single { it.getString("name") == "another.xml" }.isNull("duration_sec"))
            assertEquals(404,get("/file/%2e%2e%2fcookie.txt").first)
            val begin = System.nanoTime()
            val rows = JSONObject(String(get("/library").second)).rows("files")
            val ms = (System.nanoTime()-begin)/1000000
            println("4.3 GB library: $ms ms")
            assertTrue(ms<2000)
            assertFalse(rows.any { it.getString("kind") == "recap" })
            assertEquals(3,rows.count { it.getString("kind")=="session" })
            assertEquals(2,rows.count { it.getString("kind")=="clip" })
            assertFalse(rows.any { it.has("sha256") || it.getString("name")=="cookie.txt" })
            assertTrue(rows.any { it.getLong("size")==4_300_000_000L })
            val item = rows.single { it.getString("name")==file.name }
            assertEquals("live",item.getString("group_title"))
            val session = rows.single { it.getString("kind")=="session" && it.getString("group_title")=="live" }
            val data = JSONObject(String(get("/file/"+session.getString("id")).second))
            assertEquals("part.mp4",data.getString("video_file"))
            val id = item.getString("id")
            val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            val prefix = get("/file/$id",range="bytes=0-34")
            val rest = get("/file/$id",range="bytes=35-")
            assertEquals(206,rest.first)
            assertArrayEquals(file.readBytes(),prefix.second+rest.second)
            assertEquals(sha,JSONObject(String(get("/hash/$id").second)).getString("sha256"))
            assertEquals(416,get("/file/$id",range="bytes=999999-").first)
            assertArrayEquals(file.readBytes(),get("/file/$id").second)
            assertEquals(sha,JSONObject(String(get("/hash/$id").second)).getString("sha256"))
            file.appendText("changed")
            assertEquals(409,get("/hash/$id").first)
            assertEquals(200,get("/disconnect").first)
            repeat(50) { if (!srv.stopped) Thread.sleep(10) }
            assertTrue(srv.stopped)
        }
        ServerSocket(srv.port,1,loop).close()
    }

    @Test fun scopedShareListsOnlySelectedSessionAndItsVideo() {
        val output = temp.newFolder("sessions")
        val video = temp.newFolder("recordings")
        for (stem in listOf("first", "second")) {
            File(output, "$stem.xml").writeText("<i/>")
            File(video, "$stem.mp4").writeText(stem)
        }
        PhoneLibraryServer(output, video, temp.root, loop, loop, singleXml = "first.xml").start().use { server ->
            fun get(path: String): HttpURLConnection =
                (URL("http://127.0.0.1:" + server.port + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                    readTimeout = 4000
                    setRequestProperty("Authorization", "Bearer " + server.token)
                }
            val manifest = get("/library").inputStream.bufferedReader().use { JSONObject(it.readText()) }
            assertEquals(setOf("first.xml", "session.json", "first.mp4"),
                manifest.rows("files").map { it.getString("name") }.toSet())
            val other = PhoneIndex(output, video, temp.root).scan().single { it.file.name == "second.mp4" }
            val response = get("/file/" + other.id)
            try { assertEquals(404, response.responseCode) } finally { response.disconnect() }
        }
    }

    @Test fun idleTimeout() {
        PhoneLibraryServer(temp.root,temp.root,temp.root,loop,loop,60).start().use {
            Thread.sleep(250)
            assertTrue(it.stopped)
        }
    }
}

/** JVM fixture used by desktop/tests/test_library.py. Accept the rendered QR pixels. */
object LibraryBridge {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0])
        val side = args[1].toInt()
        val link = requireNotNull(ScanDecoder.decode(File(root,"scan.y").readBytes(),side,side,side))
        Computer.parse(link,true).connect(File(root,"output"),File(root,"video"),root,"HUAWEI Mate 60 Pro") {}.use {
            val until = System.nanoTime()+30_000_000_000L
            while (!it.stopped && System.nanoTime()<until) Thread.sleep(15)
            check(it.stopped)
        }
    }
}
