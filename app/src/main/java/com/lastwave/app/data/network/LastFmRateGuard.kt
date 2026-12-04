package com.lastwave.app.data.network

import android.os.SystemClock
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay

@Singleton
class LastFmRateGuard @Inject constructor() {

    private val lock = Any()
    private var cooldownUntilElapsed: Long = 0L
    private var authBlockedUntilElapsed: Long = 0L

    private fun nowElapsedMs(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

    val cooldownRemainingMs: Long
        get() = synchronized(lock) {
            (cooldownUntilElapsed - nowElapsedMs()).coerceAtLeast(0L)
        }

    fun isAuthBlocked(nowMs: Long = nowElapsedMs()): Boolean = synchronized(lock) {
        nowMs < authBlockedUntilElapsed
    }

    fun onAuthRejected(
        cooldownMs: Long = AUTH_REJECT_COOLDOWN_MS,
        nowMs: Long = nowElapsedMs(),
    ) {
        synchronized(lock) {
            authBlockedUntilElapsed = maxOf(authBlockedUntilElapsed, nowMs + cooldownMs.coerceAtLeast(0L))
        }
    }

    fun clearAuthBlock() {
        synchronized(lock) {
            authBlockedUntilElapsed = 0L
        }
    }

    fun onRequestLimited() {
        synchronized(lock) {
            cooldownUntilElapsed = nowElapsedMs() + 2_000L
        }
    }

    fun onRequestSucceeded() {
        synchronized(lock) {
            cooldownUntilElapsed = 0L
            authBlockedUntilElapsed = 0L
        }
    }

    fun paceOutBlocking() {
        // Non-blocking: allow OkHttp worker threads to proceed immediately
    }

    fun awaitClearanceBlocking(maxWaitMs: Long): Boolean = true

    suspend fun suspendAwaitClearance(maxWaitMs: Long): Boolean {
        val remaining = cooldownRemainingMs
        if (remaining > 0) {
            delay(minOf(remaining, maxWaitMs))
        }
        return true
    }

    companion object {
        /** Back off unauthorized/forbidden Last.fm requests for 30 minutes to prevent 403 storms. */
        const val AUTH_REJECT_COOLDOWN_MS = 30L * 60_000L
    }
}

