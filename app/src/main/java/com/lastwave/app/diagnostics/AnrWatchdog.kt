package com.lastwave.app.diagnostics

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.lastwave.app.util.AppVisibility

/**
 * Watches for the main thread stalling long enough to be an ANR.
 *
 * A handler post is a canary: if the main looper cannot run a trivial runnable
 * within [thresholdMillis], the thread is blocked. Android's own ANR machinery
 * then produces a system trace, but by then the evidence is gone and often the
 * user never sends anything. Capturing the main thread's stack *at the moment of
 * the stall* is what makes the report actionable.
 *
 * Skips background/Doze periods (when Android's App Freezer pauses background
 * processes) and filters out idle `MessageQueue.nativePollOnce` stacks so
 * screen-off wakeups never generate false-positive ANR crash reports.
 */
class AnrWatchdog(
    private val thresholdMillis: Long = DEFAULT_THRESHOLD_MILLIS,
    private val pollMillis: Long = DEFAULT_POLL_MILLIS,
    private val onStall: (stalledMillis: Long, mainThreadStack: Array<StackTraceElement>) -> Unit,
) {

    companion object {
        /** Matches Android's input-dispatch ANR limit; short GC pauses will not trip it. */
        const val DEFAULT_THRESHOLD_MILLIS = 5_000L
        private const val DEFAULT_POLL_MILLIS = 1_000L
        private const val CHECK_GRANULARITY_MILLIS = 50L

        /**
         * Returns true when the main thread is parked idle in `MessageQueue.nativePollOnce`
         * waiting for the next event rather than blocked in application code.
         */
        internal fun isIdleMainStack(stack: Array<StackTraceElement>): Boolean {
            val top = stack.firstOrNull() ?: return true
            return top.className == "android.os.MessageQueue" && top.methodName == "nativePollOnce"
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var responded = true

    @Volatile
    private var running = false

    private var worker: Thread? = null

    fun start() {
        if (running) return
        running = true
        worker = Thread({ watch() }, "lastwave-anr-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        worker?.interrupt()
        worker = null
    }

    private fun watch() {
        while (running) {
            if (!AppVisibility.isVisible || Debug.isDebuggerConnected()) {
                try {
                    Thread.sleep(pollMillis)
                } catch (_: InterruptedException) {
                    return
                }
                continue
            }

            responded = false
            val postedAt = SystemClock.uptimeMillis()
            mainHandler.post { responded = true }

            val deadline = postedAt + thresholdMillis
            while (running && !responded && SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(CHECK_GRANULARITY_MILLIS)
                } catch (_: InterruptedException) {
                    return
                }
            }

            if (running && !responded && AppVisibility.isVisible && !Debug.isDebuggerConnected()) {
                val stalledMs = SystemClock.uptimeMillis() - postedAt
                val stack = Looper.getMainLooper().thread.stackTrace
                if (!responded && !isIdleMainStack(stack)) {
                    runCatching {
                        onStall(stalledMs, stack)
                    }
                }
            }

            try {
                Thread.sleep(pollMillis)
            } catch (_: InterruptedException) {
                return
            }
        }
    }
}