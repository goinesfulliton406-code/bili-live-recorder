package com.mumaomeme.bilidanmaku.core

import java.io.*

/** Each connection owns one clock. A lease pins only complete tags, including the live tail. */
internal class ReplayRing(private val dir: File, private val windowMs: Long,
                          private val byteLimit: Long = 300L * 1024 * 1024) : Closeable {
    private class Part(val file: File, val start: Long) {
        var refs = 0
        var retired = false
        var size = 0L
        fun release() { if (retired && refs == 0) file.delete() }
    }
    class Lease(val files: List<Pair<File, Long>>, val startMs: Long, val endMs: Long,
                private val drop: () -> Unit) : Closeable {
        private var closed = false
        @Synchronized override fun close() { if (!closed) { closed = true; drop() } }
    }
    private val parts = java.util.ArrayDeque<Part>()
    private var out: OutputStream? = null
    private var end = 0L
    private var total = 0L
    private var closed = false
    private fun retire() {
        val p = parts.removeFirst()
        total -= p.size
        p.retired = true
        p.release()
    }
    @Synchronized override fun close() {
        closed = true
        try { out?.close() } finally {
            while (parts.isNotEmpty()) retire()
            dir.delete()
        }
    }

    @Synchronized fun snapshot(): Lease {
        check(!closed && parts.isNotEmpty()) { "等待首个关键帧" }
        out?.flush()
        val pinned = parts.toList()
        pinned.forEach { it.refs++ }
        return Lease(pinned.map { it.file to it.size },pinned.first().start,end) {
            synchronized(this) {
                pinned.forEach { it.refs--; it.release() }
                if (closed) dir.delete()
            }
        }
    }

    private fun idr(tag: ByteArray, config: ByteArray, enhanced: Boolean, packet: Int): Boolean {
        val hevc = if (enhanced) tag[12].toInt() == 104 else (tag[11].toInt() and 15) == 12
        val at = 16 + if (hevc) 21 else 4
        if (at >= config.size-4) return false
        val width = 1 + (config[at].toInt() and 3)
        var p = if (enhanced && packet == 1) 19 else 16
        while (p+width < tag.size-4) {
            var n = 0
            repeat(width) { n = n*256 + (tag[p++].toInt() and 255) }
            if (n !in 1..(tag.size-4-p)) return false
            val type = tag[p].toInt()
            if (if (hevc) ((type ushr 1) and 63) in 16..21 else (type and 31) == 5) return true
            p += n
        }
        return false
    }

    fun consume(stream: InputStream, tick: (Long) -> Unit = {}) {
        val input = DataInputStream(stream.buffered(65536))
        val header = ByteArray(13)
        input.readFully(header)
        require(String(header,0,3,Charsets.US_ASCII)=="FLV" && header[8].toInt()==9)
        check(dir.isDirectory || dir.mkdirs())
        var avc: ByteArray? = null
        var aac: ByteArray? = null
        var first = -1L
        var wall = 0L
        val h = ByteArray(11)
        while (true) {
            val type = input.read()
            if (type < 0) return
            h[0] = type.toByte()
            input.readFully(h,1,10)
            fun u(i: Int) = h[i].toInt() and 255
            val size = (u(1) shl 16) + (u(2) shl 8) + u(3)
            val dts = (u(7).toLong() shl 24) + (u(4) shl 16) + (u(5) shl 8) + u(6)
            val tag = h.copyOf(15+size)
            input.readFully(tag,11,size+4)
            require(java.nio.ByteBuffer.wrap(tag,11+size,4).int == size+11)
            tick(tag.size.toLong())
            if (size < 2 || (type != 9 && type != 8)) continue
            val flags = tag[11].toInt() and 255
            val enhanced = type == 9 && flags >= 128
            val packet = if (enhanced) flags and 15 else tag[12].toInt()
            if (packet == 0) {
                require(size <= 65536)
                val previous = if (type == 9) avc else aac
                if (previous != null && !previous.copyOfRange(11,previous.size).contentEquals(tag.copyOfRange(11,tag.size)))
                    throw IOException("编码参数变化，重新开始缓存")
                if (type == 9) avc = tag else aac = tag
                if (previous != null) continue
            } else if (packet != 1 && ! (enhanced && packet == 3)) continue
            if (first < 0 && packet != 0) { first = dts; wall = System.currentTimeMillis() }
            val ms = wall + dts-first
            val key = type == 9 && packet != 0 && ((flags ushr 4) and 7)==1 && avc != null &&
                idr(tag,avc,enhanced,packet)
            synchronized(this) {
                if (closed) return
                if (key && (parts.isEmpty() || ms-parts.last.start >= minOf(6000L,windowMs/3))) {
                    out?.close()
                    val part = Part(File.createTempFile("gop", ".flv", dir),ms)
                    parts.add(part)
                    out = part.file.outputStream().buffered(65536)
                    for (bytes in listOfNotNull(header,avc,aac)) {
                        out!!.write(bytes)
                        part.size += bytes.size
                        total += bytes.size
                    }
                }
                if (parts.isNotEmpty()) {
                    out!!.write(tag)
                    total += tag.size
                    parts.last.size += tag.size
                    if (packet != 0) end = maxOf(end,ms+1)
                    while (parts.size>1 && (parts.elementAt(1).start <= end-windowMs || total > byteLimit)) retire()
                    check(total <= byteLimit) { "关键帧间隔过长，重置缓存" }
                }
            }
        }
    }
}
