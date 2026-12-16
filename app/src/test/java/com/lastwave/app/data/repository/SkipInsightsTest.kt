package com.lastwave.app.data.repository

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.local.db.SongPlayStatsEntity
import com.lastwave.app.data.playlist.LIKED_SONGS_MODE
import com.lastwave.app.data.playlist.SavedPlaylist
import org.junit.Test

class SkipInsightsTest {

    private fun stat(
        title: String,
        artist: String,
        skips: Int,
        plays: Int,
        minutes: Long = 30,
        videoId: String? = null,
    ) = SongPlayStatsEntity(
        trackKey = "${title.trim()}|${artist.trim()}".lowercase(),
        title = title,
        artist = artist,
        videoId = videoId,
        totalPlayTimeMs = minutes * 60_000L,
        playCount = plays,
        skipCount = skips,
        lastPlayedAtMillis = 1_000L,
    )

    @Test
    fun `skip rate and verdicts classify heavy skips versus mostly finished tracks`() {
        assertThat(SkipInsightsCalculator.skipRatePercent(3, 1)).isEqualTo(75)
        assertThat(SkipInsightsCalculator.skipRatePercent(0, 0)).isEqualTo(0)
        assertThat(SkipInsightsCalculator.verdictFor(4, 0)).isEqualTo("Usually skipped")
        assertThat(SkipInsightsCalculator.verdictFor(2, 1)).isEqualTo("Often skipped")
        assertThat(SkipInsightsCalculator.verdictFor(1, 0)).isEqualTo("Skipped before finishing")
        assertThat(SkipInsightsCalculator.verdictFor(1, 6)).isEqualTo("Mostly finished")
    }

    @Test
    fun `overall insights sort most skipped first and rank playlists by skips`() {
        val s1 = stat("Skip Me", "Artist A", skips = 5, plays = 1, minutes = 12)
        val s2 = stat("Sometimes", "Artist B", skips = 2, plays = 2, minutes = 40)
        val s3 = stat("Loved", "Artist C", skips = 0, plays = 8, minutes = 90)
        val playlistA = SavedPlaylist(
            id = 1L,
            title = "Gym",
            subtitle = "",
            mode = "custom",
            tracks = listOf(
                GeneratedTrack("Skip Me", "Artist A"),
                GeneratedTrack("Loved", "Artist C"),
            ),
            createdAtMillis = 1L,
        )
        val playlistB = SavedPlaylist(
            id = 2L,
            title = "Chill",
            subtitle = "",
            mode = "custom",
            tracks = listOf(
                GeneratedTrack("Sometimes", "Artist B"),
                GeneratedTrack("Unplayed", "Nobody"),
            ),
            createdAtMillis = 2L,
        )
        val overall = SkipInsightsCalculator.buildOverall(listOf(s1, s2, s3), listOf(playlistA, playlistB))
        assertThat(overall.totalSkips).isEqualTo(7)
        assertThat(overall.totalCompletes).isEqualTo(11)
        assertThat(overall.tracksWithSkips).isEqualTo(2)
        assertThat(overall.skippedSongs.map { it.title }).containsExactly("Skip Me", "Sometimes").inOrder()
        assertThat(overall.skippedSongs.first().skipRatePercent).isEqualTo(83)
        assertThat(overall.playlistInsights.map { it.playlistTitle }).containsExactly("Gym", "Chill").inOrder()
        assertThat(overall.playlistInsights.first().totalSkips).isEqualTo(5)
        assertThat(overall.playlistInsights.first().matchedTrackCount).isEqualTo(2)
    }

    @Test
    fun `playlist insights match alternate titles and video ids and keep original index for remove`() {
        val stats = listOf(
            stat("Song (Remastered)", "Band", skips = 3, plays = 1, videoId = "abc12345678"),
            stat("Exact Match", "Other", skips = 2, plays = 0),
        )
        val playlist = SavedPlaylist(
            id = 7L,
            title = "Mix",
            subtitle = "",
            mode = LIKED_SONGS_MODE,
            tracks = listOf(
                GeneratedTrack("Unrelated", "Nobody"),
                GeneratedTrack("Exact Match", "Other"),
                GeneratedTrack("Song", "Band"),
            ),
            createdAtMillis = 1L,
        )
        val insights = SkipInsightsCalculator.buildForPlaylist(playlist, stats)
        assertThat(insights.trackCount).isEqualTo(3)
        assertThat(insights.matchedTrackCount).isEqualTo(2)
        assertThat(insights.skippedTrackCount).isEqualTo(2)
        assertThat(insights.totalSkips).isEqualTo(5)
        assertThat(insights.mostSkipped.first().title).isEqualTo("Song (Remastered)")
        assertThat(insights.mostSkipped.first().playlistTrackIndex).isEqualTo(2)
        assertThat(insights.mostSkipped.last().playlistTrackIndex).isEqualTo(1)
    }

    @Test
    fun `online playlist refs report insights without needing room playlists`() {
        val stats = listOf(stat("Skip Me", "Artist A", skips = 2, plays = 1))
        val refs = listOf(
            SkipTrackRef("Skip Me", "Artist A", index = 0),
            SkipTrackRef("Fresh", "Artist Z", index = 1),
        )
        val insights = SkipInsightsCalculator.buildForRefs(99L, "Spotify Mix", refs, stats)
        assertThat(insights.playlistId).isEqualTo(99L)
        assertThat(insights.totalSkips).isEqualTo(2)
        assertThat(insights.skipRatePercent).isEqualTo(67)
        assertThat(insights.mostSkipped.single().playlistTrackIndex).isEqualTo(0)
    }
}
