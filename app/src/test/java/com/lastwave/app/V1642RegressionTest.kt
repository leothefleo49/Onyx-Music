package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.repository.LAST_FM_AUTH_CALLBACK_URI
import com.lastwave.app.ui.playlist.libraryRecencyMs
import org.junit.Test

class V1642RegressionTest {

    // ---- Library ordering: new Spotify playlists must rank by date like Onyx/YT ones ----

    @Test
    fun newSpotifyPlaylist_usesAddedDateSoItSortsAboveOlderNeverPlayedLists() {
        val newSpotifyAddedAt = 10_000L
        val oldSavedCreatedAt = 2_000L
        val recency = emptyMap<String, Long>()

        val spotifyRecency = libraryRecencyMs(
            recencyMap = recency,
            createdAtMs = newSpotifyAddedAt,
            "spotify:abc",
            "title:new playlist",
        )
        val savedRecency = libraryRecencyMs(
            recencyMap = recency,
            createdAtMs = oldSavedCreatedAt,
            "local:1",
            "title:old playlist",
        )

        assertThat(spotifyRecency).isEqualTo(newSpotifyAddedAt)
        // DATE_DESC sorts by recencyMs descending: the newly added Spotify list is on top.
        assertThat(listOf(savedRecency, spotifyRecency).sortedDescending().first())
            .isEqualTo(spotifyRecency)
        // Without the added date it would have been 0 and sunk below every dated list.
        assertThat(
            libraryRecencyMs(recency, createdAtMs = null, "spotify:abc", "title:new playlist"),
        ).isEqualTo(0L)
    }

    @Test
    fun lastPlayedBeatsAddedDate_andBlankKeysOrMissingDatesAreIgnored() {
        val recency = mapOf("spotify:abc" to 50_000L, "title:old" to 30_000L)
        assertThat(
            libraryRecencyMs(recency, createdAtMs = 10_000L, "spotify:abc", "title:new"),
        ).isEqualTo(50_000L)
        assertThat(
            libraryRecencyMs(recency, createdAtMs = 10_000L, "", null, "title:old"),
        ).isEqualTo(30_000L)
        assertThat(
            libraryRecencyMs(emptyMap(), createdAtMs = null, null, ""),
        ).isEqualTo(0L)
        assertThat(
            libraryRecencyMs(emptyMap(), createdAtMs = 1_500L, "unknown-key"),
        ).isEqualTo(1_500L)
    }

    // ---- Single GitHub Page consolidation ----

    @Test
    fun lastFmCallbackPointsAtTheMainGitHubPagesSite() {
        assertThat(LAST_FM_AUTH_CALLBACK_URI)
            .isEqualTo("https://leothefleo49.github.io/Onyx-Music/auth-callback.html")
        assertThat(LAST_FM_AUTH_CALLBACK_URI).doesNotContain("Onyx-Music-Callback")
    }
}
