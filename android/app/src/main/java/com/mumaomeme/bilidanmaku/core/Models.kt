package com.mumaomeme.bilidanmaku.core

data class RoomConfig(
    val roomId: Int,
    val uid: Long? = null,
    val alias: String = "",
    val enabled: Boolean = true,
    val recordDanmaku: Boolean = true,
    val recordVideo: Boolean = true,
)

data class AppConfig(
    val rooms: List<RoomConfig> = listOf(
        RoomConfig(roomId = 1967212929, uid = 1848752274L, alias = "沐毛Meme", enabled = true)
    ),
    val pollIntervalSec: Int = 30,
    val liveCheckIntervalSec: Int = 30,
    val offlineGraceChecks: Int = 2,
    val heartbeatIntervalSec: Int = 30,
    val reconnectInitialDelaySec: Int = 2,
    val reconnectMaxDelaySec: Int = 60,
    val recordGifts: Boolean = true,
    val recordSc: Boolean = true,
    val recordGuardAsGift: Boolean = true,
    val autoStopAfterLive: Boolean = true,
    val wakeLockWhileWaiting: Boolean = true,
    val logLevel: String = "INFO",
    val recordDanmaku: Boolean = true,
    val recordVideo: Boolean = false,
    val videoQualityQn: Int = 10000,
    val videoWifiOnly: Boolean = true,
    val videoMinFreeMb: Int = 2048,
    val replayMinutes: Int = 0,
    val videoSplitSizeMb: Int = 2048,
    val videoPreferAvc: Boolean = true,
    val videoOutputFormat: String = "flv",
    val videoKeepFlvAfterRemux: Boolean = false,
)

data class RoomStatus(
    val roomId: Int,
    val uid: Long,
    val userName: String,
    val title: String,
    val area: String,
    val parentArea: String,
    val liveStatus: Int, // 0=offline, 1=live, 2=carousel
    val liveStartTimeMs: Long?,
)

data class DanmuHost(
    val host: String,
    val port: Int,
    val wssPort: Int,
    val wsPort: Int,
) {
    fun wssUrl(): String = "wss://$host:$wssPort/sub"
}

data class DanmuInfo(
    val token: String,
    val hosts: List<DanmuHost>,
)

data class QrGenerateResult(
    val qrUrl: String,
    val qrcodeKey: String,
    val buvid3: String,
    val buvid4: String,
)

data class QrPollResult(
    val code: Int, // 0=confirmed, 86101=waiting, 86090=scanned, 86038=expired
    val message: String,
    val cookies: Map<String, String> = emptyMap(),
)

data class CookieVerifyResult(
    val configured: Boolean,
    val verified: Boolean,
    val isLogin: Boolean,
    val uname: String,
    val mid: Long,
    val message: String,
    val cookieKeys: List<String> = emptyList(),
)

data class RecordedFileInfo(
    val name: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
    val userName: String = "",
    val roomTitle: String = "",
)

data class VideoPlayInfo(
    val roomId: Int,
    val currentQn: Int,
    val acceptQn: List<Int>,
    val codecName: String,
    val urls: List<String>,
)

data class RecordedVideoInfo(
    val name: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
    val userName: String = "",
    val roomTitle: String = "",
    val format: String = if (name.endsWith(".mp4", ignoreCase = true)) "mp4" else "flv",
) {
    val isMp4: Boolean get() = format.equals("mp4", ignoreCase = true)
}

data class ActiveSessionInfo(
    val sessionKey: String,
    val roomId: Int,
    val userName: String,
    val roomTitle: String,
    val danmakuCount: Int,
    val scCount: Int,
    val giftCount: Int,
    val liveStartTimeMs: Long,
    val liveStartProvisional: Boolean,
    val connected: Boolean,
    val reconnectCount: Int,
    val lastError: String = "",
    val stagingFileBytes: Long = 0L,
    val danmakuEnabled: Boolean = true,
    val videoEnabled: Boolean = false,
    val videoRecording: Boolean = false,
    val videoStateText: String = "",
    val videoBytesWritten: Long = 0L,
    val videoBitrateKbps: Int = 0,
    val videoSegmentCount: Int = 0,
    val videoQualityLabel: String = "",
    val videoLastError: String = "",
    val videoStagingFileName: String? = null,
    val videoSegmentBytes: Long = 0L,
    val danmakuSegmentCount: Int = 0,
    val danmakuCurrentSegmentCount: Int = 0,
    val videoSplitting: Boolean = false,
    val danmakuSplitting: Boolean = false,
    val danmakuReady: Boolean = false,
    val videoReady: Boolean = false,
    val isCutting: Boolean = false,
    val replayMinutes: Int = 0,
) {
    fun canCut(mode: CutMode): Boolean = !isCutting && (replayMinutes==0 || mode==CutMode.DANMAKU_SNAPSHOT) && when (mode) {
        CutMode.VIDEO_ONLY -> videoReady
        CutMode.DANMAKU_SPLIT, CutMode.DANMAKU_SNAPSHOT -> danmakuReady
        CutMode.BOTH_SYNC -> videoReady || danmakuReady
    }
}

enum class CutMode {
    VIDEO_ONLY,
    DANMAKU_SPLIT,
    DANMAKU_SNAPSHOT,
    BOTH_SYNC,
}

enum class CutStatus {
    SEAMLESS,
    RECONNECT_SPLIT,
    SAVED_ON_STOP_OR_PAUSE,
    SAVED_ON_DISCONNECT,
    FAILED,
}

internal class CutOperation {
    private enum class State { WAITING, COMMITTING, STOPPED }
    private var state = State.WAITING
    private var onStopWaiting: (() -> Unit)? = null

    @Synchronized
    fun registerWait(onStop: () -> Unit): Boolean {
        if (state != State.WAITING) return false
        onStopWaiting = onStop
        return true
    }

    @Synchronized
    fun beginCommit(): Boolean {
        if (state == State.STOPPED) return false
        state = State.COMMITTING
        onStopWaiting = null
        return true
    }

    fun stopWaiting() {
        val cancel = synchronized(this) {
            if (state != State.WAITING) return
            state = State.STOPPED
            onStopWaiting.also { onStopWaiting = null }
        }
        cancel?.invoke()
    }
}

data class CutResult(
    val roomId: Int,
    val userName: String,
    val mode: CutMode,
    val videoFile: java.io.File? = null,
    val videoAutoRemuxQueued: Boolean = false,
    val xmlFile: java.io.File? = null,
    val videoError: String = "",
    val xmlError: String = "",
    val status: CutStatus = if (videoFile != null || xmlFile != null) CutStatus.SEAMLESS else CutStatus.FAILED,
) {
    val hasAnyFile: Boolean get() = videoFile != null || xmlFile != null
    val allTracksSaved: Boolean get() = hasAnyFile && videoError.isEmpty() && xmlError.isEmpty()
}

data class RoomLiveSnapshot(
    val roomId: Int,
    val uid: Long?,
    val userName: String,
    val title: String,
    val area: String,
    val liveStatus: Int,
    val liveStartTimeMs: Long?,
    val recording: Boolean,
    val danmakuCount: Int = 0,
    val scCount: Int = 0,
    val giftCount: Int = 0,
    val error: String = "",
)

data class EngineSnapshot(
    val running: Boolean = false,
    val startedAtMs: Long? = null,
    val isRecordingAny: Boolean = false,
    val activeSessions: List<ActiveSessionInfo> = emptyList(),
    val totalDanmaku: Int = 0,
    val totalSc: Int = 0,
    val totalGift: Int = 0,
    val statusText: String = "未启动",
    val totalVideoBytes: Long = 0L,
    val isRecordingDanmakuAny: Boolean = false,
    val isRecordingVideoAny: Boolean = false,
    val videoRemuxPaths: Set<String> = emptySet(),
    val videoFilesRevision: Long = 0L,
    val xmlFilesRevision: Long = 0L,
    val activeConfig: AppConfig? = null,
    val activeCookiesFingerprint: String? = null,
    val networkOffline: Boolean = false,
) {
    val remuxingCount: Int get() = videoRemuxPaths.size
}

fun videoQualityName(qn: Int): String = when (qn) {
    10000 -> "原画"
    400 -> "蓝光"
    250 -> "超清"
    150 -> "高清"
    80 -> "流畅"
    else -> "QN $qn"
}
