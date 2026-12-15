package com.mumaomeme.bilidanmaku.core

class DiagnosticTapCounter(
    private val requiredTaps: Int = 5,
    private val resetWindowMs: Long = 2_500L,
) {
    data class TapResult(
        val tapCount: Int,
        val remainingTaps: Int,
        val unlocked: Boolean,
    )

    private var count: Int = 0
    private var firstTapAtMs = 0L
    private var lastTapAtMs: Long = 0L

    @Synchronized
    fun registerTap(nowMs: Long): TapResult {
        if (count > 0 && (nowMs < lastTapAtMs || nowMs - firstTapAtMs > resetWindowMs)) {
            count = 0
        }
        if (count == 0) firstTapAtMs = nowMs
        lastTapAtMs = nowMs
        count += 1
        return if (count >= requiredTaps) {
            val hitCount = count
            reset()
            TapResult(tapCount = hitCount, remainingTaps = 0, unlocked = true)
        } else {
            TapResult(
                tapCount = count,
                remainingTaps = (requiredTaps - count).coerceAtLeast(0),
                unlocked = false,
            )
        }
    }

    @Synchronized
    fun reset() {
        count = 0
        firstTapAtMs = 0L
        lastTapAtMs = 0L
    }
}
