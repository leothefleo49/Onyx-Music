package com.lastwave.app.data.repository

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.local.db.DownloadedTrackDao
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.scrobble.ScrobbleEventDao
import com.lastwave.app.data.scrobble.ScrobbleEventEntity
import com.lastwave.app.data.scrobble.ScrobbleMediaCategory
import io.mockk.mockk
import org.junit.Test

class LocalStatsRepositoryTest {
    private val repo = LocalStatsRepository(
        playlistRepository = mockk<PlaylistRepository>(relaxed = true),
        downloadedTrackDao = mockk<DownloadedTrackDao>(relaxed = true),
        scrobbleEventDao = mockk<ScrobbleEventDao>(relaxed = true),
    )

    @Test
    fun singlePassAggregationComputesCountsTimeWindowsAndCapsRecent() {
        val now = System.currentTimeMillis()
        val dayMs = 86_400_000L
        val events = buildList {
            // 3 recent plays of Track A (within 7d)
            repeat(3) { i ->
                add(
                    ScrobbleEventEntity(
                        id = (i + 1).toLong(),
                        trackKey = "artist a|track a",
                        title = "Track A",
                        artist = "Artist A",
                        album = "Album A",
                        scrobbledAtMs = now - (i + 1) * 60_000L,
                        durationMs = 180_000L,
                        artworkUrl = if (i == 1) "https://img/a.jpg" else null,
                        mediaCategory = ScrobbleMediaCategory.MUSIC,
                    ),
                )
            }
            // 2 plays of Track B (15 days ago -> in 30d but not 7d)
            repeat(2) { i ->
                add(
                    ScrobbleEventEntity(
                        id = (10 + i).toLong(),
                        trackKey = "artist b|track b",
                        title = "Track B",
                        artist = "Artist B",
                        album = "Album B",
                        scrobbledAtMs = now - 15 * dayMs - i * 60_000L,
                        durationMs = 200_000L,
                        mediaCategory = ScrobbleMediaCategory.MUSIC,
                    ),
                )
            }
            // Non-music video row must be ignored
            add(
                ScrobbleEventEntity(
                    id = 99L,
                    trackKey = "yt|video",
                    title = "Funny Cat Video",
                    artist = "Creator",
                    scrobbledAtMs = now - 1_000L,
                    mediaCategory = ScrobbleMediaCategory.VIDEO,
                ),
            )
            // 160 older plays of Track C to verify recentTracks cap of 150
            repeat(160) { i ->
                add(
                    ScrobbleEventEntity(
                        id = (100 + i).toLong(),
                        trackKey = "artist c|track c",
                        title = "Track C",
                        artist = "Artist C",
                        album = "Album C",
                        scrobbledAtMs = now - 40 * dayMs - i * 60_000L,
                        mediaCategory = ScrobbleMediaCategory.MUSIC,
                    ),
                )
            }
        }

        val result = repo.buildFromMusicEvents(events)

        assertThat(result.stats.scrobbles).isEqualTo(165L)
        assertThat(result.stats.trackCount).isEqualTo(3L)
        assertThat(result.stats.artistCount).isEqualTo(3L)
        assertThat(result.stats.albumCount).isEqualTo(3L)
        assertThat(result.topTracks.first().name).isEqualTo("Track C")
        assertThat(result.topTracks.first().playCount).isEqualTo(160)
        assertThat(result.topTracks7Days.map { it.name }).containsExactly("Track A")
        assertThat(result.topTracks30Days.map { it.name }).containsExactly("Track A", "Track B").inOrder()
        assertThat(result.recentTracks).hasSize(150)
        assertThat(result.recentTracks.first().name).isEqualTo("Track A")
        assertThat(result.topTracks7Days.first().artworkUrl).isEqualTo("https://img/a.jpg")
    }
}
