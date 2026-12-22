package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.diagnostics.AutoBugDetector
import com.lastwave.app.diagnostics.FlightEvent
import com.lastwave.app.diagnostics.FlightRecorder
import com.lastwave.app.playback.OriginOsMusicCard
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.QueueSwitchUndoSnapshot
import com.lastwave.app.playback.findQueueIndexForTrack
import org.junit.Test

class V1641RegressionTest {

    private fun track(
        title: String,
        artist: String,
        videoId: String? = null,
        album: String? = null,
    ) = PlayableTrack(
        title = title,
        artist = artist,
        album = album,
        videoId = videoId,
    )

    // ---- Context-preserving "Play" / active-queue row taps -------------------------

    @Test
    fun findQueueIndex_matchesByVideoIdFirst() {
        val queue = listOf(
            track("Matthew 18:20", "Alex Jean, De La Cruz", "kKiYNFdY7eA"),
            track("HEAVEN ON THIS EARTH", "Forrest Frank, Torey D'Shaun", "vZ1u1HamLTc"),
        )
        val tapped = track("Matthew 18:20 (feat. De La Cruz)", "Alex Jean", "kKiYNFdY7eA")
        assertThat(findQueueIndexForTrack(queue, tapped)).isEqualTo(0)
    }

    @Test
    fun findQueueIndex_matchesPrimaryArtistWhenCreditsDiffer() {
        val queue = listOf(
            track("Matthew 18:20", "Alex Jean, De La Cruz", "kKiYNFdY7eA"),
            track("HEAVEN ON THIS EARTH", "Forrest Frank, Torey D'Shaun", "vZ1u1HamLTc"),
        )
        // Playlist row only carries the primary artist; the queue row lists the feature.
        assertThat(findQueueIndexForTrack(queue, track("Matthew 18:20", "Alex Jean"))).isEqualTo(0)
        assertThat(findQueueIndexForTrack(queue, track("HEAVEN ON THIS EARTH", "Forrest Frank"))).isEqualTo(1)
        // Punctuation/case differences still resolve to the same queue slot.
        assertThat(findQueueIndexForTrack(queue, track("Matthew 18-20", "alex jean"))).isEqualTo(0)
    }

    @Test
    fun findQueueIndex_neverMatchesDifferentSongOrWrongArtist() {
        val queue = listOf(
            track("Loser", "Beck", "vid-loser"),
            track("Eventually", "Tame Impala", "vid-eventually"),
        )
        assertThat(findQueueIndexForTrack(queue, track("Loser", "Some Other Band"))).isEqualTo(-1)
        assertThat(findQueueIndexForTrack(queue, track("Nangs", "Tame Impala"))).isEqualTo(-1)
        // A different video id with the same title by another artist must not jump.
        assertThat(findQueueIndexForTrack(queue, track("Eventually", "Cover Band", "vid-cover"))).isEqualTo(-1)
        assertThat(findQueueIndexForTrack(emptyList(), track("Loser", "Beck"))).isEqualTo(-1)
    }

    @Test
    fun findQueueIndex_matchesLocalFilesByUrl() {
        val local = track("Local Song", "Me", videoId = null, album = "Home").copy(playbackUrl = "/storage/emulated/0/Music/a.flac")
        val queue = listOf(track("Other", "Artist"), local)
        assertThat(findQueueIndexForTrack(queue, local.copy(title = "Local Song (Remaster)", artist = "Me"))).isEqualTo(1)
    }

    // ---- Queue-switch undo label never impersonates a song title -------------------

    @Test
    fun undoSnapshotLabel_neverFallsBackToSongTitle() {
        val tracks = listOf(track("MONTAGEM SANTA FE 2", "DJ", "v1"))
        val fromHome = QueueSwitchUndoSnapshot(tracks = tracks, currentIndex = 0, positionMs = 0, sourceLabel = "Home")
        assertThat(fromHome.displayLabel).isEqualTo("previous queue")

        val fromQuickPick = QueueSwitchUndoSnapshot(tracks = tracks, currentIndex = 0, positionMs = 0, sourceLabel = "Onyx")
        assertThat(fromQuickPick.displayLabel).isEqualTo("previous queue")

        val unnamed = QueueSwitchUndoSnapshot(tracks = tracks, currentIndex = 0, positionMs = 0, sourceLabel = "")
        assertThat(unnamed.displayLabel).isEqualTo("previous queue")

        val labelEqualsTitle = QueueSwitchUndoSnapshot(
            tracks = tracks,
            currentIndex = 0,
            positionMs = 0,
            sourceLabel = "MONTAGEM SANTA FE 2",
        )
        assertThat(labelEqualsTitle.displayLabel).isEqualTo("previous queue")
    }

    @Test
    fun undoSnapshotLabel_keepsRealQueueNames() {
        val tracks = listOf(track("Loser", "Beck", "v2"))
        val named = QueueSwitchUndoSnapshot(
            tracks = tracks,
            currentIndex = 0,
            positionMs = 0,
            sourceLabel = "Late Night Drive",
        )
        assertThat(named.displayLabel).isEqualTo("Late Night Drive")
    }

    // ---- Stale car / vivo card queue ids cannot play the wrong song ----------------

    @Test
    fun originOsQueueMediaId_resolvesAgainstLiveQueue() {
        val queue = listOf(
            track("Song A", "Artist A", "vidA"),
            track("Song B", "Artist B", "vidB"),
            track("Song C", "Artist C", "vidC"),
        )
        val idForB = OriginOsMusicCard.mediaIdOf(1, queue[1])

        // Matching index + identity resolves to the same slot.
        assertThat(OriginOsMusicCard.resolveQueueMediaIndex(idForB, queue)).isEqualTo(1)
        // Non-queue ids are left to other handlers.
        assertThat(OriginOsMusicCard.resolveQueueMediaIndex("playlist:42", queue)).isNull()
        // Android Auto's plain queue:N ids keep working while in range.
        assertThat(OriginOsMusicCard.resolveQueueMediaIndex("queue:2", queue)).isEqualTo(2)
        assertThat(OriginOsMusicCard.resolveQueueMediaIndex("queue:9", queue)).isEqualTo(-1)

        // Queue changed (song removed): slot 1 is now a different song. The stale
        // card id must relocate to where Song B went, not play Song C.
        val shifted = listOf(queue[0], queue[2], queue[1])
        assertThat(OriginOsMusicCard.resolveQueueMediaIndex(idForB, shifted)).isEqualTo(2)
        // Entry completely gone: must be ignored (never fall back to slot 1).
        val removed = listOf(queue[0], queue[2])
        assertThat(OriginOsMusicCard.resolveQueueMediaIndex(idForB, removed)).isEqualTo(-1)
    }

    // ---- Auto-bug detector: cancelled resolves are not playback faults -------------

    @Test
    fun autoBugDetector_treatsCancelledResolveTelemetryAsBenign() {
        val interrupted = FlightEvent(
            seq = 1,
            tsMs = 1_000,
            monoMs = 1_000,
            category = FlightRecorder.CAT_PLAYBACK,
            screen = "main_shell",
            action = "Stream",
            detail = "stage=loader-resolve videoId=7C2b1EvvpUY client=unresolved itag=-1 mime=unknown expiry=unknown retry=1 http=0 error=InterruptedException reason=none",
        )
        assertThat(AutoBugDetector.isBenignPlaybackCancellation(interrupted)).isTrue()

        val cancelled = interrupted.copy(detail = "stage=resolve-before-prepare error=CancellationException")
        assertThat(AutoBugDetector.isBenignPlaybackCancellation(cancelled)).isTrue()

        val stale = interrupted.copy(detail = "stage=queue-resolve error=StaleResolveException")
        assertThat(AutoBugDetector.isBenignPlaybackCancellation(stale)).isTrue()

        // Real transport/decode failures must still be reported.
        val realError = interrupted.copy(detail = "stage=loader-resolve error=HttpDataSourceException http=403")
        assertThat(AutoBugDetector.isBenignPlaybackCancellation(realError)).isFalse()

        val otherCategory = interrupted.copy(category = FlightRecorder.CAT_NETWORK, detail = "error=InterruptedException")
        assertThat(AutoBugDetector.isBenignPlaybackCancellation(otherCategory)).isFalse()
    }
}
