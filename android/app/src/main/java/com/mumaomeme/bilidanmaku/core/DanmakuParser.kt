package com.mumaomeme.bilidanmaku.core

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max

sealed class ParsedEvent {
    data class Danmaku(
        val tsMs: Long,
        val color: Int,
        val uid: String,
        val user: String,
        val body: String,
        val dedupKey: String,
    ) : ParsedEvent() {
        fun toXmlLine(liveStartMs: Long): String {
            val relSec = max(0.0, (tsMs - liveStartMs) / 1000.0)
            val relStr = String.format(Locale.US, "%.3f", relSec)
            val uidEsc = DanmakuParser.xmlEscapeAttr(uid)
            val userEsc = DanmakuParser.xmlEscapeAttr(user)
            val bodyEsc = DanmakuParser.xmlEscapeText(body)
            return "  <d p=\"$relStr,1,25,$color,$tsMs,0,,-1\" uid=\"$uidEsc\" user=\"$userEsc\">$bodyEsc</d>\n"
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("t", "d")
            put("ts_ms", tsMs)
            put("color", color)
            put("uid", uid)
            put("user", user)
            put("body", body)
            put("dedup", dedupKey)
        }
    }

    data class SuperChat(
        val scId: String,
        val tsMs: Long,
        val uid: String,
        val user: String,
        val price: String,
        val message: String,
    ) : ParsedEvent() {
        fun toXmlLine(liveStartMs: Long): String {
            val relSec = max(0.0, (tsMs - liveStartMs) / 1000.0)
            val relStr = String.format(Locale.US, "%.3f", relSec)
            val uidEsc = DanmakuParser.xmlEscapeAttr(uid)
            val userEsc = DanmakuParser.xmlEscapeAttr(user)
            val priceEsc = DanmakuParser.xmlEscapeAttr(price)
            val msgEsc = DanmakuParser.xmlEscapeText(message)
            return "  <sc ts=\"$relStr\" uid=\"$uidEsc\" user=\"$userEsc\" price=\"$priceEsc\">$msgEsc</sc>\n"
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("t", "sc")
            put("id", scId)
            put("ts_ms", tsMs)
            put("uid", uid)
            put("user", user)
            put("price", price)
            put("msg", message)
        }
    }

    data class Gift(
        val dedupKey: String,
        val tsMs: Long,
        val uid: String,
        val user: String,
        val giftName: String,
        val giftCount: Int,
        val coinType: String,
        val price: Int,
    ) : ParsedEvent() {
        fun toXmlLine(liveStartMs: Long): String {
            val relSec = max(0.0, (tsMs - liveStartMs) / 1000.0)
            val relStr = String.format(Locale.US, "%.3f", relSec)
            val uidEsc = DanmakuParser.xmlEscapeAttr(uid)
            val userEsc = DanmakuParser.xmlEscapeAttr(user)
            val giftEsc = DanmakuParser.xmlEscapeAttr(giftName)
            val coinEsc = DanmakuParser.xmlEscapeAttr(coinType)
            return "  <gift ts=\"$relStr\" uid=\"$uidEsc\" user=\"$userEsc\" giftname=\"$giftEsc\" giftcount=\"$giftCount\" cointype=\"$coinEsc\" price=\"$price\"></gift>\n"
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("t", "gift")
            put("dedup", dedupKey)
            put("ts_ms", tsMs)
            put("uid", uid)
            put("user", user)
            put("giftname", giftName)
            put("giftcount", giftCount)
            put("cointype", coinType)
            put("price", price)
        }
    }

    data class RoomChange(
        val title: String,
        val area: String,
        val parentArea: String,
    ) : ParsedEvent()

    data class StreamState(
        val isLive: Boolean,
        val roomId: Int,
        val liveStartTimeMs: Long? = null,
    ) : ParsedEvent()
}

object DanmakuParser {
    private val UTC_TZ = TimeZone.getTimeZone("UTC")
    private val CST_TZ = TimeZone.getTimeZone("GMT+08:00")

    private val WIN_INVALID_CHARS_REGEX = Regex("[<>:\"/\\\\|?*\\x00-\\x1F]")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    fun stripIllegalXmlChars(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val validXml10 = (cp == 0x09 || cp == 0x0A || cp == 0x0D) ||
                (cp in 0x20..0x7E) ||
                (cp in 0x80..0xD7FF) ||
                (cp in 0xE000..0xFFFD) ||
                (cp in 0x10000..0x10FFFF)
            if (validXml10 && cp != 0x7F) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString()
    }

    fun normalizeSingleLine(text: String): String {
        val cleaned = stripIllegalXmlChars(text)
        if (cleaned.isEmpty()) return ""
        val sb = StringBuilder(cleaned.length)
        var lastWasBreak = false
        for (ch in cleaned) {
            if (ch == '\r' || ch == '\n') {
                if (!lastWasBreak) {
                    sb.append(' ')
                    lastWasBreak = true
                }
            } else {
                sb.append(ch)
                lastWasBreak = false
            }
        }
        return sb.toString()
    }

    fun xmlEscapeText(text: String): String {
        val s = normalizeSingleLine(text)
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun xmlEscapeAttr(text: String): String {
        val s = normalizeSingleLine(text)
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun formatUtcIso(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = UTC_TZ
        }
        return fmt.format(Date(epochMs))
    }

    fun truncateUtf8Bytes(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        if (text.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) return text
        val sb = StringBuilder()
        var usedBytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val seg = text.substring(i, i + charCount)
            val segBytes = seg.toByteArray(StandardCharsets.UTF_8).size
            if (usedBytes + segBytes > maxBytes) break
            sb.append(seg)
            usedBytes += segBytes
            i += charCount
        }
        return sb.toString()
    }

    fun sanitizeFilenamePart(text: String, maxBytes: Int): String {
        var cleaned = stripIllegalXmlChars(text)
        cleaned = WIN_INVALID_CHARS_REGEX.replace(cleaned, "_")
        cleaned = MULTI_SPACE_REGEX.replace(cleaned, " ").trim().trimEnd('.', ' ')
        if (cleaned == "." || cleaned == ".." || cleaned.isEmpty()) {
            return "untitled"
        }
        cleaned = truncateUtf8Bytes(cleaned, maxBytes).trimEnd('.', ' ')
        if (cleaned == "." || cleaned == ".." || cleaned.isEmpty()) {
            return "untitled"
        }
        return cleaned
    }

    /**
     * Build filename `{anchor}_{uid}_{YYYYMMDD-HHMMSS}_{title}.xml` (CST UTC+8)
     * strictly bounded so `{filename}_99.xml.assembling` stays <= 240 UTF-8 bytes
     * (safely under Android/Linux ext4/f2fs 255-byte NAME_MAX limit).
     */
    fun buildXmlFilename(userName: String, uid: Long, liveStartMs: Long, roomTitle: String): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = CST_TZ }
        val datePart = fmt.format(Date(liveStartMs))
        val uidPart = uid.toString()
        val safeUser = sanitizeFilenamePart(userName.ifBlank { uidPart }, maxBytes = 60)

        // Total budget = 240 bytes; reserve 19 bytes for "_99.xml.assembling" + delimiters
        val prefix = "${safeUser}_${uidPart}_${datePart}_"
        val prefixBytes = prefix.toByteArray(StandardCharsets.UTF_8).size
        val titleBudget = (240 - 19 - prefixBytes).coerceAtLeast(12)
        val safeTitle = sanitizeFilenamePart(roomTitle.ifBlank { "live" }, maxBytes = titleBudget)
        return "$prefix$safeTitle.xml"
    }

    /**
     * Build segmented XML filename `{anchor}_{uid}_{YYYYMMDD-HHMMSS}_{title}_p01.xml` (CST UTC+8),
     * aligned with `buildVideoFilename` naming and strictly bounded <= 240 UTF-8 bytes.
     */
    fun buildXmlPartFilename(
        userName: String,
        uid: Long,
        broadcastStartMs: Long,
        roomTitle: String,
        partIndex: Int,
    ): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = CST_TZ }
        val datePart = fmt.format(Date(broadcastStartMs))
        val uidPart = uid.toString()
        val safeUser = sanitizeFilenamePart(userName.ifBlank { uidPart }, maxBytes = 60)
        val prefix = "${safeUser}_${uidPart}_${datePart}_"
        val safePart = partIndex.coerceAtLeast(1)
        val suffix = "_p${safePart.toString().padStart(2, '0')}.xml"
        // Reserve space for "_p2147483647_99.xml.assembling" so parts share the same title prefix.
        val reserved = "_p2147483647_99.xml.assembling".length
        val titleBudget = (240 - prefix.toByteArray(StandardCharsets.UTF_8).size - reserved).coerceAtLeast(12)
        val safeTitle = sanitizeFilenamePart(roomTitle.ifBlank { "live" }, maxBytes = titleBudget)
        return "$prefix$safeTitle$suffix"
    }

    /**
     * Build non-destructive snapshot XML filename `{anchor}_{uid}_{YYYYMMDD-HHMMSS}_{title}_snapHHmmss.xml` (CST UTC+8).
     */
    fun buildXmlSnapshotFilename(
        userName: String,
        uid: Long,
        broadcastStartMs: Long,
        roomTitle: String,
        snapshotMs: Long,
    ): String {
        val fmtDate = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = CST_TZ }
        val fmtSnap = SimpleDateFormat("HHmmss", Locale.US).apply { timeZone = CST_TZ }
        val datePart = fmtDate.format(Date(broadcastStartMs))
        val snapPart = fmtSnap.format(Date(snapshotMs))
        val uidPart = uid.toString()
        val safeUser = sanitizeFilenamePart(userName.ifBlank { uidPart }, maxBytes = 60)
        val prefix = "${safeUser}_${uidPart}_${datePart}_"
        val suffix = "_snap$snapPart.xml"
        val reserved = "_snap235959_99.xml.assembling".length
        val titleBudget = (240 - prefix.toByteArray(StandardCharsets.UTF_8).size - reserved).coerceAtLeast(12)
        val safeTitle = sanitizeFilenamePart(roomTitle.ifBlank { "live" }, maxBytes = titleBudget)
        return "$prefix$safeTitle$suffix"
    }

    fun buildVideoFilename(userName: String, uid: Long, liveStartMs: Long, roomTitle: String, partIndex: Int): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = CST_TZ }
        val datePart = fmt.format(Date(liveStartMs))
        val uidPart = uid.toString()
        val safeUser = sanitizeFilenamePart(userName.ifBlank { uidPart }, maxBytes = 60)
        val prefix = "${safeUser}_${uidPart}_${datePart}_"
        val suffix = "_p${partIndex.toString().padStart(2, '0')}.flv"
        // Reserve space for every possible part index so a broadcast keeps the same title prefix.
        val titleBudget = 240 - prefix.toByteArray(StandardCharsets.UTF_8).size - "_p2147483647.flv.recording".length
        val safeTitle = sanitizeFilenamePart(roomTitle.ifBlank { "live" }, maxBytes = titleBudget)
        return "$prefix$safeTitle$suffix"
    }

    fun normalizeImageUrl(url: String): String {
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") -> "https://${trimmed.substring(7)}"
            else -> trimmed
        }
    }

    private fun extractDanmakuBody(info: JSONArray): String {
        val meta = info.optJSONArray(0)
        val rawText = if (info.length() > 1 && !info.isNull(1)) info.optString(1, "") else ""
        val dmType = meta?.optInt(12, 0) ?: 0
        var emoticonObj: JSONObject? = null
        if (meta != null && meta.length() > 13 && !meta.isNull(13)) {
            val raw13 = meta.opt(13)
            when (raw13) {
                is JSONObject -> emoticonObj = raw13
                is String -> {
                    val trimmed = raw13.trim()
                    if (trimmed.startsWith("{")) {
                        emoticonObj = runCatching { JSONObject(trimmed) }.getOrNull()
                    }
                }
            }
        }
        val directUrl = emoticonObj?.optString("url", "")?.trim().orEmpty()
        if (directUrl.isNotEmpty()) {
            return "[${normalizeImageUrl(directUrl)}]"
        }

        if (dmType == 1 && meta != null && meta.length() > 15 && !meta.isNull(15)) {
            val meta15 = meta.optJSONObject(15)
            val extraRaw = meta15?.opt("extra")
            val extraObj: JSONObject? = when (extraRaw) {
                is JSONObject -> extraRaw
                is String -> {
                    val t = extraRaw.trim()
                    if (t.startsWith("{")) runCatching { JSONObject(t) }.getOrNull() else null
                }
                else -> null
            }
            val emots = extraObj?.optJSONObject("emots")
            if (emots != null && emots.length() > 0) {
                val exact = emots.optJSONObject(rawText)?.optString("url", "")?.trim().orEmpty()
                if (exact.isNotEmpty()) {
                    return "[${normalizeImageUrl(exact)}]"
                }
                val keys = emots.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val candidate = emots.optJSONObject(k)?.optString("url", "")?.trim().orEmpty()
                    if (candidate.isNotEmpty()) {
                        return "[${normalizeImageUrl(candidate)}]"
                    }
                }
            }
        }
        return rawText
    }

    /** Normalize Unix timestamp (seconds or milliseconds) into epoch milliseconds. */
    fun normalizeTimestampMs(raw: Any?, fallbackNowMs: Long = System.currentTimeMillis()): Long {
        if (raw == null || raw === JSONObject.NULL) return fallbackNowMs
        val num: Double = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: return fallbackNowMs
            else -> return fallbackNowMs
        }
        if (!num.isFinite() || num <= 0.0) return fallbackNowMs
        return when {
            num in 1_000_000_000.0..9_999_999_999.0 -> (num * 1000.0).toLong()
            num >= 10_000_000_000.0 && num < 100_000_000_000_000.0 -> num.toLong()
            else -> fallbackNowMs
        }
    }

    private fun parseColor(raw: Any?): Int {
        val c = when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull() ?: 16777215
            else -> 16777215
        }
        return if (c in 0..0xFFFFFF) c else 16777215
    }

    private fun formatPrice(raw: Any?): String {
        val num = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        if (!num.isFinite()) return "0"
        return if (num % 1.0 == 0.0) {
            num.toLong().toString()
        } else {
            String.format(Locale.US, "%s", num)
        }
    }

    fun parseLiveCommand(
        payload: JSONObject,
        recordSc: Boolean = true,
        recordGifts: Boolean = true,
        recordGuardAsGift: Boolean = true,
    ): ParsedEvent? {
        return runCatching {
            parseLiveCommandUnsafe(
                payload = payload,
                recordSc = recordSc,
                recordGifts = recordGifts,
                recordGuardAsGift = recordGuardAsGift,
            )
        }.getOrNull()
    }

    private fun parseLiveCommandUnsafe(
        payload: JSONObject,
        recordSc: Boolean,
        recordGifts: Boolean,
        recordGuardAsGift: Boolean,
    ): ParsedEvent? {
        val cmd = payload.optString("cmd", "")
        if (cmd.isEmpty()) return null

        if (cmd == "DANMU_MSG" || cmd.startsWith("DANMU_MSG:")) {
            val info = payload.optJSONArray("info") ?: return null
            if (info.length() < 3) return null
            val meta = info.optJSONArray(0)
            val userInfo = info.optJSONArray(2)
            val tsMs = normalizeTimestampMs(meta?.opt(4))
            val color = parseColor(meta?.opt(3))
            val uid = if (userInfo != null && userInfo.length() > 0 && !userInfo.isNull(0)) {
                userInfo.opt(0)?.toString().orEmpty().ifEmpty { "0" }
            } else "0"
            val user = if (userInfo != null && userInfo.length() > 1 && !userInfo.isNull(1)) {
                userInfo.optString(1, "")
            } else ""
            val body = extractDanmakuBody(info)
            if (body.trim().isEmpty()) return null
            val ct = meta?.optString(5, "").orEmpty()
            val dedup = "$tsMs|$uid|$ct|$body"
            return ParsedEvent.Danmaku(
                tsMs = tsMs,
                color = color,
                uid = uid,
                user = user,
                body = body,
                dedupKey = dedup,
            )
        }

        if (cmd == "SUPER_CHAT_MESSAGE" || cmd == "SUPER_CHAT_MESSAGE_JPN") {
            if (!recordSc) return null
            val data = payload.optJSONObject("data") ?: return null
            var scId = data.opt("id")?.takeIf { it !== JSONObject.NULL }?.toString().orEmpty()
            val tsMs = normalizeTimestampMs(
                if (!data.isNull("start_time")) data.opt("start_time") else data.opt("ts")
            )
            val uid = data.opt("uid")?.takeIf { it !== JSONObject.NULL }?.toString().orEmpty().ifEmpty { "0" }
            val user = data.optJSONObject("user_info")?.optString("uname", "").orEmpty()
            val price = formatPrice(data.opt("price"))
            val message = data.optString("message", "")
            if (scId.isEmpty()) {
                scId = "${tsMs / 1000L}:$uid:$price:$message"
            }
            return ParsedEvent.SuperChat(
                scId = scId,
                tsMs = tsMs,
                uid = uid,
                user = user,
                price = price,
                message = message,
            )
        }

        if (cmd == "SEND_GIFT") {
            if (!recordGifts) return null
            val data = payload.optJSONObject("data") ?: return null
            val tsMs = normalizeTimestampMs(data.opt("timestamp"))
            val uid = data.opt("uid")?.takeIf { it !== JSONObject.NULL }?.toString().orEmpty().ifEmpty { "0" }
            val user = data.optString("uname", "")
            val giftName = data.optString("giftName", "").ifEmpty { data.optString("gift_name", "") }
            val giftCount = data.optInt("num", 1).coerceAtLeast(1)
            val rawCoin = data.optString("coin_type", "")
            val coinType = when (rawCoin) {
                "gold" -> "金瓜子"
                "silver" -> "银瓜子"
                else -> rawCoin
            }
            val totalCoin = if (!data.isNull("total_coin")) {
                data.optInt("total_coin", 0)
            } else {
                data.optInt("price", 0) * giftCount
            }
            val tid = data.optString("tid", "").ifEmpty {
                data.optString("batch_combo_id", "").ifEmpty { "$tsMs:$uid:$giftName:$giftCount" }
            }
            return ParsedEvent.Gift(
                dedupKey = "$tid|$uid|$giftName|$giftCount|$totalCoin",
                tsMs = tsMs,
                uid = uid,
                user = user,
                giftName = giftName,
                giftCount = giftCount,
                coinType = coinType,
                price = totalCoin,
            )
        }

        if (cmd == "SEND_GIFT_V2") {
            if (!recordGifts) return null
            return parseSendGiftV2(payload)
        }

        if (cmd == "GUARD_BUY") {
            if (!(recordGifts && recordGuardAsGift)) return null
            val data = payload.optJSONObject("data") ?: return null
            val tsMs = normalizeTimestampMs(data.opt("start_time"))
            val uid = data.opt("uid")?.takeIf { it !== JSONObject.NULL }?.toString().orEmpty().ifEmpty { "0" }
            val user = data.optString("username", "")
            val giftName = data.optString("gift_name", "舰长").ifEmpty { "舰长" }
            val giftCount = data.optInt("num", 1).coerceAtLeast(1)
            val price = data.optInt("price", 0)
            val dedup = "guard:${tsMs / 1000L}|$uid|$giftName|$giftCount"
            return ParsedEvent.Gift(
                dedupKey = dedup,
                tsMs = tsMs,
                uid = uid,
                user = user,
                giftName = giftName,
                giftCount = giftCount,
                coinType = giftName,
                price = price,
            )
        }

        if (cmd == "USER_TOAST_MSG" || cmd == "USER_TOAST_MSG_V2") {
            if (!(recordGifts && recordGuardAsGift)) return null
            val data = payload.optJSONObject("data") ?: return null
            val guardInfo = data.optJSONObject("guard_info")
            val senderUinfo = data.optJSONObject("sender_uinfo")
            val payInfo = data.optJSONObject("pay_info")

            val uid = senderUinfo?.optNonZeroUid() ?: data.optNonZeroUid() ?: "0"
            val user = senderUinfo?.optJSONObject("base")?.optNonBlankString("name")
                ?: data.optNonBlankString("username")
                ?: data.optNonBlankString("uname")
                ?: ""
            val guardLevel = guardInfo?.optInt("guard_level", 0)?.takeIf { it > 0 }
                ?: data.optInt("guard_level", 0)
            val giftName = guardInfo?.optNonBlankString("role_name")
                ?: data.optNonBlankString("role_name")
                ?: data.optNonBlankString("gift_name")
                ?: when (guardLevel) {
                    1 -> "总督"
                    2 -> "提督"
                    3 -> "舰长"
                    else -> "舰长"
                }
            val giftCount = payInfo?.optInt("num", 0)?.takeIf { it > 0 }
                ?: guardInfo?.optInt("guard_num", 0)?.takeIf { it > 0 }
                ?: data.optInt("num", 0).takeIf { it > 0 }
                ?: 1
            val price = if (payInfo != null && !payInfo.isNull("price")) {
                payInfo.optInt("price", 0)
            } else {
                data.optInt("price", 0)
            }
            val rawTs = guardInfo?.optPositiveField("start_time")
                ?: data.optPositiveField("start_time")
                ?: data.optPositiveField("timestamp")
            val tsMs = normalizeTimestampMs(rawTs)
            val dedup = "guard:${tsMs / 1000L}|$uid|$giftName|$giftCount"
            return ParsedEvent.Gift(
                dedupKey = dedup,
                tsMs = tsMs,
                uid = uid,
                user = user,
                giftName = giftName,
                giftCount = giftCount,
                coinType = giftName,
                price = price,
            )
        }

        if (cmd == "ROOM_CHANGE") {
            val data = payload.optJSONObject("data") ?: return null
            return ParsedEvent.RoomChange(
                title = data.optString("title", ""),
                area = data.optString("area_name", ""),
                parentArea = data.optString("parent_area_name", ""),
            )
        }

        if (cmd == "LIVE") {
            val roomId = payload.optInt("roomid", 0)
            val ltMs = BiliApiClient.parseLiveTime(payload.opt("live_time"))
            return ParsedEvent.StreamState(isLive = true, roomId = roomId, liveStartTimeMs = ltMs)
        }

        if (cmd == "PREPARING") {
            val roomId = payload.optInt("roomid", 0)
            return ParsedEvent.StreamState(isLive = false, roomId = roomId)
        }

        return null
    }

    private fun JSONObject.optNonBlankString(key: String): String? {
        if (isNull(key)) return null
        return optString(key, "").takeIf { it.isNotBlank() }
    }

    private fun JSONObject.optNonZeroUid(): String? {
        if (isNull("uid")) return null
        val raw = opt("uid")?.toString()?.trim().orEmpty()
        return raw.takeIf { it.isNotEmpty() && it != "0" }
    }

    private fun JSONObject.optPositiveField(key: String): Any? {
        if (isNull(key)) return null
        val v = opt(key) ?: return null
        val num = when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        return if (num > 0.0) v else null
    }

    private fun parseSendGiftV2(payload: JSONObject): ParsedEvent.Gift? {
        val dataObj = payload.optJSONObject("data") ?: return null
        val pbBase64 = dataObj.optNonBlankString("pb")?.trim().orEmpty().ifEmpty {
            dataObj.optJSONObject("data")?.optNonBlankString("pb")?.trim().orEmpty()
        }
        if (pbBase64.isEmpty()) return null

        val pbBytes = runCatching { Base64.getMimeDecoder().decode(pbBase64) }.getOrNull() ?: return null
        if (pbBytes.isEmpty() || pbBytes.size > MAX_SEND_GIFT_V2_PB_BYTES) return null

        val root = PbMessage.parse(pbBytes, depth = 0) ?: return null
        val gift = root.getMessage(10) ?: return null

        val rawUid = root.getVarint(1)
        val uid = if (rawUid != null && rawUid > 0uL) rawUid.toString() else "0"
        val user = root.getString(2).orEmpty()

        val giftName = gift.getString(2).orEmpty()
        val giftCount = (gift.getVarint(3) ?: 0uL)
            .coerceAtMost(Int.MAX_VALUE.toULong())
            .toInt()
            .coerceAtLeast(1)
        val totalCoinVarint = gift.getVarint(6)
        val totalCoinLong = if (totalCoinVarint != null) {
            totalCoinVarint.coerceAtMost(Int.MAX_VALUE.toULong()).toLong()
        } else {
            val unitPrice = (gift.getVarint(5) ?: 0uL).coerceAtMost(Int.MAX_VALUE.toULong()).toLong()
            unitPrice * giftCount.toLong()
        }
        val totalCoin = totalCoinLong.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val rawCoin = gift.getString(8).orEmpty()
        val coinType = when (rawCoin) {
            "gold" -> "金瓜子"
            "silver" -> "银瓜子"
            else -> rawCoin
        }
        val rawTs = gift.getVarint(10) ?: 0uL
        val tsMs = normalizeTimestampMs(
            if (rawTs > 0uL && rawTs <= Long.MAX_VALUE.toULong()) rawTs.toLong() else null
        )
        val tidKey = gift.getString(9).orEmpty().ifEmpty { "$tsMs:$uid:$giftName:$giftCount" }

        return ParsedEvent.Gift(
            dedupKey = "$tidKey|$uid|$giftName|$giftCount|$totalCoin",
            tsMs = tsMs,
            uid = uid,
            user = user,
            giftName = giftName,
            giftCount = giftCount,
            coinType = coinType,
            price = totalCoin,
        )
    }

    private const val MAX_SEND_GIFT_V2_PB_BYTES = 1024 * 1024
    private const val MAX_PB_DEPTH = 4

    private class PbMessage private constructor(
        private val fields: List<PbField>,
        private val depth: Int,
    ) {
        private class PbField(
            val field: Int,
            val wireType: Int,
            val varint: ULong,
            val bytes: ByteArray?,
        )

        fun getVarint(field: Int): ULong? {
            for (f in fields) {
                if (f.field == field && f.wireType == 0) {
                    return f.varint
                }
            }
            return null
        }

        fun getString(field: Int): String? {
            for (f in fields) {
                if (f.field == field && f.wireType == 2 && f.bytes != null) {
                    return String(f.bytes, StandardCharsets.UTF_8)
                }
            }
            return null
        }

        fun getMessage(field: Int): PbMessage? {
            for (f in fields) {
                if (f.field == field && f.wireType == 2 && f.bytes != null) {
                    return parse(f.bytes, depth + 1)
                }
            }
            return null
        }

        companion object {
            fun parse(data: ByteArray, depth: Int = 0): PbMessage? {
                if (depth > MAX_PB_DEPTH) return null
                val fields = ArrayList<PbField>()
                val posRef = intArrayOf(0)
                while (posRef[0] < data.size) {
                    val key = readVarint(data, posRef) ?: return null
                    val fieldLong = key shr 3
                    if (fieldLong == 0uL || fieldLong > Int.MAX_VALUE.toULong()) return null
                    val field = fieldLong.toInt()
                    val wireType = (key and 0x7uL).toInt()
                    when (wireType) {
                        0 -> {
                            val value = readVarint(data, posRef) ?: return null
                            fields.add(PbField(field, wireType, value, null))
                        }
                        1 -> {
                            val pos = posRef[0]
                            if (pos > data.size - 8) return null
                            posRef[0] = pos + 8
                            fields.add(PbField(field, wireType, 0uL, null))
                        }
                        2 -> {
                            val rawLen = readVarint(data, posRef) ?: return null
                            val pos = posRef[0]
                            val remaining = (data.size - pos).toLong().toULong()
                            if (rawLen > remaining) return null
                            val len = rawLen.toInt()
                            val bytes = data.copyOfRange(pos, pos + len)
                            posRef[0] = pos + len
                            fields.add(PbField(field, wireType, 0uL, bytes))
                        }
                        5 -> {
                            val pos = posRef[0]
                            if (pos > data.size - 4) return null
                            posRef[0] = pos + 4
                            fields.add(PbField(field, wireType, 0uL, null))
                        }
                        else -> return PbMessage(fields, depth)
                    }
                }
                return PbMessage(fields, depth)
            }

            private fun readVarint(data: ByteArray, posRef: IntArray): ULong? {
                var pos = posRef[0]
                var result = 0uL
                var shift = 0
                while (pos < data.size && shift < 64) {
                    val b = data[pos++].toInt() and 0xFF
                    result = result or ((b.toULong() and 0x7FuL) shl shift)
                    if ((b and 0x80) == 0) {
                        posRef[0] = pos
                        return result
                    }
                    shift += 7
                }
                return null
            }
        }
    }
}
