package com.mumaomeme.bilidanmaku.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mumaomeme.bilidanmaku.BiliDanmakuApp
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.allowsWifiOnlyVideo
import com.mumaomeme.bilidanmaku.hasInternetAccess
import com.mumaomeme.bilidanmaku.core.AppConfig
import com.mumaomeme.bilidanmaku.core.EngineSnapshot
import com.mumaomeme.bilidanmaku.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.max

class RecorderForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commandMutex = Mutex()
    private var commandSeq = 0L
    private var latestStartId = 0
    private var expectedActive = false

    private var collectorJob: Job? = null
    private var wakeLockRenewJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var cachedConfig: AppConfig = AppConfig()
    private var networkCallbackRegistered = false
    @Volatile
    private var activeNetwork: Network? = null
    @Volatile
    private var lastUnmeteredWifi: Boolean? = null
    @Volatile private var lastNetworkInternet = false
    @Volatile private var lastNetworkValidated = false
    private var changedDefaultNetwork = false

    private val appInstance: BiliDanmakuApp
        get() = application as BiliDanmakuApp

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network == activeNetwork) return
            changedDefaultNetwork = activeNetwork != null
            activeNetwork = network
            lastNetworkInternet = false
            lastNetworkValidated = false
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (network != activeNetwork) return
            val internet = networkCapabilities.hasInternetAccess()
            val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val allowed = networkCapabilities.allowsWifiOnlyVideo()
            val engine = appInstance.engine
            val reason = when {
                internet && !lastNetworkInternet ->
                    if (changedDefaultNetwork) "network_switched" else "network_available"
                !internet && lastNetworkInternet -> "network_lost"
                internet && validated && !lastNetworkValidated && engine.isNetworkPollingOffline() -> "network_available"
                lastUnmeteredWifi != null && lastUnmeteredWifi != allowed -> "wifi_state_changed"
                else -> null
            }
            lastNetworkInternet = internet
            lastNetworkValidated = validated
            lastUnmeteredWifi = allowed
            if (internet) changedDefaultNetwork = false
            if (reason != null && engine.isRunning()) {
                appInstance.logger.info("FGS", "Network event ($reason); probing active WS and waking checks")
                engine.triggerNetworkChanged(reason)
            }
        }

        override fun onLost(network: Network) {
            if (activeNetwork != network) return
            activeNetwork = null
            lastNetworkInternet = false
            lastNetworkValidated = false
            lastUnmeteredWifi = false
            changedDefaultNetwork = false
            if (appInstance.engine.isRunning()) {
                appInstance.logger.info("FGS", "Default network lost; signaling active WS check")
                appInstance.engine.triggerNetworkChanged("network_lost")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        cachedConfig = appInstance.configStore.loadConfig()

        wakeLock = runCatching {
            getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BiliDanmaku::RecorderWakeLock")
                ?.apply { setReferenceCounted(false) }
        }.onFailure { appInstance.logger.warn("FGS", "无法创建唤醒锁：${it.message}") }.getOrNull()

        @Suppress("DEPRECATION")
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            wm?.createWifiLock(wifiMode, "BiliDanmaku::RecorderWifiLock")?.apply {
                setReferenceCounted(false)
            }
        }.getOrNull()

        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            activeNetwork = cm.activeNetwork
            val initialCapabilities = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            lastNetworkInternet = initialCapabilities?.hasInternetAccess() == true
            lastNetworkValidated = initialCapabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            lastUnmeteredWifi = initialCapabilities?.allowsWifiOnlyVideo()
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }

        appInstance.engine.onAutoStopped = {
            serviceScope.launch {
                commandMutex.withLock {
                    if (!appInstance.engine.isRunning()) {
                        expectedActive = false
                        KeepAliveAlarmReceiver.cancel(this@RecorderForegroundService)
                        releaseWakeLock()
                        stopForegroundCompat()
                        stopSelfResult(latestStartId)
                    }
                }
            }
        }

        collectorJob = serviceScope.launch {
            appInstance.engine.snapshot.collectLatest { snap ->
                updateWakeLockForSnapshot(snap)
                updateNotification(snap)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_CAPTURE, ACTION_MARK -> {
                if (!appInstance.engine.isRunning()) {
                    if (!expectedActive) stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    val result = if (intent.action == ACTION_CAPTURE) appInstance.engine.captureNow() else appInstance.engine.markNow()
                    android.widget.Toast.makeText(this@RecorderForegroundService, result, android.widget.Toast.LENGTH_SHORT).show()
                }
                return START_STICKY
            }
            ACTION_STOP -> {
                val seq = ++commandSeq
                expectedActive = false
                KeepAliveAlarmReceiver.cancel(this)
                serviceScope.launch {
                    commandMutex.withLock {
                        if (seq != commandSeq || expectedActive) return@withLock
                        runCatching { appInstance.engine.stopEngine() }
                            .onFailure { appInstance.logger.error("FGS", "Stop engine failed", it) }
                        if (seq != commandSeq || expectedActive || appInstance.engine.isRunning()) return@withLock
                        releaseWakeLock()
                        stopForegroundCompat()
                        stopSelfResult(latestStartId)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_REFRESH_LOCKS -> {
                cachedConfig = appInstance.configStore.loadConfig()
                val snap = appInstance.engine.snapshot.value
                updateWakeLockForSnapshot(snap, renewTimeout = true)
                updateNotification(snap)
                return if (appInstance.engine.isRunning()) START_STICKY else START_NOT_STICKY
            }
            ACTION_RESTART -> {
                val seq = ++commandSeq
                expectedActive = true
                cachedConfig = appInstance.configStore.loadConfig()
                val snap = appInstance.engine.snapshot.value
                if (!enterForeground(snap, startId)) return START_NOT_STICKY
                KeepAliveAlarmReceiver.scheduleNext(this, max(30_000L, cachedConfig.pollIntervalSec * 1000L))
                serviceScope.launch {
                    commandMutex.withLock {
                        if (seq != commandSeq || !expectedActive) return@withLock
                        runCatching { appInstance.engine.restartEngine() }
                            .onFailure { appInstance.logger.error("FGS", "Restart engine failed", it) }
                        if (seq != commandSeq || !expectedActive) return@withLock
                        if (appInstance.engine.isRunning()) {
                            updateWakeLockForSnapshot(appInstance.engine.snapshot.value, renewTimeout = true)
                        } else {
                            expectedActive = false
                            KeepAliveAlarmReceiver.cancel(this@RecorderForegroundService)
                            releaseWakeLock()
                            stopForegroundCompat()
                            stopSelfResult(latestStartId)
                        }
                    }
                }
                return START_STICKY
            }
            else -> {
                val seq = ++commandSeq
                expectedActive = true
                cachedConfig = appInstance.configStore.loadConfig()
                val snap = appInstance.engine.snapshot.value
                if (!enterForeground(snap, startId)) return START_NOT_STICKY
                KeepAliveAlarmReceiver.scheduleNext(this, max(30_000L, cachedConfig.pollIntervalSec * 1000L))
                serviceScope.launch {
                    commandMutex.withLock {
                        if (seq != commandSeq || !expectedActive) return@withLock
                        val started = runCatching { appInstance.engine.startEngine() }
                            .onFailure { appInstance.logger.error("FGS", "Start engine failed", it) }
                            .getOrDefault(false)
                        if (seq != commandSeq || !expectedActive) return@withLock
                        if (!started && !appInstance.engine.isRunning()) {
                            expectedActive = false
                            KeepAliveAlarmReceiver.cancel(this@RecorderForegroundService)
                            releaseWakeLock()
                            stopForegroundCompat()
                            stopSelfResult(latestStartId)
                        } else {
                            updateWakeLockForSnapshot(appInstance.engine.snapshot.value, renewTimeout = true)
                        }
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        appInstance.logger.warn("FGS", "Foreground service timeout triggered; finalizing and stopping")
        val seq = ++commandSeq
        expectedActive = false
        KeepAliveAlarmReceiver.cancel(this)
        serviceScope.launch {
            commandMutex.withLock {
                runCatching { appInstance.engine.stopEngine() }
                    .onFailure { appInstance.logger.error("FGS", "Timeout stop engine failed", it) }
                if (seq == commandSeq && !expectedActive && !appInstance.engine.isRunning()) {
                    releaseWakeLock()
                    stopForegroundCompat()
                    stopSelf(startId)
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (appInstance.configStore.isDesiredRunning()) {
            KeepAliveAlarmReceiver.scheduleNext(this, max(30_000L, cachedConfig.pollIntervalSec * 1000L))
            appInstance.logger.info("FGS", "App task removed from recents while monitoring active; keep-alive alarm armed")
        }
    }

    override fun onDestroy() {
        appInstance.engine.onAutoStopped = null
        collectorJob?.cancel()
        if (networkCallbackRegistered) {
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        releaseWakeLock()
        if (appInstance.engine.isRunning()) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { appInstance.engine.haltForServiceDestroy() }
                    .onFailure { appInstance.logger.error("FGS", "停止录制失败", it) }
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun enterForeground(snap: EngineSnapshot, startId: Int): Boolean {
        if (foreground) return true
        return try {
            appInstance.ensureNotificationChannel()
            startForegroundCompat(buildNotification(snap))
            foreground = true
            true
        } catch (e: RuntimeException) {
            appInstance.logger.error("FGS", "系统拒绝前台录制", e)
            appInstance.reportRecorderFailure("系统拒绝前台录制，请检查通知设置后重试")
            expectedActive = false
            KeepAliveAlarmReceiver.cancel(this)
            stopSelfResult(startId)
            false
        }
    }

    private var foreground = false

    private fun startForegroundCompat(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun stopForegroundCompat() {
        foreground = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            .onFailure { appInstance.logger.warn("FGS", "无法撤下通知：${it.message}") }
    }

    private fun ensureWakeLockRenewLoop() {
        if (wakeLockRenewJob?.isActive == true) return
        wakeLockRenewJob = serviceScope.launch {
            while (isActive) {
                delay(4L * 3600_000L)
                val snap = appInstance.engine.snapshot.value
                if (snap.remuxingCount == 0 && (!snap.running || (!snap.isRecordingAny && !cachedConfig.wakeLockWhileWaiting))) {
                    break
                }
                wakeLock?.let { wl ->
                    val ok = runCatching {
                        wl.acquire(12L * 3600_000L)
                        wl.isHeld
                    }.getOrDefault(false)
                    if (ok) {
                        appInstance.logger.info("FGS", "Renewed PARTIAL_WAKE_LOCK timeout")
                    } else {
                        appInstance.logger.warn("FGS", "Failed to renew PARTIAL_WAKE_LOCK")
                    }
                }
            }
        }
    }

    private fun updateWakeLockForSnapshot(snap: EngineSnapshot, renewTimeout: Boolean = false) {
        val cfg = cachedConfig
        val shouldHold = snap.remuxingCount > 0 || (snap.running && (snap.isRecordingAny || cfg.wakeLockWhileWaiting))
        val wl = wakeLock
        val wf = wifiLock
        if (shouldHold) {
            if (wl != null && (!wl.isHeld || renewTimeout)) {
                val wasHeld = wl.isHeld
                runCatching {
                    wl.acquire(12L * 3600_000L)
                    wl.isHeld
                }.onSuccess { held ->
                    if (held && !wasHeld) {
                        appInstance.logger.info("FGS", "Acquired PARTIAL_WAKE_LOCK")
                    } else if (!held) {
                        appInstance.logger.warn("FGS", "PARTIAL_WAKE_LOCK acquire returned without holding lock")
                    }
                }.onFailure { err ->
                    appInstance.logger.warn("FGS", "Failed to acquire PARTIAL_WAKE_LOCK: ${err.message}")
                }
            }
            if (wl?.isHeld == true) {
                ensureWakeLockRenewLoop()
            }
            if (wf != null && !wf.isHeld) {
                runCatching {
                    wf.acquire()
                    wf.isHeld
                }.onSuccess { held ->
                    if (held) {
                        appInstance.logger.info("FGS", "Acquired WifiLock")
                    } else {
                        appInstance.logger.warn("FGS", "WifiLock acquire returned without holding lock")
                    }
                }.onFailure { err ->
                    appInstance.logger.warn("FGS", "Failed to acquire WifiLock: ${err.message}")
                }
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = null
        val wl = wakeLock
        if (wl != null && wl.isHeld) {
            runCatching { wl.release() }
            appInstance.logger.info("FGS", "Released PARTIAL_WAKE_LOCK")
        }
        val wf = wifiLock
        if (wf != null && wf.isHeld) {
            runCatching { wf.release() }
            appInstance.logger.info("FGS", "Released WifiLock")
        }
    }

    private fun updateNotification(snap: EngineSnapshot) {
        if (!snap.running && !appInstance.engine.isRunning()) return
        if (!foreground) return
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildNotification(snap))
        } catch (e: RuntimeException) {
            appInstance.logger.error("FGS", "录制通知更新失败", e)
        }
    }

    private fun buildNotification(snap: EngineSnapshot): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RecorderForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title: String
        val text: String
        val firstSession = snap.activeSessions.firstOrNull()
        if (firstSession != null) {
            val danmakuRooms = snap.activeSessions.filter { it.danmakuEnabled }
            val videoRooms = snap.activeSessions.filter { it.videoEnabled }
            val tracks = mutableListOf<String>()
            if (danmakuRooms.isNotEmpty()) {
                val state = when {
                    danmakuRooms.all { it.connected } -> "正常"
                    snap.isRecordingDanmakuAny -> "部分重连"
                    else -> "连接/重连"
                }
                tracks.add("弹幕 ${snap.totalDanmaku} ($state)")
            }
            if (videoRooms.isNotEmpty()) {
                val mb = String.format(java.util.Locale.CHINA, "%.1f", snap.totalVideoBytes / 1048576.0)
                val states = videoRooms.map { it.videoStateText }.filter { it.isNotBlank() }.distinct()
                tracks.add("视频 ${mb}MB / ${states.joinToString("、").ifBlank { "连接中" }}")
            }
            title = if (snap.isRecordingDanmakuAny || snap.isRecordingVideoAny) {
                "正在录制 · ${firstSession.userName}"
            } else {
                "直播监控 · ${firstSession.userName}"
            }
            text = tracks.joinToString(" | ")
        } else if (snap.networkOffline) {
            val wakeLabel = if (wakeLock?.isHeld == true) "开" else "关"
            title = "监控待机中 · 等待网络"
            text = "网络暂不可用，恢复后自动继续检查（唤醒锁$wakeLabel）"
        } else {
            val cfg = cachedConfig
            val firstRoom = cfg.rooms.firstOrNull {
                it.enabled && ((cfg.recordDanmaku && it.recordDanmaku) || (cfg.recordVideo && it.recordVideo))
            }
            val name = firstRoom?.alias?.ifBlank { "房间 ${firstRoom.roomId}" } ?: "监听中"
            val wakeLabel = if (wakeLock?.isHeld == true) "开" else "关"
            title = "监控待机中 · $name"
            text = "等开播（每 ${cfg.pollIntervalSec}s 检查 · 唤醒锁$wakeLabel）"
        }

        return NotificationCompat.Builder(this, BiliDanmakuApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_danmaku)
            .setContentTitle("口袋切片机 · $title")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_bookmark_pin, "打点", PendingIntent.getService(this, 3,
                Intent(this, RecorderForegroundService::class.java).setAction(ACTION_MARK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .apply {
                if ((snap.activeConfig?.replayMinutes ?: 0)>0 && snap.isRecordingVideoAny)
                    addAction(R.drawable.ic_replay_capture,"抓拍",PendingIntent.getService(this@RecorderForegroundService,4,
                        Intent(this@RecorderForegroundService,RecorderForegroundService::class.java).setAction(ACTION_CAPTURE),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
            .addAction(R.drawable.ic_record_stop, "停止并保存", stopPi)
            .build()
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        const val ACTION_CAPTURE = "com.mumaomeme.bilidanmaku.ACTION_CAPTURE"
        const val ACTION_MARK = "com.mumaomeme.bilidanmaku.ACTION_MARK"
        const val ACTION_START = "com.mumaomeme.bilidanmaku.ACTION_START"
        const val ACTION_STOP = "com.mumaomeme.bilidanmaku.ACTION_STOP"
        const val ACTION_RESTART = "com.mumaomeme.bilidanmaku.ACTION_RESTART"
        const val ACTION_REFRESH_LOCKS = "com.mumaomeme.bilidanmaku.ACTION_REFRESH_LOCKS"

        fun start(context: Context) {
            val intent = Intent(context, RecorderForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecorderForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun restart(context: Context) {
            val intent = Intent(context, RecorderForegroundService::class.java).apply {
                action = ACTION_RESTART
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun refreshLocks(context: Context) {
            val intent = Intent(context, RecorderForegroundService::class.java).apply {
                action = ACTION_REFRESH_LOCKS
            }
            runCatching { context.startService(intent) }
        }
    }
}
