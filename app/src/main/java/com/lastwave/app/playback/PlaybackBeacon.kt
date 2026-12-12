package com.lastwave.app.playback

import android.os.SystemClock

/**
 * The authoritative playback snapshot published by [MusicPlaybackService] on
 * the same path that drives the media notification and MediaSession. The
 * cross-device beacon reads this instead of a separately-injected player, so
 * "Playing" on the PC cannot disagree with Android's own media state.
 */
object PlaybackBeacon {
    @Volatile
    var state: MusicPlayerState? = null
        private set

    @Volatile
    var updatedAtElapsedMs: Long = 0L
        private set

    fun update(next: MusicPlayerState) {
        state = next
        updatedAtElapsedMs = SystemClock.elapsedRealtime()
    }

    fun currentPositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val snapshot = state ?: return 0L
        val base = snapshot.positionMs.coerceAtLeast(0L)
        if (!snapshot.isPlaying) return base
        val drift = (nowElapsedMs - updatedAtElapsedMs).coerceIn(0L, 5_000L)
        return base + drift
    }
}
