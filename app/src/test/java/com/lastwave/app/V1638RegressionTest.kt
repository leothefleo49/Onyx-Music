package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.playlist.reorderedLikedTracksIfCanonicalized
import org.junit.Assert.assertNull
import org.junit.Test

class V1638RegressionTest {

    private fun track(i: Int) = GeneratedTrack(
        name = "Song %02d".format(i),
        artist = "Artist %02d".format(i),
        url = "https://music.youtube.com/watch?v=vid%08d".format(i),
        durationMs = 180_000L,
    )

    @Test
    fun likedSongsAlphabeticalOverwrite_isRestoredToJournalOrder() {
        val journalOrder = (0 until 24).map(::track).reversed()
        val alphabetical = journalOrder.sortedBy { it.name.lowercase() }
        val restored = reorderedLikedTracksIfCanonicalized(alphabetical, journalOrder)
        assertThat(restored).isNotNull()
        assertThat(restored!!.map { it.name }).isEqualTo(journalOrder.map { it.name })
    }

    @Test
    fun likedSongsUserOrder_isNeverOverwritten() {
        val journalOrder = (0 until 24).map(::track).reversed()
        val userOrder = journalOrder.toMutableList().apply { add(0, removeAt(7)) }
        assertNull(reorderedLikedTracksIfCanonicalized(userOrder, journalOrder))
    }

    @Test
    fun likedSongsSortedJournal_isNotUsed() {
        val current = (0 until 24).map(::track)
        assertNull(reorderedLikedTracksIfCanonicalized(current, current))
    }

    @Test
    fun soundtrackSuffix_stillMatchesYoutubeMusicCatalogEntry() {
        val candidate = YouTubeMusicTrack(
            videoId = "xxsvTvDQKMY",
            title = "Merry-Go-Round of Life (from 'Howl's Moving Castle')",
            artist = "Joe Hisaishi",
            album = "FREEDOM PIANO STORIES 4",
            durationSeconds = 312,
        )
        assertThat(
            TextMatch.isCatalogCandidate(
                candidate = candidate,
                title = "Merry-Go-Round of Life - from 'Howl's Moving Castle'",
                artist = "Joe Hisaishi",
                expectedDurationMs = 311_000L,
            ),
        ).isTrue()
        assertThat(
            TextMatch.baseTitle("Merry-Go-Round of Life - from 'Howl's Moving Castle'"),
        ).doesNotContain("Howl")
        // Different songs must still be rejected.
        val wrong = candidate.copy(videoId = "wrongwrong1", title = "Merry-Go-Round of Life (Live)", durationSeconds = 400)
        assertThat(
            TextMatch.isCatalogCandidate(
                candidate = wrong,
                title = "Merry-Go-Round of Life - from 'Howl's Moving Castle'",
                artist = "Joe Hisaishi",
                expectedDurationMs = 311_000L,
            ),
        ).isFalse()
    }
}
