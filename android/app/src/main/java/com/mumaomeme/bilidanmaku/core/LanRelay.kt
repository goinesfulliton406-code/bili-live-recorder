package com.mumaomeme.bilidanmaku.core

import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONObject
import org.json.JSONArray

private fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
private fun key(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).hex().take(24)

class Computer private constructor(val ip: InetAddress, val port: Int, val code: String) {
    companion object {
        fun parse(link: String, testLoopback: Boolean = false): Computer {
            val match = requireNotNull(Regex("""bili-connect://([0-9.]{7,15}):([0-9]{1,5})\?code=([0-9]{6})""").matchEntire(link))
            val (host,p,c) = match.destructured
            val parts = host.split('.')
            require(parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString()==it })
            val ip = InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
            require(ip.isSiteLocalAddress || testLoopback && ip.isLoopbackAddress)
            require(p.toInt() in 1024..65535 && p.toInt()!=8011)
            return Computer(ip,p.toInt(),c)
        }
    }

    // Direct TCP also selects the correct local interface on multi-homed phones.
    fun connect(output: File, video: File, cache: File, device: String, singleXml: String? = null, onClose: () -> Unit): PhoneLibraryServer {
        Socket(Proxy.NO_PROXY).use { socket ->
            socket.soTimeout = 6000
            socket.connect(InetSocketAddress(ip,port),5000)
            val local = socket.localAddress
            require(local.isSiteLocalAddress || ip.isLoopbackAddress)
            val server = PhoneLibraryServer(output,video,cache,local,ip,singleXml=singleXml,onClose=onClose).start()
            try {
                val body = JSONObject().put("code",code).put("ip",local.hostAddress)
                    .put("port",server.port).put("token",server.token).put("device",device.take(80)).toString().toByteArray()
                socket.getOutputStream().apply {
                    write(("POST /handshake HTTP/1.1\r\nHost: "+ip.hostAddress+":"+port+
                        "\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: "+body.size+"\r\n\r\n").toByteArray())
                    write(body)
                    flush()
                }
                val line = socket.getInputStream().readNBytesCompat(13)
                require(line.startsWith("HTTP/1.1 200 ") || line.startsWith("HTTP/1.0 200 ")) { "配对码错误或已失效" }
                return server
            } catch (e: Exception) {
                server.close()
                throw e
            }
        }
    }

    private fun InputStream.readNBytesCompat(n: Int): String {
        val buf = ByteArray(n)
        DataInputStream(this).readFully(buf)
        return String(buf,Charsets.US_ASCII)
    }
}

internal class PhoneIndex(private val output: File, private val video: File, private val cache: File) {
    data class Item(val file: File, val group: String, val title: String, val kind: String,
                    val session: (() -> ByteArray)? = null) {
        val size = file.length()
        val modified = file.lastModified()
        val id = key("$group/$kind/"+file.name+"/$size/$modified")
        fun unchanged() = file.isFile && file.canonicalFile == file.absoluteFile &&
            file.length()==size && file.lastModified()==modified
        fun json() = JSONObject().put("id",id).put("group_key",group).put("group_title",title)
            .put("name",if (session==null) file.name else "session.json").put("kind",kind)
            .put("size",if (session==null) size else 0L).put("modified_ms",modified)
    }

    private fun children(dir: File) = dir.canonicalFile.listFiles().orEmpty()
        .filter { it.canonicalFile == it.absoluteFile && !it.name.startsWith('.') }
    private fun media(dir: File) = children(dir).filter { it.isFile && it.extension.lowercase() in setOf("mp4","flv","xml","ass") }
    private fun stem(file: File) = file.nameWithoutExtension.replace(Regex("""_p\d+$"""),"")
    private fun identity(f: File) = Regex("""_\d+_\d{8}-\d{6}""").find(f.name)?.value ?: stem(f)

    fun scan(singleXml: String? = null): List<Item> {
        val result = mutableListOf<Item>()
        val originals = media(output)
        val videos = (media(video)+originals).filter { it.extension.lowercase() in setOf("mp4","flv") }
        val byStem = videos.groupBy(::identity)
        val byName = videos.sortedBy { it.extension.equals("mp4",true) }.associateBy { it.nameWithoutExtension }
        val mediaByStem = (originals+videos).distinct().groupBy { it.nameWithoutExtension }
        val used = mutableSetOf<File>()
        val subtitles = (originals + media(File(cache,"ass"))).filter { it.extension.equals("ass",true) }
            .distinctBy { it.name }.associateBy { it.nameWithoutExtension }
        fun addXml(xml: File, origin: String, clips: List<File>? = null) {
            val title = xml.nameWithoutExtension
            val group = key("$origin/$title")
            val side = listOf(PocketSession.sidecar(xml),File(xml.parentFile,"session.json")).firstOrNull {
                it.isFile && it.absoluteFile==it.canonicalFile && it.length() <= 16*1024*1024 &&
                    (it.name!="session.json" || runCatching { JSONObject(it.readText()).optString("xml_file")==xml.name }.getOrDefault(false))
            }
            val meta = side?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
            val parts = meta?.rows("segments").orEmpty()
            fun resolve(name: String) = byName[name.substringBeforeLast('.')]
            val explicit = (parts.map { it.optString("video_file") } + meta?.optString("video_file").orEmpty())
                .mapNotNull(::resolve).distinct()
            val linked = clips?.filter { it.extension.lowercase() in setOf("mp4","flv") }
                ?: if (parts.isNotEmpty() && explicit.isNotEmpty()) explicit else {
                    val candidates = byStem[identity(xml)].orEmpty()
                    val samePart = candidates.filter { it.nameWithoutExtension==title }
                    (explicit + if (title!=stem(xml) && samePart.isNotEmpty()) samePart else candidates).distinct()
                }
            used.addAll(linked)
            val ass = if (clips!=null) clips.firstOrNull { it.extension.equals("ass",true) } else subtitles[title]
            if (ass!=null) used.add(ass)
            result += Item(side ?: xml,group,title,"session") {
                val obj = meta ?: PocketSession.forDownload(xml)
                obj.put("xml_file",xml.name).put("video_file",linked.firstOrNull()?.name.orEmpty())
                for (part in parts) resolve(part.optString("video_file"))?.let { part.put("video_file",it.name) }
                obj.toString().toByteArray()
            }
            for (f in listOfNotNull(xml,ass)+linked) {
                val kind = when {
                    clips!=null -> "clip"
                    f==xml -> "xml"
                    f==ass -> "ass"
                    else -> "video"
                }
                result += Item(f,group,title,kind)
            }
        }
        for (xml in originals.filter { it.extension.equals("xml",true) }) {
            if (singleXml != null && xml.name != singleXml) continue
            val bundle = if (xml.name.startsWith("片段_") || xml.name.startsWith("回溯_"))
                mediaByStem[xml.nameWithoutExtension] else null
            addXml(xml,"output",bundle)
        }
        if (singleXml != null) return result
        for (root in listOf(File(cache,"pocket"),output,File(output,"clips"))) {
            for (dir in children(root).filter { it.isDirectory && it.name.startsWith("片段_") }) {
                val bundle = media(dir)
                for (xml in bundle.filter { it.extension.equals("xml",true) })
                    addXml(xml,dir.path,bundle.filter { it.nameWithoutExtension==xml.nameWithoutExtension })
                for (f in bundle.filter { it !in used && !it.extension.equals("xml",true) })
                    result += Item(f,key(dir.path),dir.name,"clip")
            }
        }
        for (f in videos + subtitles.values) if (f !in used) {
            result += Item(f,key("single/"+stem(f)),stem(f),if (f.extension.equals("ass",true)) "ass" else "video")
        }
        return result.groupBy { it.group }.values.sortedByDescending { rows -> rows.maxOf { it.modified } }.flatten()
    }
}

class PhoneLibraryServer(output: File, video: File, cache: File, local: InetAddress, private val peer: InetAddress,
                         private val idleMs: Long = 1800000, private val singleXml: String? = null,
                         private val onClose: () -> Unit = {}) : Closeable {
    private val index = PhoneIndex(output,video,cache)
    private val server = ServerSocket(0,6,local)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val closed = AtomicBoolean()
    private val transferLock = Any()
    val port = server.localPort
    val token = ByteArray(32).also(SecureRandom()::nextBytes).hex()
    val stopped get() = closed.get()
    @Volatile private var last = now()
    private var items = emptyMap<String,PhoneIndex.Item>()
    private val hashes = mutableMapOf<String,String>()
    private fun now() = System.nanoTime()/1000000L

    fun start(): PhoneLibraryServer {
        thread(isDaemon=true,name="library-idle") {
            while (!stopped) {
                if (now()-last >= idleMs) { close(); break }
                Thread.sleep(minOf(500L,idleMs))
            }
        }
        thread(isDaemon=true,name="library-listen") {
            try {
                while (!stopped) {
                    val socket = server.accept()
                    if (socket.inetAddress!=peer || clients.size>=5) { socket.close(); continue }
                    clients.add(socket)
                    thread(isDaemon=true,name="library-request") {
                        try { socket.use { if (!stopped) serve(it) } }
                        catch (_: Exception) { /* Interrupted transfer. The receiver retains its prefix. */ }
                        finally { clients.remove(socket) }
                    }
                }
            } catch (_: IOException) { close() }
        }
        return this
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().buffered()
        var budget = 8192
        fun line(): String {
            val text = StringBuilder()
            while (--budget>0) when (val ch = input.read()) {
                -1 -> throw EOFException()
                10 -> return text.toString().trimEnd('\r')
                else -> text.append(ch.toChar())
            }
            throw IOException()
        }
        val request = line().split(' ')
        val headers = mutableMapOf<String,String>()
        while (true) {
            val h = line()
            if (h.isEmpty()) break
            headers[h.substringBefore(':').lowercase()] = h.substringAfter(':').trim()
        }
        val out = socket.getOutputStream()
        fun head(status: String, length: Long, extra: String = "") {
            out.write(("HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n"+
                "Content-Length: $length\r\n$extra\r\n").toByteArray())
        }
        fun reply(status: String, json: JSONObject? = null) {
            val body = json?.toString()?.toByteArray() ?: byteArrayOf()
            head(status,body.size.toLong(),"Content-Type: application/json\r\n")
            out.write(body)
        }
        if (request.size!=3 || request[0]!="GET") return reply("400 Bad Request")
        if (headers["authorization"]!="Bearer $token") return reply("403 Forbidden")
        val path = request[1]
        if (path=="/disconnect") {
            reply("200 OK")
            out.flush()
            return close()
        }
        if (path=="/ping") return reply("200 OK")
        synchronized(transferLock) {
            if (stopped) return
            if (path=="/library") {
                last = now()
                items = index.scan(singleXml).associateBy { it.id }
                hashes.keys.retainAll(items.keys)
                return reply("200 OK",JSONObject().put("files",JSONArray(items.values.map { it.json() })))
            }
            val match = Regex("/(file|hash)/([a-f0-9]{24})").matchEntire(path) ?: return reply("404 Not Found")
            val (op,id) = match.destructured
            val item = items[id] ?: return reply("404 Not Found")
            if (!item.unchanged()) return reply("409 Changed")
            last = now()
            fun hashReply() = reply("200 OK",JSONObject().put("sha256",hashes.getValue(id)))
            if (op=="hash" && id in hashes) return hashReply()
            if (item.session!=null) {
                if (op=="hash") return reply("409 Download First")
                val bytes = item.session.invoke()
                hashes[id] = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
                head("200 OK",bytes.size.toLong())
                return out.write(bytes)
            }
            val length = item.size
            val range = headers["range"]
            var start = 0L
            var end = length-1
            if (range!=null) {
                val parts = Regex("bytes=([0-9]+)-([0-9]*)").matchEntire(range) ?: return reply("416 Invalid Range")
                start = parts.groupValues[1].toLongOrNull() ?: -1
                end = minOf(end,parts.groupValues[2].toLongOrNull() ?: end)
                if (start !in 0..end || op!="file") return reply("416 Invalid Range")
            }
            if (op=="file") {
                val extra = if (range==null) "" else "Content-Range: bytes $start-$end/$length\r\n"
                head(if (range==null) "200 OK" else "206 Partial Content",end-start+1,"Accept-Ranges: bytes\r\n$extra")
            }
            // A range digest is never advertised as a whole-file digest. Only a resume
            // without a cached full digest needs a separate pass over that one file.
            val digest = MessageDigest.getInstance("SHA-256")
            RandomAccessFile(item.file,"r").use { file ->
                file.seek(start)
                val buf = ByteArray(256*1024)
                var remaining = end-start+1
                while (remaining>0 && !stopped) {
                    val n = file.read(buf,0,minOf(buf.size.toLong(),remaining).toInt())
                    if (n<=0) throw EOFException()
                    digest.update(buf,0,n)
                    if (op=="file") out.write(buf,0,n)
                    remaining -= n
                    last = now()
                }
                if (remaining!=0L || !item.unchanged()) return
            }
            if (start==0L && end==length-1) hashes[id] = digest.digest().hex()
            if (op=="hash") hashReply()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
        onClose()
    }
}
