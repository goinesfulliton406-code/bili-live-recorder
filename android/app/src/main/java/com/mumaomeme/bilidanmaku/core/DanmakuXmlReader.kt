package com.mumaomeme.bilidanmaku.core

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

data class XmlDanmakuMetadata(
    val userName: String = "",
    val roomId: Int = 0,
    val roomTitle: String = "",
    val area: String = "",
    val parentArea: String = "",
    val liveStartTimeRaw: String = "",
    val recordStartTimeRaw: String = "",
    val liveEndTimeRaw: String = "",
    val recorder: String = "",
    val liveStartMs: Long? = null,
    val recordStartMs: Long? = null,
    val liveEndMs: Long? = null,
) {
    val autoRecordOffsetSec: Double
        get() {
            val live = liveStartMs ?: return 0.0
            val rec = recordStartMs ?: return 0.0
            return if (rec > live) (rec - live) / 1000.0 else 0.0
        }

    val metadataDurationSec: Double?
        get() {
            val live = liveStartMs ?: return null
            val end = liveEndMs ?: return null
            return if (end > live) (end - live) / 1000.0 else null
        }
}

data class XmlDanmakuItem(
    val timeSec: Double,
    val mode: Int,
    val fontSize: Int,
    val color: Int,
    val tsMs: Long,
    val uid: String,
    val user: String,
    val body: String,
    val index: Int,
)

data class XmlSuperChatItem(
    val timeSec: Double,
    val uid: String,
    val user: String,
    val priceRaw: String,
    val priceValue: Double,
    val message: String,
    val index: Int,
)

data class DanmakuDocument(
    val metadata: XmlDanmakuMetadata,
    val danmakus: List<XmlDanmakuItem>,
    val superChats: List<XmlSuperChatItem>,
    val giftCount: Int,
    val imageEmoteCount: Int,
    val durationSec: Double,
)

object DanmakuXmlReader {
    val IMAGE_EMOTE_REGEX = Regex("\\[(https?://[^\\]\\s]+)\\]")

    private val ATTR_REGEX = Regex("([A-Za-z_][A-Za-z0-9_:-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")
    private val NUMERIC_ENTITY_REGEX = Regex("&#(?:x([0-9A-Fa-f]+)|([0-9]+));")

    fun parse(file: File): DanmakuDocument {
        InputStreamReader(file.inputStream(), StandardCharsets.UTF_8).use { reader ->
            return parse(reader)
        }
    }

    fun parse(rawXml: String): DanmakuDocument {
        StringReader(rawXml).use { reader ->
            return parse(reader)
        }
    }

    fun parse(reader: Reader): DanmakuDocument {
        val scanner = BufferedCharScanner(BufferedReader(reader, 16 * 1024))
        scanner.skipBomIfPresent()

        var metadata = XmlDanmakuMetadata()
        val danmakus = ArrayList<XmlDanmakuItem>()
        val superChats = ArrayList<XmlSuperChatItem>()
        var giftCount = 0
        var imageEmoteCount = 0
        var maxEventSec = 0.0

        while (scanner.skipUntil('<')) {
            val nextCode = scanner.peek()
            if (nextCode < 0) break
            val next = nextCode.toChar()
            when {
                next == '!' -> {
                    if (scanner.startsWith("!--")) {
                        scanner.advance(3)
                        scanner.skipUntilSequence("-->")
                    } else if (scanner.startsWith("![CDATA[")) {
                        scanner.advance(8)
                        scanner.skipUntilSequence("]]>")
                    } else {
                        scanner.skipTagClose()
                    }
                }
                next == '?' -> {
                    scanner.skipUntilSequence("?>")
                }
                next == '/' -> {
                    scanner.skipTagClose()
                }
                else -> {
                    val tagName = scanner.readTagName()
                    when (tagName) {
                        "metadata" -> {
                            val openEnd = scanner.readOpenTagAttrsEnd()
                            if (openEnd == TagEnd.OPEN) {
                                val rawMeta = scanner.readUntilClosingTag("metadata", maxChars = 64 * 1024)
                                metadata = parseMetadataBlock(rawMeta)
                            }
                        }
                        "d" -> {
                            val attrsRaw = scanner.readOpenTagAttrs()
                            if (attrsRaw != null) {
                                val bodyRaw = scanner.readUntilClosingTag("d", maxChars = 32 * 1024)
                                val attrs = parseAttributes(attrsRaw)
                                val pAttr = attrs["p"].orEmpty()
                                val parts = pAttr.split(',')
                                val timeSec = parts.getOrNull(0)?.trim()?.toDoubleOrNull()
                                if (timeSec != null && timeSec.isFinite()) {
                                    val safeTime = max(0.0, timeSec)
                                    val mode = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 1
                                    val fontSize = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: 25
                                    val color = parts.getOrNull(3)?.trim()?.toIntOrNull() ?: 16777215
                                    val tsMs = parts.getOrNull(4)?.trim()?.toLongOrNull() ?: 0L
                                    val uid = attrs["uid"].orEmpty()
                                    val user = attrs["user"].orEmpty()
                                    val body = unescapeXmlEntities(bodyRaw)
                                    danmakus.add(
                                        XmlDanmakuItem(
                                            timeSec = safeTime,
                                            mode = mode,
                                            fontSize = fontSize,
                                            color = color,
                                            tsMs = tsMs,
                                            uid = uid,
                                            user = user,
                                            body = body,
                                            index = danmakus.size,
                                        )
                                    )
                                    if (safeTime > maxEventSec) maxEventSec = safeTime
                                    IMAGE_EMOTE_REGEX.findAll(body).forEach { _ -> imageEmoteCount += 1 }
                                }
                            }
                        }
                        "sc" -> {
                            val attrsRaw = scanner.readOpenTagAttrs()
                            if (attrsRaw != null) {
                                val bodyRaw = scanner.readUntilClosingTag("sc", maxChars = 32 * 1024)
                                val attrs = parseAttributes(attrsRaw)
                                val timeSec = attrs["ts"]?.trim()?.toDoubleOrNull()
                                if (timeSec != null && timeSec.isFinite()) {
                                    val safeTime = max(0.0, timeSec)
                                    val priceRaw = attrs["price"].orEmpty().ifBlank { "0" }
                                    val priceVal = priceRaw.toDoubleOrNull()?.takeIf(Double::isFinite)?.coerceAtLeast(0.0) ?: 0.0
                                    superChats.add(
                                        XmlSuperChatItem(
                                            timeSec = safeTime,
                                            uid = attrs["uid"].orEmpty(),
                                            user = attrs["user"].orEmpty(),
                                            priceRaw = priceRaw,
                                            priceValue = priceVal,
                                            message = unescapeXmlEntities(bodyRaw),
                                            index = superChats.size,
                                        )
                                    )
                                    if (safeTime > maxEventSec) maxEventSec = safeTime
                                }
                            }
                        }
                        "gift" -> {
                            scanner.readOpenTagAttrsEnd()
                            giftCount += 1
                        }
                        else -> {
                            scanner.skipTagClose()
                        }
                    }
                }
            }
        }

        val durationSec = max(metadata.metadataDurationSec ?: 0.0, maxEventSec)
        return DanmakuDocument(
            metadata = metadata,
            danmakus = danmakus,
            superChats = superChats,
            giftCount = giftCount,
            imageEmoteCount = imageEmoteCount,
            durationSec = durationSec,
        )
    }

    fun parseUtcIsoMs(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            Instant.parse(trimmed).toEpochMilli()
        }.recoverCatching {
            OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
        }.getOrNull()
    }

    fun formatClockSec(sec: Double): String {
        val total = max(0.0, sec).roundToLong()
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    fun unescapeXmlEntities(raw: String): String {
        if (raw.isEmpty() || '&' !in raw) return raw
        val pass1 = decodeNamedAndNumericEntities(raw)
        // Handle double-escaped sequences safely only if standard xml entity markers remain?
        // Single pass matches standard XML behavior without altering literal "&amp;lt;".
        return pass1
    }

    private fun decodeNamedAndNumericEntities(input: String): String {
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '&') {
                val semi = input.indexOf(';', startIndex = i + 1)
                if (semi in (i + 2)..(i + 12)) {
                    val entity = input.substring(i + 1, semi)
                    val decoded = when (entity) {
                        "lt" -> "<"
                        "gt" -> ">"
                        "amp" -> "&"
                        "quot" -> "\""
                        "apos" -> "'"
                        else -> {
                            val match = NUMERIC_ENTITY_REGEX.matchEntire("&$entity;")
                            if (match != null) {
                                val hex = match.groupValues[1]
                                val dec = match.groupValues[2]
                                val cp = if (hex.isNotEmpty()) hex.toIntOrNull(16) else dec.toIntOrNull(10)
                                if (cp != null && cp in 1..0x10FFFF && Character.isValidCodePoint(cp)) {
                                    String(Character.toChars(cp))
                                } else {
                                    null
                                }
                            } else {
                                null
                            }
                        }
                    }
                    if (decoded != null) {
                        out.append(decoded)
                        i = semi + 1
                        continue
                    }
                }
            }
            out.append(ch)
            i += 1
        }
        return out.toString()
    }

    private fun parseAttributes(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>(6)
        for (m in ATTR_REGEX.findAll(raw)) {
            val key = m.groupValues[1]
            val value = m.groups[2]?.value ?: m.groups[3]?.value ?: ""
            map[key] = unescapeXmlEntities(value)
        }
        return map
    }

    private fun parseMetadataBlock(rawMeta: String): XmlDanmakuMetadata {
        fun extract(tag: String): String {
            val regex = Regex("<$tag\\b[^>]*>(.*?)</$tag>", setOf(RegexOption.DOT_MATCHES_ALL))
            val m = regex.find(rawMeta) ?: return ""
            return unescapeXmlEntities(m.groupValues[1].trim())
        }
        val liveRaw = extract("live_start_time")
        val recRaw = extract("record_start_time")
        val endRaw = extract("live_end_time")
        return XmlDanmakuMetadata(
            userName = extract("user_name"),
            roomId = extract("room_id").toIntOrNull() ?: 0,
            roomTitle = extract("room_title"),
            area = extract("area"),
            parentArea = extract("parent_area"),
            liveStartTimeRaw = liveRaw,
            recordStartTimeRaw = recRaw,
            liveEndTimeRaw = endRaw,
            recorder = extract("recorder"),
            liveStartMs = parseUtcIsoMs(liveRaw),
            recordStartMs = parseUtcIsoMs(recRaw),
            liveEndMs = parseUtcIsoMs(endRaw),
        )
    }

    private enum class TagEnd { OPEN, SELF_CLOSED, EOF }

    private class BufferedCharScanner(private val reader: BufferedReader) {
        private var pushback: StringBuilder = StringBuilder()
        private var pushIndex = 0
        private var eof = false

        private fun nextChar(): Int {
            if (pushIndex < pushback.length) {
                val ch = pushback[pushIndex++].code
                if (pushIndex >= pushback.length) {
                    pushback.setLength(0)
                    pushIndex = 0
                }
                return ch
            }
            if (eof) return -1
            val c = reader.read()
            if (c < 0) eof = true
            return c
        }

        fun peek(): Int {
            val c = nextChar()
            if (c >= 0) unreadChar(c.toChar())
            return c
        }

        private fun unreadChar(ch: Char) {
            if (pushIndex > 0) {
                pushIndex -= 1
                pushback.setCharAt(pushIndex, ch)
            } else {
                pushback.insert(0, ch)
            }
        }

        private fun unreadString(s: String) {
            if (s.isEmpty()) return
            if (pushIndex == pushback.length) {
                pushback.setLength(0)
                pushIndex = 0
            }
            val remaining = if (pushIndex < pushback.length) pushback.substring(pushIndex) else ""
            pushback.setLength(0)
            pushback.append(s).append(remaining)
            pushIndex = 0
        }

        fun skipBomIfPresent() {
            val first = nextChar()
            if (first >= 0 && first != 0xFEFF) {
                unreadChar(first.toChar())
            }
        }

        fun skipUntil(target: Char): Boolean {
            while (true) {
                val c = nextChar()
                if (c < 0) return false
                if (c == target.code) return true
            }
        }

        fun startsWith(prefix: String): Boolean {
            val read = StringBuilder(prefix.length)
            var matched = true
            for (i in prefix.indices) {
                val c = nextChar()
                if (c < 0) {
                    matched = false
                    break
                }
                read.append(c.toChar())
                if (c.toChar() != prefix[i]) {
                    matched = false
                    break
                }
            }
            unreadString(read.toString())
            return matched
        }

        fun advance(count: Int) {
            repeat(count) {
                if (nextChar() < 0) return
            }
        }

        fun skipUntilSequence(seq: String) {
            if (seq.isEmpty()) return
            var matchIdx = 0
            while (true) {
                val c = nextChar()
                if (c < 0) return
                val ch = c.toChar()
                if (ch == seq[matchIdx]) {
                    matchIdx += 1
                    if (matchIdx == seq.length) return
                } else {
                    matchIdx = if (ch == seq[0]) 1 else 0
                }
            }
        }

        fun readTagName(): String {
            val sb = StringBuilder(12)
            while (true) {
                val c = nextChar()
                if (c < 0) break
                val ch = c.toChar()
                if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == ':') {
                    sb.append(ch)
                } else {
                    unreadChar(ch)
                    break
                }
            }
            return sb.toString()
        }

        fun readOpenTagAttrsEnd(): TagEnd {
            var quote: Char? = null
            var prev = '\u0000'
            while (true) {
                val c = nextChar()
                if (c < 0) return TagEnd.EOF
                val ch = c.toChar()
                if (quote != null) {
                    if (ch == quote) quote = null
                } else {
                    if (ch == '"' || ch == '\'') {
                        quote = ch
                    } else if (ch == '>') {
                        return if (prev == '/') TagEnd.SELF_CLOSED else TagEnd.OPEN
                    }
                }
                prev = ch
            }
        }

        /**
         * Reads attributes inside `<tag ...>` and returns null if self-closing `/>` or EOF.
         */
        fun readOpenTagAttrs(): String? {
            val sb = StringBuilder(64)
            var quote: Char? = null
            while (true) {
                val c = nextChar()
                if (c < 0) return null
                val ch = c.toChar()
                if (quote != null) {
                    if (ch == quote) quote = null
                    sb.append(ch)
                } else {
                    when (ch) {
                        '"', '\'' -> {
                            quote = ch
                            sb.append(ch)
                        }
                        '>' -> {
                            val trimmed = sb.toString().trimEnd()
                            if (trimmed.endsWith("/")) return null
                            return sb.toString()
                        }
                        else -> sb.append(ch)
                    }
                }
            }
        }

        fun skipTagClose() {
            readOpenTagAttrsEnd()
        }

        fun readUntilClosingTag(tagName: String, maxChars: Int): String {
            val sb = StringBuilder()
            val needle = "</$tagName"
            while (sb.length < maxChars) {
                val c = nextChar()
                if (c < 0) break
                val ch = c.toChar()
                sb.append(ch)
                if (ch == '>' && sb.length >= needle.length + 1) {
                    // Check if sb ends with </tagName> or </tagName   >
                    val ltIdx = sb.lastIndexOf(needle)
                    if (ltIdx >= 0) {
                        val after = sb.substring(ltIdx + needle.length, sb.length - 1)
                        if (after.all { it.isWhitespace() }) {
                            return sb.substring(0, ltIdx)
                        }
                    }
                }
            }
            return sb.toString()
        }
    }
}
