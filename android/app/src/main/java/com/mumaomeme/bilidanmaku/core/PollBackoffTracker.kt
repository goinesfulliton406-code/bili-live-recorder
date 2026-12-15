package com.mumaomeme.bilidanmaku.core

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

data class PollLogDecision(
    val level: String,
    val message: String,
) {
    val shouldLog: Boolean get() = message.isNotEmpty()

    companion object {
        val NONE = PollLogDecision("", "")
    }
}

data class PollFailureOutcome(
    val isNetworkOutage: Boolean,
    val nextDelayMs: Long,
    val log: PollLogDecision,
    val shouldFallbackDirectPoll: Boolean,
)

class PollBackoffTracker(
    baseIntervalMs: Long,
    maxBackoffMs: Long = 300_000L,
    offlineIdleWaitMs: Long = 180_000L,
    private val summaryLogIntervalMs: Long = 15L * 60_000L,
) {
    private val baseMs = baseIntervalMs.coerceAtLeast(1_000L)
    private val maxMs = maxOf(baseMs, maxBackoffMs)
    private val offlineWaitMs = maxOf(baseMs, offlineIdleWaitMs)

    @Volatile
    var consecutiveFailures: Int = 0
        private set

    @Volatile
    var isNetworkUnavailable: Boolean = false
        private set

    @Volatile
    private var nextAttemptAllowedAtMs: Long = Long.MIN_VALUE

    private var loggedOutageStart: Boolean = false
    private var lastOutageKind: String = ""
    private var lastOutageLogAtMs: Long = 0L
    private var nonNetworkFailures: Int = 0

    @Synchronized
    fun isBackingOff(): Boolean = isNetworkUnavailable || consecutiveFailures > 0

    @Synchronized
    fun computeBackoffMs(): Long {
        if (consecutiveFailures <= 0) return baseMs
        val factor = 1L shl consecutiveFailures.coerceAtMost(4)
        return (baseMs * factor).coerceAtMost(maxMs)
    }

    @Synchronized
    fun nextWaitMs(nowMs: Long): Long {
        if (nextAttemptAllowedAtMs > nowMs) {
            return nextAttemptAllowedAtMs - nowMs
        }
        if (isNetworkUnavailable && consecutiveFailures == 0) {
            return offlineWaitMs
        }
        return computeBackoffMs()
    }

    fun canAttempt(nowMs: Long): Boolean = nowMs >= nextAttemptAllowedAtMs

    @Synchronized
    fun shouldIgnoreWakeup(reason: String, nowMs: Long): Boolean {
        return when (reason) {
            "network_available", "network_switched" -> {
                nextAttemptAllowedAtMs = Long.MIN_VALUE
                false
            }
            "network_lost" -> false
            "alarm" -> !canAttempt(nowMs)
            else -> false
        }
    }

    @Synchronized
    fun onNetworkAvailableSignal() {
        nextAttemptAllowedAtMs = Long.MIN_VALUE
    }

    @Synchronized
    fun resetIdle(nowMs: Long) {
        consecutiveFailures = 0
        nonNetworkFailures = 0
        isNetworkUnavailable = false
        loggedOutageStart = false
        lastOutageKind = ""
        lastOutageLogAtMs = 0L
        nextAttemptAllowedAtMs = nowMs + baseMs
    }

    @Synchronized
    fun onSystemOffline(nowMs: Long): PollLogDecision {
        isNetworkUnavailable = true
        nextAttemptAllowedAtMs = nowMs + offlineWaitMs
        if (!loggedOutageStart || lastOutageKind != "NO_NETWORK") {
            loggedOutageStart = true
            lastOutageKind = "NO_NETWORK"
            lastOutageLogAtMs = nowMs
            return PollLogDecision("INFO", "当前无可用网络，已暂停高频轮询并等待恢复")
        }
        if (nowMs - lastOutageLogAtMs >= summaryLogIntervalMs) {
            lastOutageLogAtMs = nowMs
            return PollLogDecision("INFO", "当前仍无可用网络，继续等待网络恢复")
        }
        return PollLogDecision.NONE
    }

    @Synchronized
    fun onPollFailure(err: Throwable, nowMs: Long): PollFailureOutcome {
        val networkCause = findNetworkOutageCause(err)
        val isNetworkOutage = networkCause != null
        val kind: String
        val summary: String
        when (networkCause) {
            is UnknownHostException -> {
                kind = "DNS"
                summary = "无法解析 B 站域名（网络未连接或系统限制了后台联网），已降低轮询频率等待恢复"
            }
            is ConnectException,
            is NoRouteToHostException,
            is SocketTimeoutException,
            is SocketException,
            is InterruptedIOException,
            is SSLException -> {
                kind = "NETWORK"
                summary = "网络连接暂时不可用（${networkCause.javaClass.simpleName}），已降低轮询频率等待恢复"
            }
            else -> {
                kind = "OTHER"
                summary = ""
            }
        }

        consecutiveFailures += 1
        val delayMs = computeBackoffMs()
        nextAttemptAllowedAtMs = nowMs + delayMs
        isNetworkUnavailable = isNetworkOutage

        val log = if (isNetworkOutage) {
            nonNetworkFailures = 0
            if (!loggedOutageStart || lastOutageKind != kind) {
                loggedOutageStart = true
                lastOutageKind = kind
                lastOutageLogAtMs = nowMs
                PollLogDecision("WARN", "$summary（下次重试 ${delayMs / 1000L}s 后）")
            } else if (nowMs - lastOutageLogAtMs >= summaryLogIntervalMs) {
                lastOutageLogAtMs = nowMs
                PollLogDecision("WARN", "网络仍不可用（已连续失败 ${consecutiveFailures} 次），继续低频等待恢复")
            } else {
                PollLogDecision.NONE
            }
        } else {
            nonNetworkFailures += 1
            if (nonNetworkFailures <= 3 || lastOutageKind != "OTHER" || (nowMs - lastOutageLogAtMs >= summaryLogIntervalMs)) {
                loggedOutageStart = true
                lastOutageKind = "OTHER"
                lastOutageLogAtMs = nowMs
                PollLogDecision(
                    "WARN",
                    "直播间状态轮询失败（第 ${nonNetworkFailures} 次，${delayMs / 1000L}s 后重试）：${err.message ?: err.javaClass.simpleName}",
                )
            } else {
                PollLogDecision.NONE
            }
        }

        return PollFailureOutcome(
            isNetworkOutage = isNetworkOutage,
            nextDelayMs = delayMs,
            log = log,
            shouldFallbackDirectPoll = !isNetworkOutage,
        )
    }

    @Synchronized
    fun onPollSuccess(nowMs: Long): PollLogDecision {
        val hadOutage = isNetworkUnavailable
        val recoveredApi = nonNetworkFailures > 0
        val priorFailures = consecutiveFailures
        consecutiveFailures = 0
        nonNetworkFailures = 0
        isNetworkUnavailable = false
        loggedOutageStart = false
        lastOutageKind = ""
        lastOutageLogAtMs = 0L
        nextAttemptAllowedAtMs = nowMs + baseMs
        if (recoveredApi) return PollLogDecision("INFO", "直播间状态接口已恢复正常")
        if (!hadOutage) return PollLogDecision.NONE
        val msg = if (priorFailures > 0) {
            "网络已恢复，直播间状态轮询恢复正常（此前连续失败 ${priorFailures} 次）"
        } else {
            "网络已恢复，直播间状态轮询恢复正常"
        }
        return PollLogDecision("INFO", msg)
    }

    companion object {
        private fun findNetworkOutageCause(err: Throwable): Throwable? =
            generateSequence(err) { it.cause }.firstOrNull {
                it is UnknownHostException ||
                    it is ConnectException ||
                    it is NoRouteToHostException ||
                    it is SocketTimeoutException ||
                    it is SocketException ||
                    it is InterruptedIOException ||
                    it is SSLException
            }

        fun isNetworkOutageError(err: Throwable): Boolean = findNetworkOutageCause(err) != null
    }
}
