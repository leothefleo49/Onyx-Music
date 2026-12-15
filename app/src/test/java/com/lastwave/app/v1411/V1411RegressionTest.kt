package com.lastwave.app.v1411

import androidx.media3.common.Player
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.ui.player.buildUpcomingQueueIndices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V1411RegressionTest {

    // ── 1. Queue shows ONLY Up Next in actual play order (never original playlist order) ──

    @Test
    fun queueUpNext_whenShuffled_usesExactShuffleOrderAndExcludesCurrentAndPlayed() {
        val upcoming = buildUpcomingQueueIndices(
            queueSize = 8,
            currentIndex = 3,
            shuffleEnabled = true,
            engineUpcomingIndices = listOf(6, 1, 7, 2, 0),
        )
        assertEquals(listOf(6, 1, 7, 2, 0), upcoming)
        assertFalse(upcoming.contains(3))
    }

    @Test
    fun queueUpNext_whenLinear_showsOnlySongsAfterCurrentTrack() {
        val upcoming = buildUpcomingQueueIndices(
            queueSize = 6,
            currentIndex = 2,
            shuffleEnabled = false,
            engineUpcomingIndices = emptyList(),
        )
        assertEquals(listOf(3, 4, 5), upcoming)
        assertFalse(upcoming.contains(0))
        assertFalse(upcoming.contains(1))
        assertFalse(upcoming.contains(2))
    }

    @Test
    fun queueUpNext_whenAtEndOfLinearQueue_returnsEmptyList() {
        val upcoming = buildUpcomingQueueIndices(
            queueSize = 4,
            currentIndex = 3,
            shuffleEnabled = false,
            engineUpcomingIndices = emptyList(),
        )
        assertTrue(upcoming.isEmpty())
    }

    @Test
    fun reorderPlayOrder_movesDraggedShuffledSongToTargetSlotWithoutMovingCurrent() {
        val originalOrder = listOf(4, 7, 1, 5, 2, 0)
        // User drags song at queue index 5 (slot 3) up to play right next (slot 1, currently index 7)
        val reordered = MusicPlayer.reorderPlayOrder(originalOrder, fromQueueIndex = 5, toQueueIndex = 7)
        assertEquals(listOf(4, 5, 7, 1, 2, 0), reordered)
        assertEquals(4, reordered.first())
    }

    // ── 2. Home song click after ended queue never gets hijacked by radio/discover append ──

    @Test
    fun appendedQueue_neverHijacksPlaybackWhileClickedSongIsStillResolving() {
        assertFalse(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_ENDED,
                resumePlaybackImmediately = false,
                playRequestActive = true,
                currentUriScheme = "https",
                currentPositionMs = 180_000L,
                currentDurationMs = 180_000L,
            ),
        )
        assertFalse(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_ENDED,
                resumePlaybackImmediately = true,
                playRequestActive = true,
                currentUriScheme = "lastwave",
                currentPositionMs = 0L,
                currentDurationMs = 200_000L,
            ),
        )
    }

    @Test
    fun appendedQueue_neverHijacksFreshTrackAtZeroMsOnStaleStateEnded() {
        assertFalse(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_ENDED,
                resumePlaybackImmediately = false,
                playRequestActive = false,
                currentUriScheme = "https",
                currentPositionMs = 0L,
                currentDurationMs = 210_000L,
            ),
        )
        assertFalse(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_ENDED,
                resumePlaybackImmediately = false,
                playRequestActive = false,
                currentUriScheme = "lastwave",
                currentPositionMs = 0L,
                currentDurationMs = 0L,
            ),
        )
    }

    @Test
    fun appendedQueue_autoResumesNormallyWhenFinishedTrackReachedEndOfQueue() {
        assertTrue(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_ENDED,
                resumePlaybackImmediately = false,
                playRequestActive = false,
                currentUriScheme = "https",
                currentPositionMs = 210_000L,
                currentDurationMs = 210_000L,
            ),
        )
        assertTrue(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_READY,
                resumePlaybackImmediately = true,
                playRequestActive = false,
                currentUriScheme = "https",
                currentPositionMs = 205_000L,
                currentDurationMs = 210_000L,
            ),
        )
    }

    @Test
    fun appendedQueue_neverAutoResumesAfterUserOrBluetoothPauseAtTail() {
        // A Bluetooth/noisy or lock-screen pause at the tail leaves the engine
        // in STATE_ENDED with playWhenReady=false. A radio/discover refill
        // arriving afterwards must not start the next song by itself.
        assertFalse(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_ENDED,
                resumePlaybackImmediately = false,
                playRequestActive = false,
                currentUriScheme = "https",
                currentPositionMs = 210_000L,
                currentDurationMs = 210_000L,
                playWhenReady = false,
            ),
        )
        assertTrue(
            MusicPlayer.shouldAutoResumeAppendedQueue(
                playbackState = Player.STATE_ENDED,
                resumePlaybackImmediately = false,
                playRequestActive = false,
                currentUriScheme = "https",
                currentPositionMs = 210_000L,
                currentDurationMs = 210_000L,
                playWhenReady = true,
            ),
        )
    }
}
