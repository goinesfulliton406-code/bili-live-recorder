package com.mumaomeme.bilidanmaku

import android.app.Application
import android.content.Context
import com.mumaomeme.bilidanmaku.core.LastCrashLog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import com.mumaomeme.bilidanmaku.core.AndroidEmoteFetcher
import com.mumaomeme.bilidanmaku.core.BatchFileEntry
import com.mumaomeme.bilidanmaku.core.BiliApiClient
import com.mumaomeme.bilidanmaku.core.ConfigStore
import com.mumaomeme.bilidanmaku.core.FileBatchController
import com.mumaomeme.bilidanmaku.core.FileBatchKind
import com.mumaomeme.bilidanmaku.core.RecorderEngine
import com.mumaomeme.bilidanmaku.core.RecorderLogger
import com.mumaomeme.bilidanmaku.core.RecordingFileMissingException
import com.mumaomeme.bilidanmaku.ui.LegacyStorageRequests
import com.mumaomeme.bilidanmaku.ui.MediaExportHelper
import com.mumaomeme.bilidanmaku.ui.UiPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

class BiliDanmakuApp : Application() {
    val syncConsent by lazy { com.mumaomeme.bilidanmaku.ui.SyncConsent(this) }
    @Volatile internal var verifiedAccount: Pair<String, String>? = null
    lateinit var configStore: ConfigStore
        private set
    lateinit var logger: RecorderLogger
        private set
    lateinit var engine: RecorderEngine
        private set

    private val fileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fileNotices = Channel<String>(Channel.UNLIMITED)
    internal val recordingFileNotices = fileNotices.receiveAsFlow()
    internal lateinit var fileBatches: FileBatchController
        private set
    internal lateinit var legacyStorageRequests: LegacyStorageRequests
        private set
    internal val sharedHttpClient: OkHttpClient by lazy { BiliApiClient.defaultApiClient() }
    internal val emoteFetcher: AndroidEmoteFetcher by lazy { AndroidEmoteFetcher(cacheDir, sharedHttpClient) }

    internal lateinit var crashLog: LastCrashLog
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        crashLog = LastCrashLog(
            filesDir, "${Build.MANUFACTURER} ${Build.MODEL}", Build.VERSION.SDK_INT,
            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            previous ?: Thread.UncaughtExceptionHandler { _, error -> throw error },
        )
        if (previous != null) Thread.setDefaultUncaughtExceptionHandler(crashLog)
    }

    override fun onCreate() {
        super.onCreate()
        UiPreferences(this).applyTheme()
        registerActivityLifecycleCallbacks(syncConsent)
        configStore = ConfigStore(filesDir)
        logger = RecorderLogger(configStore.logsDir)
        engine = RecorderEngine(
            configStore,
            logger,
            isUnmeteredWifi = ::isUnmeteredWifiConnected,
            hasInternetNetwork = ::hasInternetNetwork,
            pollClock = SystemClock::elapsedRealtime,
        )
        legacyStorageRequests = LegacyStorageRequests(File(cacheDir, "storage-requests"), configStore.videoDir, configStore.outputDir)
        fileBatches = FileBatchController(fileScope) { kind, entry ->
            when (kind) {
                FileBatchKind.EXPORT -> exportRecording(entry)
                FileBatchKind.DELETE -> {
                    val file = File(entry.absolutePath)
                    val deleted = if (entry.isVideo) engine.withRecordedVideoAccess(file, File::delete) else com.mumaomeme.bilidanmaku.core.PocketSession.delete(file)
                    if (!deleted && !file.exists()) throw RecordingFileMissingException()
                    check(deleted) { "无法删除文件" }
                }
            }
        }
        try {
            ensureNotificationChannel()
        } catch (e: RuntimeException) {
            logger.error("App", "无法创建录制通知频道，启动录制时重试", e)
        }
    }

    internal fun reportRecorderFailure(message: String) {
        fileNotices.trySend(message)
    }

    internal fun exportRecording(entry: BatchFileEntry): String {
        val file = File(entry.absolutePath)
        return if (entry.isVideo) {
            engine.withRecordedVideoAccess(file) { MediaExportHelper.exportVideoToDownloads(this, it) }
        } else {
            if (!file.isFile) throw RecordingFileMissingException()
            MediaExportHelper.exportXmlToDownloads(this, file)
        }
    }

    internal fun exportOneRecording(entry: BatchFileEntry) {
        fileScope.launch {
            val message = try {
                "已保存至 ${exportRecording(entry)}"
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                "保存失败：${err.message}"
            }
            fileNotices.trySend(message)
        }
    }

    internal fun exportStagedAss(stagedAss: File) {
        fileScope.launch {
            val message = try {
                check(stagedAss.isFile) { "ASS 临时文件已过期，请重新生成" }
                "已导出至 ${MediaExportHelper.exportAssToDownloads(this@BiliDanmakuApp, stagedAss)}"
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                "导出 ASS 失败：${err.message}"
            } finally {
                stagedAss.delete()
                stagedAss.parentFile?.delete()
            }
            fileNotices.trySend(message)
        }
    }

    internal fun saveQrToGallery(bitmap: Bitmap? = null, stagedQr: File? = null) {
        fileScope.launch {
            val message = try {
                val image = bitmap ?: stagedQr?.let { BitmapFactory.decodeFile(it.absolutePath) }
                check(image != null && MediaExportHelper.saveQrBitmapToGallery(this@BiliDanmakuApp, image) != null)
                "二维码已保存到相册 Pictures/BiliDanmaku"
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
                "保存到相册失败"
            } finally {
                stagedQr?.delete()
            }
            fileNotices.trySend(message)
        }
    }

    fun hasInternetNetwork(): Boolean = runCatching {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching true
        val network = manager.activeNetwork ?: return@runCatching false
        val caps = manager.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasInternetAccess()
    }.getOrDefault(true)

    fun isUnmeteredWifiConnected(): Boolean = runCatching {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        manager.getNetworkCapabilities(manager.activeNetwork)?.allowsWifiOnlyVideo() == true
    }.getOrDefault(false)

    internal fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = checkNotNull(getSystemService(NotificationManager::class.java)) { "通知服务不可用" }
            val channel = NotificationChannel(
                CHANNEL_ID,
                "口袋切片机 · 后台录制",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "后台监控 B 站直播间，按设置保存弹幕 XML 和直播视频"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "bili_danmaku_recorder_channel"
    }
}

internal fun NetworkCapabilities.hasInternetAccess(): Boolean =
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

internal fun NetworkCapabilities.allowsWifiOnlyVideo(): Boolean =
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
