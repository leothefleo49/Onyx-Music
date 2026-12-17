package com.lastwave.app.playback

import android.support.v4.media.session.PlaybackStateCompat
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TeslaBluetoothAndQueueReplayTest {

    private fun track(id: String) = PlayableTrack(
        title = "Track $id",
        artist = "Artist $id",
        videoId = "vid_$id",
    )

    @Test
    fun `resolveSessionPlaybackState never reports PLAYING while engine is not actually rendering audio`() {
        val t = track("1")
        val claimedPlaying = MusicPlayerState(current = t, isPlaying = true, isBuffering = false)
        assertThat(resolveSessionPlaybackState(claimedPlaying, engineActuallyPlaying = false))
            .isEqualTo(PlaybackStateCompat.STATE_BUFFERING)
        assertThat(resolveSessionPlaybackState(claimedPlaying, engineActuallyPlaying = true))
            .isEqualTo(PlaybackStateCompat.STATE_PLAYING)

        val buffering = MusicPlayerState(current = t, isPlaying = true, isBuffering = true)
        assertThat(resolveSessionPlaybackState(buffering, engineActuallyPlaying = true))
            .isEqualTo(PlaybackStateCompat.STATE_BUFFERING)

        val errored = MusicPlayerState(current = t, isPlaying = true, error = "Stream failed")
        assertThat(resolveSessionPlaybackState(errored, engineActuallyPlaying = true))
            .isEqualTo(PlaybackStateCompat.STATE_PAUSED)

        val paused = MusicPlayerState(current = t, isPlaying = false, isBuffering = false)
        assertThat(resolveSessionPlaybackState(paused, engineActuallyPlaying = false))
            .isEqualTo(PlaybackStateCompat.STATE_PAUSED)

        val empty = MusicPlayerState(current = null, isPlaying = false)
        assertThat(resolveSessionPlaybackState(empty, engineActuallyPlaying = false))
            .isEqualTo(PlaybackStateCompat.STATE_NONE)
    }

    @Test
    fun `hasAvrcpPositionDrifted catches Tesla bar running ahead while app is stuck`() {
        // Tesla received pos=60_000 at t=10_000 with speed=1.0 -> at t=14_000 Tesla shows 64_000.
        // App actually stayed frozen at 60_000 -> 4_000ms drift > the 3_000ms default threshold!
        assertThat(
            hasAvrcpPositionDrifted(
                lastPublishedPosMs = 60_000L,
                lastPublishedElapsedMs = 10_000L,
                lastPublishedSpeed = 1.0f,
                actualPosMs = 60_000L,
                nowElapsedMs = 14_000L,
            ),
        ).isTrue()

        // Ordinary Bluetooth jitter below the threshold must NOT force a resync —
        // that is what made the head-unit progress bar jump around.
        assertThat(
            hasAvrcpPositionDrifted(
                lastPublishedPosMs = 60_000L,
                lastPublishedElapsedMs = 10_000L,
                lastPublishedSpeed = 1.0f,
                actualPosMs = 60_000L,
                nowElapsedMs = 12_000L,
            ),
        ).isFalse()

        // Healthy playback: app actually advanced to 62_950ms -> 50ms delta -> no drift.
        assertThat(
            hasAvrcpPositionDrifted(
                lastPublishedPosMs = 60_000L,
                lastPublishedElapsedMs = 10_000L,
                lastPublishedSpeed = 1.0f,
                actualPosMs = 62_950L,
                nowElapsedMs = 13_000L,
            ),
        ).isFalse()

        // Paused (speed=0f) never flags drift.
        assertThat(
            hasAvrcpPositionDrifted(
                lastPublishedPosMs = 60_000L,
                lastPublishedElapsedMs = 10_000L,
                lastPublishedSpeed = 0f,
                actualPosMs = 60_000L,
                nowElapsedMs = 25_000L,
            ),
        ).isFalse()
    }

    @Test
    fun `resume policy refreshes stale paused remote streams and reanchors Bluetooth route changes`() {
        assertThat(
            MusicPlayer.shouldRefreshRemoteStreamOnResume(
                isLocalTrack = false,
                hasNonPlaceholderUri = true,
                hasPreparedEntry = false,
                isPreparedExpired = false,
                pausedDurationMs = 12 * 60_000L,
            ),
        ).isTrue()

        assertThat(
            MusicPlayer.shouldRefreshRemoteStreamOnResume(
                isLocalTrack = false,
                hasNonPlaceholderUri = true,
                hasPreparedEntry = true,
                isPreparedExpired = false,
                pausedDurationMs = 50 * 60_000L,
            ),
        ).isTrue()

        assertThat(
            MusicPlayer.shouldRefreshRemoteStreamOnResume(
                isLocalTrack = true,
                hasNonPlaceholderUri = true,
                hasPreparedEntry = false,
                isPreparedExpired = true,
                pausedDurationMs = 120 * 60_000L,
            ),
        ).isFalse()

        assertThat(
            MusicPlayer.shouldReanchorAudioTrackOnResume(
                routeChangedWhilePaused = true,
                fromExternalController = false,
                onBluetoothOutput = false,
                pausedDurationMs = 100L,
            ),
        ).isTrue()

        assertThat(
            MusicPlayer.shouldReanchorAudioTrackOnResume(
                routeChangedWhilePaused = false,
                fromExternalController = true,
                onBluetoothOutput = true,
                pausedDurationMs = 5_000L,
            ),
        ).isTrue()
    }

    @Test
    fun `replaying a shuffled queue seeds playJournal with every song before stopping point in exact order`() {
        val tracks = (0..5).map { track(it.toString()) }
        // User played tracks in shuffled order [4, 1, 5, 2, 0, 3] and stopped at track index 2 (4th played).
        val savedOrder = listOf(4, 1, 5, 2, 0, 3)
        val prior = MusicPlayer.priorQueueIndicesForJournal(
            trackCount = tracks.size,
            selectedIndex = 2,
            shuffleEnabled = true,
            savedShuffleOrder = savedOrder,
        )
        assertThat(prior).containsExactly(4, 1, 5).inOrder()

        val journal = PlayJournal()
        prior.forEach { journal.record(tracks[it].mediaIdKey(), wasUserQueued = false) }
        val present = tracks.map { it.mediaIdKey() }.toSet()

        // Repeatedly pressing Back from track 2 steps cleanly to 5 -> 1 -> 4 -> exhausted!
        assertThat(journal.popPrevious(tracks[2].mediaIdKey()) { it in present }?.key)
            .isEqualTo(tracks[5].mediaIdKey())
        assertThat(journal.popPrevious(tracks[5].mediaIdKey()) { it in present }?.key)
            .isEqualTo(tracks[1].mediaIdKey())
        assertThat(journal.popPrevious(tracks[1].mediaIdKey()) { it in present }?.key)
            .isEqualTo(tracks[4].mediaIdKey())
        assertThat(journal.popPrevious(tracks[4].mediaIdKey()) { it in present }).isNull()
    }

    @Test
    fun `replaying a linear or legacy shuffled queue seeds all indices prior to stopping point`() {
        val priorLinear = MusicPlayer.priorQueueIndicesForJournal(
            trackCount = 8,
            selectedIndex = 4,
            shuffleEnabled = false,
            savedShuffleOrder = emptyList(),
        )
        assertThat(priorLinear).containsExactly(0, 1, 2, 3).inOrder()

        // Legacy saved shuffled queue with no savedShuffleOrder but startIndex = 3
        val priorLegacyShuffle = MusicPlayer.priorQueueIndicesForJournal(
            trackCount = 8,
            selectedIndex = 3,
            shuffleEnabled = true,
            savedShuffleOrder = emptyList(),
        )
        assertThat(priorLegacyShuffle).containsExactly(0, 1, 2).inOrder()

        // Starting fresh at index 0 produces no phantom prior history
        val freshStart = MusicPlayer.priorQueueIndicesForJournal(
            trackCount = 8,
            selectedIndex = 0,
            shuffleEnabled = true,
            savedShuffleOrder = emptyList(),
        )
        assertThat(freshStart).isEmpty()
    }

    @Test
    fun `resume grace holds near-end songs and transient ENDED during slow re-resolves`() {
        // Paused 4 s before the end, Tesla Play triggers a transient ENDED 150 ms later:
        // must hold and finish the song instead of skipping to the next track.
        assertThat(
            MusicPlayer.isTransientEndedDuringResumeGrace(
                sinceResumeMs = 150L,
                remainingMs = 4_000L,
                positionMs = 176_000L,
            ),
        ).isTrue()

        // Re-resolve took 7.5 s inside the 8 s grace window for a 3-minute song that
        // just started: still a transient ENDED, not a finished song.
        assertThat(
            MusicPlayer.isTransientEndedDuringResumeGrace(
                sinceResumeMs = 7_500L,
                remainingMs = 180_000L,
                positionMs = 0L,
            ),
        ).isTrue()

        // Song genuinely played out its remaining 5.5 s: advance normally.
        assertThat(
            MusicPlayer.isTransientEndedDuringResumeGrace(
                sinceResumeMs = 6_000L,
                remainingMs = 5_500L,
                positionMs = 56_000L,
            ),
        ).isFalse()

        // Short tail (0.8s left): a transient ENDED 100ms after reconnect is held,
        // while a genuine end after playing the remaining 0.8s advances normally.
        assertThat(
            MusicPlayer.isTransientEndedDuringResumeGrace(
                sinceResumeMs = 100L,
                remainingMs = 800L,
                positionMs = 120_000L,
            ),
        ).isTrue()
        assertThat(
            MusicPlayer.isTransientEndedDuringResumeGrace(
                sinceResumeMs = 900L,
                remainingMs = 800L,
                positionMs = 120_800L,
            ),
        ).isFalse()

        // Unknown duration: hold only an ENDED that arrives right at the start.
        assertThat(
            MusicPlayer.isTransientEndedDuringResumeGrace(
                sinceResumeMs = 100L,
                remainingMs = 0L,
                positionMs = 500L,
            ),
        ).isTrue()
        assertThat(
            MusicPlayer.isTransientEndedDuringResumeGrace(
                sinceResumeMs = 4_000L,
                remainingMs = 0L,
                positionMs = 5_000L,
            ),
        ).isFalse()
    }

    @Test
    fun `rapid external controls coalesce pauses while resolving and dedupe same-direction skips`() {
        assertThat(shouldDeferExternalPause(hasPendingPlayRequest = true, isBuffering = false)).isTrue()
        assertThat(shouldDeferExternalPause(hasPendingPlayRequest = false, isBuffering = true)).isTrue()
        assertThat(shouldDeferExternalPause(hasPendingPlayRequest = false, isBuffering = false)).isFalse()

        assertThat(
            isDuplicateExternalSkip(
                lastSkipAtMs = 1_000L,
                lastDirection = "next",
                nowMs = 1_200L,
                direction = "next",
            ),
        ).isTrue()
        assertThat(
            isDuplicateExternalSkip(
                lastSkipAtMs = 1_000L,
                lastDirection = "next",
                nowMs = 1_400L,
                direction = "next",
            ),
        ).isFalse()
        // A direction change is a deliberate correction, never a duplicate.
        assertThat(
            isDuplicateExternalSkip(
                lastSkipAtMs = 1_000L,
                lastDirection = "next",
                nowMs = 1_100L,
                direction = "previous",
            ),
        ).isFalse()
    }
}
