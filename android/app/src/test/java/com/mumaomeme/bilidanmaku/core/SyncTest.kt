package com.mumaomeme.bilidanmaku.core

import java.net.*
import java.security.KeyPairGenerator
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncTest {
    @get:Rule val temp = TemporaryFolder()
    private fun body(id: String) = JSONObject().put("request_id",id).put("computer_name","QA")
        .put("want_rooms",true).put("want_cookie",true).put("client_pub_spki",Base64.getEncoder().encodeToString(
            KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().public.encoded))

    @Test fun decisions() {
        var time = 0L
        val s = PhoneSync("test") { time }
        val r = s.begin(body("abc"))!!
        assertNull(s.begin(body("busy")))
        assertEquals("202 Accepted",s.poll("abc").first)
        s.decide(r,null)
        assertEquals("403 Forbidden",s.poll("abc").first)
        val a = s.begin(body("xyz"))!!
        s.decide(r,JSONObject())
        assertTrue(s.pending(a))
        s.decide(a,JSONObject())
        assertEquals("200 OK",s.poll("xyz").first)
        assertEquals("404 Not Found",s.poll("xyz").first)
        assertNull(s.begin(body("xyz")))
        val late = s.begin(body("late"))!!
        time = 90000
        s.decide(late,JSONObject())
        assertEquals("410 Gone",s.poll("late").first)
    }

    @Test fun lanAuthAndSingleShare() {
        val loop = InetAddress.getByName("127.0.0.1")
        for (single in listOf(null,"one.xml")) {
            var calls = 0
            PhoneLibraryServer(temp.root,temp.root,temp.root,loop,loop,singleXml=single,
                prompt={ s,r -> s.decide(r,null) },handoff={ calls++; it == 42 }).start().use { srv ->
                fun http(path: String, json: String? = null, token: String = srv.token): Int {
                    val conn = URL("http://127.0.0.1:${srv.port}$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
                    conn.setRequestProperty("Authorization","Bearer $token")
                    if (json != null) {
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type","application/json")
                        conn.outputStream.use { it.write(json.toByteArray()) }
                    }
                    return try { conn.responseCode } finally { conn.disconnect() }
                }
                val data = body("lan").toString()
                assertEquals(403,http("/sync/request",data,"bad"))
                assertEquals(405,http("/status","{}"))
                assertEquals(if (single==null) 202 else 403,http("/sync/request",data))
                assertEquals(if (single==null) 200 else 403,http("/control/handoff","""{"room_id":42}"""))
                assertEquals(if (single==null) 1 else 0,calls)
                if (single==null) {
                    assertEquals(403,http("/sync/bundle/lan"))
                    assertEquals(413,http("/sync/request"," ".repeat(8193)))
                    assertEquals(400,http("/sync/request","{}junk"))
                }
            }
        }
    }
}

object SyncInterop {
    @JvmStatic fun main(args: Array<String>) {
        val request = JSONObject(readLine()!!)
        val key = SyncCrypto.parse(request.getString("client_pub_spki"))
        println(SyncCrypto.encrypt(key,request.getString("salt"),request.getString("request_id"),
            JSONObject().put("rooms",org.json.JSONArray()).put("cookie","fixture").put("name","跨端")))
    }
}

/** Loopback-only JVM fixture. No Android store or credentials are accessed. */
object SyncBridge {
    @JvmStatic fun main(args: Array<String>) {
        val root = java.io.File(args[0])
        val pc = Computer.parse(readLine()!!, true)
        require(pc.ip.isLoopbackAddress)
        pc.connect(root, root, root, "QA", prompt = { sync, request ->
            sync.decide(request,if (request.rooms) JSONObject().put("rooms",org.json.JSONArray()
                .put(JSONObject().put("room_id",42))).put("cookie","") else null)
        }, handoff = { it==42 }) {}.use { srv ->
            val until = System.nanoTime()+20_000_000_000L
            while (!srv.stopped && System.nanoTime()<until) Thread.sleep(10)
        }
    }
}
