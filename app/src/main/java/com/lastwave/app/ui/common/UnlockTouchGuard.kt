package com.lastwave.app.ui.common

import android.view.MotionEvent

/**
 * Absorbs accidental touches during the brief window right after the device wakes up
 * or unlocks (default 750 ms), so stray thumbs or accidental double-taps on the lock
 * transition never skip tracks, toggle likes, or tap buttons unintentionally.
 *
 * When an [MotionEvent.ACTION_DOWN] arrives inside the guard window, the entire gesture
 * sequence (subsequent MOVE / POINTER / UP / CANCEL events) is swallowed so Compose never
 * receives an orphaned UP or partial gesture. Once [bufferMs] has elapsed, the next fresh
 * [MotionEvent.ACTION_DOWN] passes through immediately with zero added latency.
 */
class UnlockTouchGuard(
    private val bufferMs: Long = DEFAULT_BUFFER_MS,
) {
    private var guardUntilElapsedMs: Long = 0L
    private var consumingBlockedGesture: Boolean = false

    fun onWakeOrUnlock(nowElapsedMs: Long) {
        if (bufferMs <= 0L) return
        guardUntilElapsedMs = maxOf(guardUntilElapsedMs, nowElapsedMs + bufferMs)
    }

    fun isGuarding(nowElapsedMs: Long): Boolean = nowElapsedMs < guardUntilElapsedMs

    fun shouldConsumeTouch(actionMasked: Int, nowElapsedMs: Long): Boolean = when (actionMasked) {
        ACTION_DOWN -> {
            if (nowElapsedMs < guardUntilElapsedMs) {
                consumingBlockedGesture = true
                true
            } else {
                consumingBlockedGesture = false
                false
            }
        }
        ACTION_UP, ACTION_CANCEL -> {
            val wasBlocked = consumingBlockedGesture
            consumingBlockedGesture = false
            wasBlocked
        }
        else -> consumingBlockedGesture
    }

    companion object {
        /** 3/4 second buffer after screen-on / unlock. */
        const val DEFAULT_BUFFER_MS = 750L

        // Mirrors android.view.MotionEvent constants so pure JVM tests need no Android mocks.
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
    }
}
