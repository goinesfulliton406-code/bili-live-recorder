package com.mumaomeme.bilidanmaku.ui

import android.app.*
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mumaomeme.bilidanmaku.BiliDanmakuApp
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.PhoneSync
import com.mumaomeme.bilidanmaku.core.RecorderEngine
import org.json.JSONArray
import org.json.JSONObject

/** Only the positive action on a visible, current dialog can export credentials. */
class SyncConsent(private val app: BiliDanmakuApp) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val notices get() = app.getSystemService(NotificationManager::class.java)
    private var activity: Activity? = null
    private var dialog: Dialog? = null
    private var pending: Pair<PhoneSync, PhoneSync.Request>? = null

    fun clear() {
        pending = null
        dialog?.dismiss()
        dialog = null
        notices?.cancel(2003)
    }

    fun ask(sync: PhoneSync, r: PhoneSync.Request) {
        main.post {
            if (!sync.pending(r)) return@post
            clear()
            pending = sync to r
            main.postDelayed({
                sync.expire(r)
                if (pending?.second === r) clear()
            }, 90001)
            show()
        }
    }

    private fun show() {
        val (sync,r) = pending ?: return
        if (!sync.pending(r)) return clear()
        val host = activity
        if (host == null || host.isFinishing || host.isDestroyed) {
            val intent = PendingIntent.getActivity(app,203,Intent(app,ConnectActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notice = NotificationCompat.Builder(app,BiliDanmakuApp.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_danmaku).setContentTitle("允许同步配置到电脑？")
                .setContentText("点此查看请求并选择同步内容").setContentIntent(intent)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(true).build()
            val manager = androidx.core.app.NotificationManagerCompat.from(app)
            if (android.os.Build.VERSION.SDK_INT < 33 || app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) manager.notify(2003,notice)
            return
        }
        notices?.cancel(2003)
        val store = app.configStore
        val cfg = store.loadConfig()
        val fp = RecorderEngine.cookiesFingerprint(store.loadCookies())
        val rooms = MaterialCheckBox(host).apply {
            text = "监控直播间（${cfg.rooms.size} 个）"
            isEnabled = r.rooms
            isChecked = r.rooms
        }
        val cookie = MaterialCheckBox(host).apply {
            text = "B 站登录态 Cookie（用于电脑原画录制）"
            isEnabled = r.cookie && fp != "anon"
            isChecked = false
        }
        val choices = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad,0,pad,0)
            addView(rooms)
            addView(cookie)
        }
        fun finish(allow: Boolean) {
            if (pending?.second !== r || !sync.pending(r)) return
            val sendRooms = allow && r.rooms && rooms.isChecked
            val cookies = if (allow && r.cookie && cookie.isEnabled && cookie.isChecked)
                store.loadCookies().takeIf { RecorderEngine.cookiesFingerprint(it) == fp }.orEmpty() else emptyMap()
            val user = if (cookies.isEmpty()) "" else app.verifiedAccount?.takeIf { it.first == fp }?.second.orEmpty()
            val payload = if (!sendRooms && cookies.isEmpty()) null else JSONObject().apply {
                put("rooms_included",sendRooms)
                put("rooms",JSONArray(if (!sendRooms) emptyList() else cfg.rooms.map {
                    JSONObject().put("room_id",it.roomId).put("uid",it.uid ?: 0L).put("alias",it.alias).put("enabled",it.enabled)
                }))
                put("cookie",cookies.entries.joinToString("; ") { it.key + "=" + it.value })
                put("cookie_user",JSONObject().put("uname",user).put("uid",cookies["DedeUserID"]?.toLongOrNull() ?: 0L))
                put("record_prefs",if (!sendRooms) JSONObject() else JSONObject().put("record_video",cfg.recordVideo).put("video_quality_qn",cfg.videoQualityQn)
                    .put("video_format",cfg.videoOutputFormat).put("video_split_mb",cfg.videoSplitSizeMb))
            }
            runCatching { sync.decide(r,payload) }.onFailure { sync.decide(r,null) }
            clear()
        }
        dialog = MaterialAlertDialogBuilder(host).setTitle("允许同步配置到电脑？")
            .setMessage("电脑：${r.pc}\n仅在可信局域网内确认。同步房间时将一并发送录制参数。")
            .setView(choices).setNegativeButton("拒绝") { _,_ -> finish(false) }
            .setPositiveButton("确认加密同步") { _,_ -> finish(true) }
            .setOnCancelListener { finish(false) }.show()
    }

    override fun onActivityResumed(a: Activity) {
        if (a !is MainActivity && a !is ConnectActivity) return
        activity = a
        show()
    }
    override fun onActivityPaused(a: Activity) {
        if (activity !== a) return
        activity = null
        dialog?.dismiss()
        dialog = null
        if (pending != null) show()
    }
    override fun onActivityCreated(a: Activity, state: Bundle?) {}
    override fun onActivityStarted(a: Activity) {}
    override fun onActivityStopped(a: Activity) {}
    override fun onActivityDestroyed(a: Activity) {}
    override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
}
