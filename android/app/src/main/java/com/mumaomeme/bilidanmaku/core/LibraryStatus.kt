package com.mumaomeme.bilidanmaku.core

import com.mumaomeme.bilidanmaku.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/** Explicit allowlist: the LAN server never needs cookies or a configuration object. */
data class LibraryStatus(
    val device: String, val total: Long = 0, val free: Long = 0,
    val rooms: List<Room> = emptyList(), val configured: Int = 0,
    val hasCookie: Boolean = false, val user: String = "",
) {
    data class Room(val id: Int, val alias: String, val title: String, val live: Boolean)

    fun json() = JSONObject().put("device", device).put("app_version", BuildConfig.VERSION_NAME)
        .put("protocol_version", 3).put("storage_total_bytes", total)
        .put("storage_used_bytes", total - free).put("storage_free_bytes", free)
        .put("configured_rooms_count", configured).put("has_cookie", hasCookie)
        .put("cookie_user", if (hasCookie) user else "")
        .put("recording_rooms", JSONArray(rooms.map {
            JSONObject().put("room_id", it.id).put("alias", it.alias).put("title", it.title).put("live", it.live)
        }))
}
