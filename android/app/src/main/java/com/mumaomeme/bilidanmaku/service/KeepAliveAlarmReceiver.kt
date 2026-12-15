package com.mumaomeme.bilidanmaku.service

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.ApplicationExitInfo
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.mumaomeme.bilidanmaku.BiliDanmakuApp
import kotlin.math.max

class KeepAliveAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_WAKEUP) return
        val app = context.applicationContext as? BiliDanmakuApp ?: return
        if (!app.configStore.isDesiredRunning()) {
            cancel(context)
            return
        }

        val cfg = app.configStore.loadConfig()
        val intervalMs = max(30_000L, cfg.pollIntervalSec * 1000L)

        if (app.engine.isRunning()) {
            scheduleNext(context, intervalMs)
            app.engine.triggerImmediateWakeup("alarm")
        } else {
            val sinceMs = app.configStore.desiredRunningUpdatedAtMs()
            if (wasLastExitUserRequested(context, sinceMs)) {
                app.logger.info("Alarm", "Last exit was user-requested; clearing desired_running and cancelling alarm")
                app.configStore.trySetDesiredRunning(false)
                cancel(context)
                return
            }

            val reasonLabel = describeLastExitReason(context, sinceMs) ?: "UNKNOWN"
            app.logger.warn("Alarm", "Alarm wakeup detected process died ($reasonLabel); attempting background resume")
            scheduleNext(context, intervalMs)
            runCatching {
                RecorderForegroundService.start(context)
            }.onFailure { err ->
                app.logger.warn("Alarm", "Background FGS resume blocked by OS: ${err.message}")
            }
        }
    }

    companion object {
        const val ACTION_WAKEUP = "com.mumaomeme.bilidanmaku.ACTION_ALARM_WAKEUP"
        private const val REQUEST_CODE = 2001

        private fun buildPendingIntent(context: Context, flags: Int): PendingIntent? {
            val intent = Intent(context, KeepAliveAlarmReceiver::class.java).apply {
                action = ACTION_WAKEUP
            }
            return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
        }

        fun scheduleNext(context: Context, delayMs: Long) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(30_000L)
                val pi = buildPendingIntent(
                    context,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ) ?: return
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = buildPendingIntent(
                    context,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
                )
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            }
        }

        private fun findLatestExitInfoSince(context: Context, sinceMs: Long): ApplicationExitInfo? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val history = am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
            return if (sinceMs > 0L) {
                history.firstOrNull { it.timestamp >= sinceMs - 5_000L }
            } else {
                history.firstOrNull()
            }
        }

        fun wasLastExitUserRequested(context: Context, sinceMs: Long = 0L): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            return runCatching {
                val latest = findLatestExitInfoSince(context, sinceMs) ?: return false
                latest.reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        latest.reason == ApplicationExitInfo.REASON_USER_STOPPED)
            }.getOrDefault(false)
        }

        fun describeLastExitReason(context: Context, sinceMs: Long = 0L): String? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            return runCatching {
                val latest = findLatestExitInfoSince(context, sinceMs) ?: return null
                when {
                    latest.reason == ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        latest.reason == ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
                    latest.reason == ApplicationExitInfo.REASON_CRASH -> "CRASH"
                    latest.reason == ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                    latest.reason == ApplicationExitInfo.REASON_ANR -> "ANR"
                    latest.reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                    latest.reason == ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        latest.reason == ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                    latest.reason == ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                    latest.reason == ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                    latest.reason == ApplicationExitInfo.REASON_OTHER -> "OTHER"
                    else -> "REASON_${latest.reason}"
                }
            }.getOrNull()
        }
    }
}
