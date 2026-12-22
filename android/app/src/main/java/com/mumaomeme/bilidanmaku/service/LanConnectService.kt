package com.mumaomeme.bilidanmaku.service

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.mumaomeme.bilidanmaku.BiliDanmakuApp
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.Computer
import com.mumaomeme.bilidanmaku.core.connectionMessage
import com.mumaomeme.bilidanmaku.core.LibraryStatus
import com.mumaomeme.bilidanmaku.core.RecorderEngine
import com.mumaomeme.bilidanmaku.core.PhoneLibraryServer
import com.mumaomeme.bilidanmaku.ui.ConnectActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.concurrent.thread

class LanConnectService : Service() {
    companion object {
        const val SINGLE_XML = "singleXml"
        const val STOP = "disconnect"
        val status = MutableStateFlow("")
        val active get() = status.value.startsWith("已连接") || status.value.startsWith("正在连接")
        fun foregroundType() = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
    }

    private val main = Handler(Looper.getMainLooper())
    private var server: PhoneLibraryServer? = null
    private var running = false
    private var attempt = 0
    private val renewal = Handler(Looper.getMainLooper())
    private var cpu: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?) = null

    internal fun notification(connected: Boolean): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this,201,Intent(this,ConnectActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),flags)
        val stop = PendingIntent.getService(this,202,Intent(this,javaClass).setAction(STOP),flags)
        return NotificationCompat.Builder(this,BiliDanmakuApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_danmaku).setContentIntent(open)
            .setContentTitle(if (connected) "口袋切片机 · 已连接电脑" else "口袋切片机 · 正在连接")
            .setContentText("局域网共享 · 空闲 30 分钟后断开")
            .setOngoing(true).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.ic_clear,"断开连接",stop).build()
    }

    private fun foreground(connected: Boolean) =
        ServiceCompat.startForeground(this,2002,notification(connected),foregroundType())

    @Suppress("DEPRECATION")
    private fun keepAwake() {
        runCatching {
            cpu = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Pocket:Library")
            cpu?.setReferenceCounted(false)
            fun renew() {
                if (!running) return
                cpu?.acquire(35*60_000L)
                renewal.postDelayed({ runCatching { renew() } },25*60_000L)
            }
            renew()
        }
        runCatching {
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"Pocket:Library")
            wifi?.acquire()
        }
    }

    private fun libraryStatus(device: String): LibraryStatus {
        val app = application as BiliDanmakuApp
        val store = app.configStore
        val disk = StatFs(store.outputDir.path)
        val config = store.loadConfig()
        val snapshot = app.engine.snapshot.value
        val rooms = linkedMapOf<Int, LibraryStatus.Room>()
        if (snapshot.running) {
            for (room in (snapshot.activeConfig ?: config).rooms.filter { it.enabled }) {
                rooms[room.roomId] = LibraryStatus.Room(room.roomId, room.alias, "", false)
            }
        }
        for (session in snapshot.activeSessions) {
            val alias = rooms[session.roomId]?.alias.orEmpty().ifBlank { session.userName }
            rooms[session.roomId] = LibraryStatus.Room(session.roomId, alias, session.roomTitle, true)
        }
        val cookies = store.loadCookies()
        val account = app.verifiedAccount?.takeIf { it.first == RecorderEngine.cookiesFingerprint(cookies) }
        return LibraryStatus(device, disk.totalBytes, disk.availableBytes, rooms.values.toList(),
            config.rooms.size, !cookies["SESSDATA"].isNullOrBlank(), account?.second.orEmpty())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action==STOP || intent==null) {
            finishSharing("连接已断开")
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        val pc = runCatching { Computer.parse(intent.getStringExtra("link").orEmpty()) }.getOrNull()
        if (pc==null) { stopSelf(); return START_NOT_STICKY }
        val singleXml = intent.getStringExtra(SINGLE_XML)
        running = true
        val current = ++attempt
        status.value = "正在连接电脑…"
        try {
            (application as BiliDanmakuApp).ensureNotificationChannel()
            foreground(false)
            keepAwake()
        } catch (_: Exception) {
            finishSharing("无法启动共享，请检查通知权限后重试")
            return START_NOT_STICKY
        }
        val cfg = (application as BiliDanmakuApp).configStore
        thread(name="connect-computer",isDaemon=true) {
            try {
                val device = listOf(Build.MANUFACTURER,Build.MODEL).distinct().joinToString(" ")
                val app = application as BiliDanmakuApp
                val connected = pc.connect(cfg.outputDir,cfg.videoDir,cacheDir,device,singleXml,
                    status = { libraryStatus(device) }, prompt = app.syncConsent::ask,
                    handoff = { id -> kotlinx.coroutines.runBlocking { app.engine.handoff(id) } }) {
                    main.post { if (running && current == attempt && server!=null) finishSharing("连接已断开") }
                }
                main.post {
                    if (!running || current != attempt) connected.close()
                    else if (connected.stopped) finishSharing("连接已断开")
                    else {
                        server = connected
                        status.value = "已连接 · "+pc.ip.hostAddress + if (singleXml == null) "" else " · 单场"
                        runCatching { foreground(true) }.onFailure { finishSharing("连接通知不可用") }
                    }
                }
            } catch (e: Exception) {
                main.post { if (running && current == attempt) finishSharing(connectionMessage(e)) }
            }
        }
        return START_NOT_STICKY
    }

    private fun finishSharing(message: String) {
        running = false
        status.value = message
        releaseSharing()
        stopSelf()
    }

    override fun onDestroy() {
        if (running) status.value = "连接已断开"
        running = false
        releaseSharing()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun releaseSharing() {
        // Keep the queued connect result so it can close an unclaimed listener.
        renewal.removeCallbacksAndMessages(null)
        server?.close()
        (application as BiliDanmakuApp).syncConsent.clear()
        runCatching { if (cpu?.isHeld==true) cpu?.release() }
        runCatching { if (wifi?.isHeld==true) wifi?.release() }
        server = null
        cpu = null
        wifi = null
    }
}
