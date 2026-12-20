package com.mumaomeme.bilidanmaku.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class ConfigStore(private val baseDir: File) {

    private val configFile: File = File(baseDir, "config.json")
    private val cookieFile: File = File(baseDir, "cookie.json")
    private val runtimeStateFile: File = File(baseDir, "runtime_state.json")
    val outputDir: File = File(baseDir, "output")
    val videoDir: File = File(baseDir, "video")
    val logsDir: File = File(baseDir, "logs")

    private val lock = Any()

    init {
        baseDir.mkdirs()
        outputDir.mkdirs()
        videoDir.mkdirs()
        logsDir.mkdirs()
    }

    fun loadConfig(): AppConfig = synchronized(lock) {
        if (!configFile.isFile) {
            val defaults = AppConfig()
            trySaveConfig(defaults)
            return defaults
        }
        return try {
            val text = configFile.readText(StandardCharsets.UTF_8)
            val obj = JSONObject(text)
            val roomsArr = obj.optJSONArray("rooms") ?: JSONArray()
            val rooms = mutableListOf<RoomConfig>()
            for (i in 0 until roomsArr.length()) {
                val item = roomsArr.optJSONObject(i) ?: continue
                val roomId = item.optInt("room_id", 0)
                if (roomId <= 0) continue
                val uidVal = if (item.isNull("uid")) null else item.optLong("uid", 0L).takeIf { it > 0L }
                rooms.add(
                    RoomConfig(
                        roomId = roomId,
                        uid = uidVal,
                        alias = item.optString("alias", "").trim(),
                        enabled = item.optBoolean("enabled", true),
                        recordDanmaku = item.optBoolean("record_danmaku", true),
                        recordVideo = item.optBoolean("record_video", true),
                    )
                )
            }
            val cfgVer = obj.optInt("config_version", 1)
            val loadedWake = obj.optBoolean("wake_lock_while_waiting", true)
            val config = AppConfig(
                rooms = rooms,
                pollIntervalSec = obj.optInt("poll_interval_sec", 30).coerceIn(5, 600),
                liveCheckIntervalSec = obj.optInt("live_check_interval_sec", 30).coerceIn(5, 300),
                offlineGraceChecks = obj.optInt("offline_grace_checks", 2).coerceIn(1, 10),
                heartbeatIntervalSec = obj.optInt("heartbeat_interval_sec", 30).coerceIn(10, 60),
                reconnectInitialDelaySec = obj.optInt("reconnect_initial_delay_sec", 2).coerceIn(1, 30),
                reconnectMaxDelaySec = obj.optInt("reconnect_max_delay_sec", 60).coerceIn(5, 300),
                recordDanmaku = obj.optBoolean("record_danmaku", true),
                recordVideo = obj.optBoolean("record_video", false),
                videoQualityQn = obj.optInt("video_quality_qn", 10000),
                videoWifiOnly = obj.optBoolean("video_wifi_only", true),
                videoMinFreeMb = obj.optInt("video_min_free_mb", 2048).coerceIn(256, 102400),
                replayMinutes = obj.optInt("replay_minutes",0).takeIf { it == 3 || it == 5 } ?: 0,
                videoSplitSizeMb = obj.optInt("video_split_size_mb", 2048).coerceIn(100, 16384),
                videoPreferAvc = obj.optBoolean("video_prefer_avc", true),
                videoOutputFormat = normalizeFormat(obj.optString("video_output_format", "flv")),
                videoKeepFlvAfterRemux = obj.optBoolean("video_keep_flv_after_remux", false),
                recordGifts = obj.optBoolean("record_gifts", true),
                recordSc = obj.optBoolean("record_sc", true),
                recordGuardAsGift = obj.optBoolean("record_guard_as_gift", true),
                autoStopAfterLive = obj.optBoolean("auto_stop_after_live", true),
                wakeLockWhileWaiting = if (cfgVer < CURRENT_CONFIG_VERSION) true else loadedWake,
                logLevel = obj.optString("log_level", "INFO").uppercase(),
            )
            if (cfgVer < CURRENT_CONFIG_VERSION) {
                trySaveConfig(config)
            }
            config
        } catch (_: Exception) {
            AppConfig()
        }
    }

    fun saveConfig(config: AppConfig) = synchronized(lock) {
        val roomsArr = JSONArray()
        for (room in config.rooms) {
            roomsArr.put(
                JSONObject().apply {
                    put("room_id", room.roomId)
                    if (room.uid != null && room.uid > 0) {
                        put("uid", room.uid)
                    } else {
                        put("uid", JSONObject.NULL)
                    }
                    put("alias", room.alias)
                    put("enabled", room.enabled)
                    put("record_danmaku", room.recordDanmaku)
                    put("record_video", room.recordVideo)
                }
            )
        }
        val root = JSONObject().apply {
            put("config_version", CURRENT_CONFIG_VERSION)
            put("rooms", roomsArr)
            put("poll_interval_sec", config.pollIntervalSec.coerceIn(5, 600))
            put("live_check_interval_sec", config.liveCheckIntervalSec.coerceIn(5, 300))
            put("offline_grace_checks", config.offlineGraceChecks.coerceIn(1, 10))
            put("heartbeat_interval_sec", config.heartbeatIntervalSec.coerceIn(10, 60))
            put("reconnect_initial_delay_sec", config.reconnectInitialDelaySec.coerceIn(1, 30))
            put("reconnect_max_delay_sec", config.reconnectMaxDelaySec.coerceIn(5, 300))
            put("record_danmaku", config.recordDanmaku)
            put("record_video", config.recordVideo)
            put("video_quality_qn", config.videoQualityQn)
            put("video_wifi_only", config.videoWifiOnly)
            put("video_min_free_mb", config.videoMinFreeMb.coerceIn(256, 102400))
            put("replay_minutes",config.replayMinutes)
            put("video_split_size_mb", config.videoSplitSizeMb.coerceIn(100, 16384))
            put("video_prefer_avc", config.videoPreferAvc)
            put("video_output_format", normalizeFormat(config.videoOutputFormat))
            put("video_keep_flv_after_remux", config.videoKeepFlvAfterRemux)
            put("record_gifts", config.recordGifts)
            put("record_sc", config.recordSc)
            put("record_guard_as_gift", config.recordGuardAsGift)
            put("auto_stop_after_live", config.autoStopAfterLive)
            put("wake_lock_while_waiting", config.wakeLockWhileWaiting)
            put("log_level", config.logLevel.uppercase())
        }
        atomicWriteText(configFile, root.toString(2))
    }

    private fun normalizeFormat(value: String): String =
        if (value.trim().equals("mp4", ignoreCase = true)) "mp4" else "flv"

    fun trySaveConfig(config: AppConfig): Result<Unit> = runCatching { saveConfig(config) }

    fun trySetDesiredRunning(running: Boolean): Result<Unit> = runCatching { setDesiredRunning(running) }

    fun desiredRunningUpdatedAtMs(): Long = synchronized(lock) {
        if (!runtimeStateFile.isFile) return 0L
        return runCatching {
            val obj = JSONObject(runtimeStateFile.readText(StandardCharsets.UTF_8))
            obj.optLong("updated_at_ms", 0L)
        }.getOrDefault(0L)
    }

    fun setDesiredRunning(running: Boolean) = synchronized(lock) {
        val obj = JSONObject().apply {
            put("desired_running", running)
            put("updated_at_ms", System.currentTimeMillis())
        }
        atomicWriteText(runtimeStateFile, obj.toString(2))
    }

    fun isDesiredRunning(): Boolean = synchronized(lock) {
        if (!runtimeStateFile.isFile) return false
        return runCatching {
            val obj = JSONObject(runtimeStateFile.readText(StandardCharsets.UTF_8))
            obj.optBoolean("desired_running", false)
        }.getOrDefault(false)
    }

    fun loadCookies(): LinkedHashMap<String, String> = synchronized(lock) {
        if (!cookieFile.isFile) {
            return LinkedHashMap()
        }
        return try {
            val obj = JSONObject(cookieFile.readText(StandardCharsets.UTF_8))
            val map = LinkedHashMap<String, String>()
            val rawCookies = obj.optJSONObject("cookies")
            if (rawCookies != null) {
                val keys = rawCookies.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = rawCookies.optString(k, "").trim()
                    if (k.isNotBlank() && v.isNotBlank()) {
                        map[k] = v
                    }
                }
            }
            map
        } catch (_: Exception) {
            LinkedHashMap()
        }
    }

    fun saveCookies(cookies: Map<String, String>) = synchronized(lock) {
        val obj = JSONObject()
        val cookieObj = JSONObject()
        for ((k, v) in cookies) {
            if (k.isNotBlank() && v.isNotBlank()) {
                cookieObj.put(k.trim(), v.trim())
            }
        }
        obj.put("cookies", cookieObj)
        obj.put("updated_at_ms", System.currentTimeMillis())
        atomicWriteText(cookieFile, obj.toString(2))
    }

    fun clearCookies() = synchronized(lock) {
        if (cookieFile.exists()) {
            cookieFile.delete()
        }
    }

    companion object {
        const val CURRENT_CONFIG_VERSION = 2
        private val COOKIE_PREFIX_REGEX = Regex("^cookie\\s*:\\s*", RegexOption.IGNORE_CASE)
        private val ROOM_URL_REGEX = Regex("live\\.bilibili\\.com/(?:h5/)?(\\d+)", RegexOption.IGNORE_CASE)

        fun parseCookieString(raw: String): LinkedHashMap<String, String> {
            val result = LinkedHashMap<String, String>()
            val cleaned = COOKIE_PREFIX_REGEX.replace(raw.trim(), "")
            if (cleaned.isEmpty()) return result
            for (part in cleaned.split(';')) {
                val seg = part.trim()
                val idx = seg.indexOf('=')
                if (idx <= 0) continue
                val key = seg.substring(0, idx).trim()
                val value = seg.substring(idx + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    result[key] = value
                }
            }
            return result
        }

        fun formatCookieHeader(cookies: Map<String, String>): String {
            return cookies.entries
                .filter { it.key.isNotBlank() && it.value.isNotBlank() }
                .joinToString("; ") { "${it.key}=${it.value}" }
        }

        fun extractRoomId(rawInput: String): Int {
            val text = rawInput.trim()
            if (text.isEmpty()) {
                throw IllegalArgumentException("请输入直播间号或直播间链接")
            }
            text.toIntOrNull()?.let { id ->
                if (id > 0) return id
            }
            val m = ROOM_URL_REGEX.find(text)
            if (m != null) {
                val id = m.groupValues[1].toIntOrNull()
                if (id != null && id > 0) return id
            }
            throw IllegalArgumentException("无法识别直播间号，请输入纯数字房间号或 live.bilibili.com 链接")
        }

        fun atomicWriteText(target: File, content: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, StandardCharsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Exception) {
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        target.writeText(content, StandardCharsets.UTF_8)
                        tmp.delete()
                    }
                }
            }
        }
    }
}
