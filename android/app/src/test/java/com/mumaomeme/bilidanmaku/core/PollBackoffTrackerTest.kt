package com.mumaomeme.bilidanmaku.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class PollBackoffTrackerTest {

    @Test
    fun exponentialBackoffScalesAndCapsAt300sAndRespectsLargeBase() {
        val tracker = PollBackoffTracker(baseIntervalMs = 30_000L)
        assertEquals(30_000L, tracker.computeBackoffMs())

        val o1 = tracker.onPollFailure(UnknownHostException("api.live.bilibili.com"), 1_000L)
        assertEquals(60_000L, o1.nextDelayMs)
        val o2 = tracker.onPollFailure(UnknownHostException("api.live.bilibili.com"), 61_000L)
        assertEquals(120_000L, o2.nextDelayMs)
        val o3 = tracker.onPollFailure(UnknownHostException("api.live.bilibili.com"), 181_000L)
        assertEquals(240_000L, o3.nextDelayMs)
        val o4 = tracker.onPollFailure(UnknownHostException("api.live.bilibili.com"), 421_000L)
        assertEquals(300_000L, o4.nextDelayMs)
        val o5 = tracker.onPollFailure(UnknownHostException("api.live.bilibili.com"), 721_000L)
        assertEquals(300_000L, o5.nextDelayMs)

        val largeBase = PollBackoffTracker(baseIntervalMs = 600_000L)
        assertEquals(600_000L, largeBase.computeBackoffMs())
        val largeOut = largeBase.onPollFailure(ConnectException("timeout"), 1_000L)
        assertEquals(600_000L, largeOut.nextDelayMs)
        val offlineDecision = largeBase.onSystemOffline(1_000L)
        assertTrue(offlineDecision.shouldLog)
        assertEquals(600_000L, largeBase.nextWaitMs(1_000L))
    }

    @Test
    fun networkOutageErrorsClassifyDeduplicateAndRecoverCleanly() {
        val tracker = PollBackoffTracker(
            baseIntervalMs = 30_000L,
            summaryLogIntervalMs = 15L * 60_000L,
        )

        val first = tracker.onPollFailure(IOException("wrap", UnknownHostException("api.live.bilibili.com")), 10_000L)
        assertTrue(first.isNetworkOutage)
        assertFalse(first.shouldFallbackDirectPoll)
        assertTrue(first.log.shouldLog)
        assertEquals("WARN", first.log.level)
        assertTrue(first.log.message.contains("无法解析"))

        // Repeated failures within 15 min are suppressed
        val second = tracker.onPollFailure(UnknownHostException("api.live.bilibili.com"), 70_000L)
        assertTrue(second.isNetworkOutage)
        assertFalse(second.shouldFallbackDirectPoll)
        assertEquals(PollLogDecision.NONE, second.log)

        // Switching to another network error type within 15 min? Wait: kind changed DNS -> NETWORK, logs once
        val connectErr = tracker.onPollFailure(ConnectException("Network unreachable"), 200_000L)
        assertTrue(connectErr.isNetworkOutage)
        assertFalse(connectErr.shouldFallbackDirectPoll)
        assertTrue(connectErr.log.shouldLog)

        // SocketTimeoutException within 15 min of NETWORK kind is suppressed
        val timeoutErr = tracker.onPollFailure(SocketTimeoutException("read timed out"), 500_000L)
        assertTrue(timeoutErr.isNetworkOutage)
        assertFalse(timeoutErr.shouldFallbackDirectPoll)
        assertEquals(PollLogDecision.NONE, timeoutErr.log)

        // After 15 min, emits periodic summary
        val summary = tracker.onPollFailure(SocketTimeoutException("read timed out"), 200_000L + 15L * 60_000L)
        assertTrue(summary.log.shouldLog)
        assertEquals("WARN", summary.log.level)
        assertTrue(summary.log.message.contains("连续失败 5 次"))

        // Recovery logs INFO and resets backoff
        val recovery = tracker.onPollSuccess(200_000L + 16L * 60_000L)
        assertTrue(recovery.shouldLog)
        assertEquals("INFO", recovery.level)
        assertTrue(recovery.message.contains("恢复正常"))
        assertEquals(0, tracker.consecutiveFailures)
        assertFalse(tracker.isNetworkUnavailable)
        assertEquals(30_000L, tracker.computeBackoffMs())
        assertEquals(PollLogDecision.NONE, tracker.onPollSuccess(200_000L + 17L * 60_000L))
    }

    @Test
    fun systemOfflineDeduplicatesLogsAndWakesOnNetworkSignal() {
        val tracker = PollBackoffTracker(
            baseIntervalMs = 30_000L,
            offlineIdleWaitMs = 180_000L,
            summaryLogIntervalMs = 15L * 60_000L,
        )

        val d1 = tracker.onSystemOffline(10_000L)
        assertTrue(d1.shouldLog)
        assertEquals("INFO", d1.level)
        assertTrue(tracker.isNetworkUnavailable)
        assertTrue(tracker.isBackingOff())
        assertEquals(180_000L, tracker.nextWaitMs(10_000L))

        val d2 = tracker.onSystemOffline(190_000L)
        assertEquals(PollLogDecision.NONE, d2)

        val d3 = tracker.onSystemOffline(10_000L + 15L * 60_000L)
        assertTrue(d3.shouldLog)
        assertEquals("INFO", d3.level)

        tracker.onNetworkAvailableSignal()
        assertEquals(180_000L, tracker.nextWaitMs(10_000L + 15L * 60_000L + 1_000L))
        // Because nextAttemptAllowedAtMs was cleared, nextWakeup check allows immediate wakeup
        assertFalse(tracker.shouldIgnoreWakeup("alarm", 10_000L + 15L * 60_000L + 1_000L))
    }

    @Test
    fun alarmWakeupRespectsBackoffWhileNetworkSignalsNeverIgnored() {
        val tracker = PollBackoffTracker(baseIntervalMs = 30_000L)
        tracker.onPollFailure(UnknownHostException("host"), 1_000L) // next allowed = 61_000L

        assertTrue(tracker.shouldIgnoreWakeup("alarm", 31_000L))
        assertTrue(tracker.shouldIgnoreWakeup("alarm", 60_999L))
        assertFalse(tracker.shouldIgnoreWakeup("alarm", 61_000L))

        assertFalse(tracker.shouldIgnoreWakeup("network_lost", 10_000L))
        assertFalse(tracker.shouldIgnoreWakeup("network_switched", 10_000L))
        assertFalse(tracker.shouldIgnoreWakeup("network_available", 10_000L))
        // network_available cleared nextAttemptAllowedAtMs so subsequent alarm is not blocked
        assertFalse(tracker.shouldIgnoreWakeup("alarm", 10_500L))
    }

    @Test
    fun nonNetworkApiErrorAllowsDirectFallback() {
        val tracker = PollBackoffTracker(baseIntervalMs = 30_000L)
        val out = tracker.onPollFailure(BiliApiError("getStatusByUids", -412, "blocked"), 5_000L)
        assertFalse(out.isNetworkOutage)
        assertTrue(out.shouldFallbackDirectPoll)
        assertFalse(tracker.isNetworkUnavailable)
        assertTrue(tracker.isBackingOff())
        assertTrue(out.log.shouldLog)
        assertEquals("WARN", out.log.level)
    }

    @Test
    fun diagnosticTapCounterUnlocksOnFifthTapWithinWindowAndResetsAfterPause() {
        val counter = DiagnosticTapCounter(requiredTaps = 5, resetWindowMs = 2_500L)

        val t1 = counter.registerTap(1_000L)
        assertEquals(1, t1.tapCount)
        assertEquals(4, t1.remainingTaps)
        assertFalse(t1.unlocked)

        val t2 = counter.registerTap(1_300L)
        assertEquals(2, t2.tapCount)
        assertEquals(3, t2.remainingTaps)
        assertFalse(t2.unlocked)

        val t3 = counter.registerTap(1_600L)
        assertEquals(3, t3.tapCount)
        assertEquals(2, t3.remainingTaps)
        assertFalse(t3.unlocked)

        val t4 = counter.registerTap(1_900L)
        assertEquals(4, t4.tapCount)
        assertEquals(1, t4.remainingTaps)
        assertFalse(t4.unlocked)

        val t5 = counter.registerTap(2_200L)
        assertEquals(5, t5.tapCount)
        assertEquals(0, t5.remainingTaps)
        assertTrue(t5.unlocked)

        // Resets immediately after unlock
        val afterUnlock = counter.registerTap(2_300L)
        assertEquals(1, afterUnlock.tapCount)
        assertEquals(4, afterUnlock.remainingTaps)
        assertFalse(afterUnlock.unlocked)

        // Pause exceeding resetWindowMs resets back to 1
        counter.registerTap(2_600L) // count 2
        val afterPause = counter.registerTap(5_200L) // delta 2600 > 2500
        assertEquals(1, afterPause.tapCount)
        assertEquals(4, afterPause.remainingTaps)
        assertFalse(afterPause.unlocked)
    }

    @Test
    fun diagnosticTapCounterRequiresTheWholeGroupAndHonorsManualReset() {
        val counter = DiagnosticTapCounter()
        repeat(5) { assertFalse(counter.registerTap(it * 1_000L).unlocked) }
        counter.reset()
        repeat(4) { assertFalse(counter.registerTap(10_000L + it * 600L).unlocked) }
        assertTrue(counter.registerTap(12_500L).unlocked)
        repeat(4) { counter.registerTap(13_000L + it * 100L) }
        counter.reset()
        assertEquals(1, counter.registerTap(13_500L).tapCount)
        assertEquals(1, counter.registerTap(13_100L).tapCount)
    }
}
