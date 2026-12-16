package com.lastwave.app.data.ytmusic

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.toGenerated
import com.lastwave.app.data.generate.toStored
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import org.junit.Test

class LikedSongsSyncStabilityTest {

    private fun track(index: Int, url: String = "https://music.youtube.com/watch?v=vid${index.toString().padStart(8, '0')}"): GeneratedTrack =
        GeneratedTrack("Song $index", "Artist $index", url = url)

    @Test
    fun `reconcile preserves local likes matched by normalized markers under an alternate upload`() {
        val local = GeneratedTrack(
            "Song (Remastered)",
            "Artist",
            url = "https://music.youtube.com/watch?v=aaaaaaaaaaa",
        )
        val remote = GeneratedTrack(
            "Song",
            "Artist",
            url = "https://music.youtube.com/watch?v=bbbbbbbbbbb",
        )
        val result = reconcileLikedTracks(listOf(local), listOf(remote), emptyList())
        assertThat(result.map { it.youtubeVideoIdOrNull() }).contains("aaaaaaaaaaa")
        assertThat(result.map { it.youtubeVideoIdOrNull() }).contains("bbbbbbbbbbb")
    }

    @Test
    fun `reconcile still honors explicit pending unlike and drops matching local row`() {
        val song = track(1)
        val pending = PendingYouTubeLike(
            track = song.toStored(),
            liked = false,
            account = "acc",
            revision = 1,
        )
        val result = reconcileLikedTracks(listOf(song), listOf(song), listOf(pending))
        assertThat(result).isEmpty()
    }

    @Test
    fun `capture never forwards a mass disappearance as hundreds of unlikes`() {
        val previous = (1..40).map { track(it) }
        val journal = LikeSyncJournal(localTracks = previous.map { it.toStored() })
        // Simulate a stale remote playlist overwrite blanking the local liked list.
        val captured = journal.capture(emptyList(), "acc")
        assertThat(captured.pending).isEmpty()
        assertThat(captured.localTracks).isEqualTo(journal.localTracks)
    }

    @Test
    fun `capture still records a single deliberate removal and additions`() {
        val first = track(1)
        val second = track(2)
        val journal = LikeSyncJournal(localTracks = listOf(first).map { it.toStored() })
        val removed = journal.capture(emptyList(), "acc")
        assertThat(removed.pending.single().liked).isFalse()
        val added = journal.capture(listOf(first, second), "acc")
        assertThat(added.pending.single().liked).isTrue()
        assertThat(added.pending.single().track.toGenerated().key).isEqualTo(second.key)
    }
}
