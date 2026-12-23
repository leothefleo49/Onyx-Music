package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.playlist.LOCAL_SONGS_MODE
import com.lastwave.app.data.playlist.PlaylistCrossServiceLink
import com.lastwave.app.data.playlist.SERVICE_ONYX
import com.lastwave.app.data.playlist.SERVICE_SPOTIFY
import com.lastwave.app.data.playlist.SERVICE_YOUTUBE_MUSIC
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.data.playlist.SpotifyUserPlaylist
import com.lastwave.app.data.playlist.isYouTubeOnly
import com.lastwave.app.data.playlist.mergeLibrarySources
import com.lastwave.app.data.playlist.savedCardMatchesFilter
import com.lastwave.app.data.playlist.spotifyCardMatchesFilter
import com.lastwave.app.data.ytmusic.YtPlaylistMapping
import org.junit.Test

/**
 * v1.6.43 Library unification regressions:
 * - Onyx lists mirrored to YouTube Music are tagged "Onyx + YouTube Music" and appear
 *   under the YT Music tab instead of only YouTube-imported lists showing there.
 * - Spotify cards carry every service a playlist is shared to ("Spotify + Onyx",
 *   "Spotify + Onyx + YouTube Music"); Spotify-only lists stay "Spotify".
 * - Filter chips (YT Music / Spotify / Generated / Imported / Pinned) use service
 *   presence instead of "created here only".
 */
class V1643RegressionTest {

    private fun track(name: String, artist: String = "Artist") = GeneratedTrack(name = name, artist = artist)

    private fun localPlaylist(
        id: Long,
        title: String,
        vararg tracks: GeneratedTrack,
        mode: String = "custom",
        subtitle: String = "Local playlist",
    ) = SavedPlaylist(
        id = id,
        title = title,
        subtitle = subtitle,
        mode = mode,
        tracks = tracks.toList(),
        createdAtMillis = 1_000L * id,
    )

    private fun ytRemotePlaylist(id: String, title: String, count: Int = 3) = SavedPlaylist(
        id = -Math.abs(id.hashCode()).toLong() - 1L,
        title = title,
        subtitle = "YouTube Music",
        mode = "imported",
        tracks = emptyList(),
        createdAtMillis = 500L,
        remotePlaylistId = id,
        remoteTrackCount = count,
    )

    private fun spotifyPlaylist(
        id: String,
        name: String,
        count: Int? = 3,
        addedAt: Long? = null,
        home: Boolean = false,
    ) = SpotifyUserPlaylist(
        id = id,
        name = name,
        trackCount = count,
        createdAtMillis = addedAt,
        isFromSpotifyHome = home,
    )

    private fun mapping(remoteId: String) = YtPlaylistMapping(remotePlaylistId = remoteId, remoteTitle = "mirror")

    @Test
    fun onyxPlaylistMirroredToYouTubeMusic_isTaggedSharedAndListedUnderYtTab() {
        val local = localPlaylist(1L, "Road Trip", track("A"), track("B"))
        val remoteMirror = ytRemotePlaylist("VLmirror1", "Road Trip", count = 2)

        val result = mergeLibrarySources(
            local = listOf(local),
            remote = listOf(remoteMirror),
            liveSpotify = emptyList(),
            isSpotifySyncEnabled = false,
            links = emptyList(),
            ytMappings = mapOf(1L to mapping("VLmirror1")),
        )

        // The YouTube Music mirror folds into the local card instead of duplicating it.
        assertThat(result.playlists.map { it.id }).containsExactly(1L)
        assertThat(result.savedServices[1L]).containsExactly(SERVICE_ONYX, SERVICE_YOUTUBE_MUSIC).inOrder()
        assertThat(
            savedCardMatchesFilter(
                "YTMUSIC", local.mode, local.isYouTubeOnly, local.isPinned, result.savedServices[1L].orEmpty(),
            ),
        ).isTrue()
    }

    @Test
    fun accountPlaylistWithSameTitleAsLocal_foldsIntoLocalAndTagsItShared() {
        val local = localPlaylist(4L, "Workout", track("A"), track("B"))
        val remote = ytRemotePlaylist("VLworkout", "Workout", count = 2)

        val result = mergeLibrarySources(
            local = listOf(local),
            remote = listOf(remote),
            liveSpotify = emptyList(),
            isSpotifySyncEnabled = false,
            links = emptyList(),
        )

        assertThat(result.playlists.map { it.id }).containsExactly(4L)
        assertThat(result.savedServices[4L]).containsExactly(SERVICE_ONYX, SERVICE_YOUTUBE_MUSIC).inOrder()
    }

    @Test
    fun youTubeOnlyPlaylistStaysSeparate_andOnyxOnlyListStaysOutOfYtTab() {
        val local = localPlaylist(1L, "Road Trip", track("A"))
        val remoteOnly = ytRemotePlaylist("VLyt99", "Some YT Mix", count = 12)

        val result = mergeLibrarySources(
            local = listOf(local),
            remote = listOf(remoteOnly),
            liveSpotify = emptyList(),
            isSpotifySyncEnabled = false,
            links = emptyList(),
        )

        assertThat(result.playlists).hasSize(2)
        val ytCard = result.playlists.first { it.remotePlaylistId == "VLyt99" }
        assertThat(result.savedServices[ytCard.id]).containsExactly(SERVICE_YOUTUBE_MUSIC)
        assertThat(result.savedServices[1L]).containsExactly(SERVICE_ONYX)
        assertThat(
            savedCardMatchesFilter("YTMUSIC", ytCard.mode, ytCard.isYouTubeOnly, ytCard.isPinned, result.savedServices[ytCard.id].orEmpty()),
        ).isTrue()
        // Not mirrored, not linked to YouTube Music -> stays out of the YT Music tab.
        assertThat(
            savedCardMatchesFilter("YTMUSIC", local.mode, local.isYouTubeOnly, local.isPinned, result.savedServices[1L].orEmpty()),
        ).isFalse()
    }

    @Test
    fun spotifyPlaylistImportedIntoOnyxAndMirroredToYtMusic_showsAllThreeServices() {
        val local = localPlaylist(
            2L,
            "Nintendo LoFi - The Best \uD83C\uDFAE\uD83D\uDC97",
            track("Song of Storms"),
            mode = "custom",
            subtitle = "Spotify Import \u2022 1 imported, 0 skipped",
        )
        val sp = spotifyPlaylist(
            "spNintendo",
            "Nintendo LoFi - The Best \uD83C\uDFAE\uD83D\uDC97",
            count = 195,
            addedAt = 9_000L,
        )

        val result = mergeLibrarySources(
            local = listOf(local),
            remote = emptyList(),
            liveSpotify = listOf(spotifyPlaylist("liked", "Liked Songs"), sp),
            isSpotifySyncEnabled = true,
            links = emptyList(),
            ytMappings = mapOf(2L to mapping("VLmirror2")),
        )

        // Imported copy collapses into the live Spotify card.
        assertThat(result.playlists).isEmpty()
        assertThat(result.spotifyLinkedServices["spNintendo"])
            .containsExactly(SERVICE_SPOTIFY, SERVICE_ONYX, SERVICE_YOUTUBE_MUSIC).inOrder()

        val services = result.spotifyLinkedServices["spNintendo"].orEmpty()
        assertThat(spotifyCardMatchesFilter("YTMUSIC", false, false, services)).isTrue()
        assertThat(spotifyCardMatchesFilter("IMPORTED", false, false, services)).isTrue()
        assertThat(spotifyCardMatchesFilter("SPOTIFY", false, false, services)).isTrue()
        assertThat(spotifyCardMatchesFilter("ALL", false, false, services)).isTrue()
        // Spotify-only lists stay "Spotify" and are not listed under YouTube Music.
        assertThat(spotifyCardMatchesFilter("YTMUSIC", false, false, emptyList())).isFalse()
    }

    @Test
    fun spotifyOnlyLists_haveNoSharedBadge_andLikedOnlyInSpotifyTab() {
        val sp = spotifyPlaylist("spPlain", "Discover Weekly", count = 30, addedAt = 7_000L, home = true)
        val liked = spotifyPlaylist("liked", "Liked Songs")

        val result = mergeLibrarySources(
            local = emptyList(),
            remote = emptyList(),
            liveSpotify = listOf(liked, sp),
            isSpotifySyncEnabled = true,
            links = emptyList(),
        )

        assertThat(result.spotifyLinkedServices).isEmpty()
        assertThat(result.spotifyPlaylists.first { it.id == "spPlain" }.createdAtMillis).isEqualTo(7_000L)
        assertThat(spotifyCardMatchesFilter("GENERATED", true, false, emptyList())).isTrue()
        assertThat(spotifyCardMatchesFilter("GENERATED", false, false, emptyList())).isFalse()
        assertThat(spotifyCardMatchesFilter("SPOTIFY", false, true, emptyList())).isTrue()
        assertThat(spotifyCardMatchesFilter("ALL", false, true, emptyList())).isFalse()
    }

    @Test
    fun explicitSpotifyToYtMusicLink_marksCardSharedWithYouTubeMusic() {
        val sp = spotifyPlaylist("spLinked", "Shared Mix", count = 5)
        val link = PlaylistCrossServiceLink(
            canonicalTitle = "Shared Mix",
            spotifyPlaylistId = "spLinked",
            ytPlaylistId = "VLytLinked",
        )

        val result = mergeLibrarySources(
            local = emptyList(),
            remote = emptyList(),
            liveSpotify = listOf(sp),
            isSpotifySyncEnabled = true,
            links = listOf(link),
        )

        assertThat(result.spotifyLinkedServices["spLinked"])
            .containsExactly(SERVICE_SPOTIFY, SERVICE_YOUTUBE_MUSIC).inOrder()
        assertThat(
            spotifyCardMatchesFilter(
                "YTMUSIC", false, false, result.spotifyLinkedServices["spLinked"].orEmpty(),
            ),
        ).isTrue()
    }

    @Test
    fun spotifySyncDisabled_keepsLocalAndSpotifyListsSeparate() {
        val local = localPlaylist(3L, "Shared Mix", track("A"))
        val sp = spotifyPlaylist("spLinked", "Shared Mix", count = 1)

        val result = mergeLibrarySources(
            local = listOf(local),
            remote = emptyList(),
            liveSpotify = listOf(sp),
            isSpotifySyncEnabled = false,
            links = emptyList(),
        )

        assertThat(result.playlists.map { it.id }).containsExactly(3L)
        assertThat(result.spotifyLinkedServices).isEmpty()
        assertThat(result.spotifyPlaylists).hasSize(1)
    }

    @Test
    fun localSongsAndLikedCards_areNeverCollapsedIntoSpotify() {
        val liked = localPlaylist(10L, "Liked Songs", track("A"), mode = "liked")
        val localSongs = localPlaylist(11L, "Local songs", track("B"), mode = LOCAL_SONGS_MODE)
        val sp = spotifyPlaylist("spLiked", "Liked Songs", count = 3)

        val result = mergeLibrarySources(
            local = listOf(liked, localSongs),
            remote = emptyList(),
            liveSpotify = listOf(sp),
            isSpotifySyncEnabled = true,
            links = emptyList(),
        )

        assertThat(result.playlists.map { it.id }).containsExactly(10L, 11L).inOrder()
        assertThat(result.savedServices[10L]).containsExactly(SERVICE_ONYX)
        assertThat(result.savedServices[11L]).containsExactly(SERVICE_ONYX)
    }
}
