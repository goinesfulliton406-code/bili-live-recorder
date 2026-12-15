package com.mumaomeme.bilidanmaku.core

import org.brotli.dec.BrotliInputStream
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater

sealed class WsPacket {
    data class AuthReply(val code: Int, val raw: JSONObject) : WsPacket()
    data class HeartbeatReply(val popularity: Long) : WsPacket()
    data class Command(val payload: JSONObject) : WsPacket()
}

object Protocol {
    const val HEADER_LEN = 16

    const val OP_HEARTBEAT = 2
    const val OP_HEARTBEAT_REPLY = 3
    const val OP_SEND_MSG_REPLY = 5
    const val OP_AUTH = 7
    const val OP_AUTH_REPLY = 8

    const val PROTO_JSON = 0
    const val PROTO_INT = 1
    const val PROTO_ZLIB = 2
    const val PROTO_BROTLI = 3

    private const val MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024
    private const val MAX_RECURSION_DEPTH = 4

    fun packPacket(body: ByteArray, op: Int, protover: Int = PROTO_INT, seq: Int = 1): ByteArray {
        val packetLen = HEADER_LEN + body.size
        val buf = ByteBuffer.allocate(packetLen).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(packetLen)
        buf.putShort(HEADER_LEN.toShort())
        buf.putShort(protover.toShort())
        buf.putInt(op)
        buf.putInt(seq)
        buf.put(body)
        return buf.array()
    }

    fun buildAuthPacket(
        roomId: Int,
        token: String,
        uid: Long = 0L,
        buvid: String = "",
        protover: Int = PROTO_BROTLI,
    ): ByteArray {
        val payload = JSONObject().apply {
            put("uid", uid)
            put("roomid", roomId)
            put("protover", protover)
            put("platform", "web")
            put("type", 2)
            put("key", token)
            if (buvid.isNotEmpty()) {
                put("buvid", buvid)
            }
        }
        return packPacket(payload.toString().toByteArray(StandardCharsets.UTF_8), OP_AUTH, PROTO_INT, 1)
    }

    fun buildHeartbeatPacket(): ByteArray {
        return packPacket("[object Object]".toByteArray(StandardCharsets.UTF_8), OP_HEARTBEAT, PROTO_INT, 1)
    }

    fun unpackPackets(data: ByteArray, depth: Int = 0): List<WsPacket> {
        if (depth > MAX_RECURSION_DEPTH) return emptyList()
        val packets = mutableListOf<WsPacket>()
        var offset = 0
        val totalLen = data.size
        val headerBuf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)

        while (offset + HEADER_LEN <= totalLen) {
            val packetLen = headerBuf.getInt(offset)
            val headerLen = headerBuf.getShort(offset + 4).toInt() and 0xFFFF
            val protover = headerBuf.getShort(offset + 6).toInt() and 0xFFFF
            val op = headerBuf.getInt(offset + 8)

            if (packetLen < headerLen || headerLen < HEADER_LEN || offset.toLong() + packetLen.toLong() > totalLen.toLong()) {
                break
            }

            val bodyLen = packetLen - headerLen
            val body = ByteArray(bodyLen)
            System.arraycopy(data, offset + headerLen, body, 0, bodyLen)
            offset += packetLen

            when (op) {
                OP_AUTH_REPLY -> {
                    runCatching {
                        val json = JSONObject(String(body, StandardCharsets.UTF_8))
                        packets.add(WsPacket.AuthReply(json.optInt("code", -1), json))
                    }
                }
                OP_HEARTBEAT_REPLY -> {
                    val pop = if (body.size >= 4) {
                        ByteBuffer.wrap(body, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    } else 0L
                    packets.add(WsPacket.HeartbeatReply(pop))
                }
                OP_SEND_MSG_REPLY -> {
                    when (protover) {
                        PROTO_JSON -> {
                            runCatching {
                                packets.add(WsPacket.Command(JSONObject(String(body, StandardCharsets.UTF_8))))
                            }
                        }
                        PROTO_ZLIB -> {
                            val decompressed = runCatching { decompressZlib(body) }.getOrNull()
                            if (decompressed != null) {
                                packets.addAll(unpackPackets(decompressed, depth + 1))
                            }
                        }
                        PROTO_BROTLI -> {
                            val decompressed = runCatching { decompressBrotli(body) }.getOrNull()
                            if (decompressed != null) {
                                packets.addAll(unpackPackets(decompressed, depth + 1))
                            }
                        }
                        else -> {
                            runCatching {
                                packets.add(WsPacket.Command(JSONObject(String(body, StandardCharsets.UTF_8))))
                            }
                        }
                    }
                }
            }
        }
        return packets
    }

    fun decompressZlib(compressed: ByteArray): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    total += count
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw IllegalStateException("Zlib frame exceeds $MAX_DECOMPRESSED_BYTES bytes")
                    }
                    out.write(buf, 0, count)
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    fun decompressBrotli(compressed: ByteArray): ByteArray {
        BrotliInputStream(ByteArrayInputStream(compressed)).use { bis ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val count = bis.read(buf)
                if (count < 0) break
                if (count > 0) {
                    total += count
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw IllegalStateException("Brotli frame exceeds $MAX_DECOMPRESSED_BYTES bytes")
                    }
                    out.write(buf, 0, count)
                }
            }
            return out.toByteArray()
        }
    }
}
