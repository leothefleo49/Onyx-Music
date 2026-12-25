package com.lastwave.app

import android.net.Uri
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.LocalAudioFormats
import com.lastwave.app.data.playlist.PlaylistCrossServiceLink
import com.lastwave.app.data.playlist.SERVICE_ONYX
import com.lastwave.app.data.playlist.SERVICE_SPOTIFY
import com.lastwave.app.data.playlist.SERVICE_YOUTUBE_MUSIC
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.data.playlist.SpotifyUserPlaylist
import com.lastwave.app.data.playlist.mergeLibrarySources
import com.lastwave.app.data.spotify.computeSpotifyMirrorPlan
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.toGeneratedTrack
import com.lastwave.app.playback.toPlayableTrack
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * v1.6.44 regressions from the 24 Dec phone logs:
 * - downloaded songs stored as percent-encoded local paths (`/Music/Onyx%20Music/...`)
 *   failed with ERROR_CODE_IO_FILE_NOT_FOUND and were skipped ("Vibey Yet Upbeat");
 * - adding a downloaded song to a playlist stored the local file path instead of the
 *   canonical YouTube URL;
 * - "Sync to Spotify" link state + mirror plan;
 * - Library cards keep showing all linked services.
 */
class V1644RegressionTest {

    private fun percentDecode(input: String): String {
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '%' && i + 2 < input.length) {
                val value = input.substring(i + 1, i + 3).toIntOrNull(16)
                if (value != null) {
                    out.append(value.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    @Before
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.decode(any()) } answers { percentDecode(firstArg<String>()) }
        every { Uri.parse(any()) } answers {
            val raw = firstArg<String>()
            val parsed = mockk<Uri>(relaxed = true)
            if (raw.startsWith("file://")) {
                every { parsed.path } returns percentDecode(raw.removePrefix("file://"))
            }
            parsed
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // ---- Local/encoded download path repair ----

    @Test
    fun percentEncodedDownloadPath_isDecodedForPlayback() {
        val stored = "/storage/emulated/0/Music/Onyx%20Music/track/Mild%20High%20Club%20-%20Homage.opus"
        val decoded = "/storage/emulated/0/Music/Onyx Music/track/Mild High Club - Homage.opus"

        assertThat(LocalAudioFormats.normalizeLocalAudioUrl(stored)).isEqualTo(decoded)
        assertThat(LocalAudioFormats.importedPathOrNull(stored)).isEqualTo(decoded)
        assertThat(LocalAudioFormats.repairStoredLocalUrl(stored)).isEqualTo(decoded)
        // Already-clean paths and other schemes are untouched.
        assertThat(LocalAudioFormats.repairStoredLocalUrl(decoded)).isEqualTo(decoded)
        assertThat(LocalAudioFormats.normalizeLocalAudioUrl(decoded)).isEqualTo(decoded)
        assertThat(LocalAudioFormats.normalizeLocalAudioUrl("content://media/external/audio/media/42"))
            .isEqualTo("content://media/external/audio/media/42")
        assertThat(LocalAudioFormats.normalizeLocalAudioUrl("https://music.youtube.com/watch?v=abc")).isNull()
        assertThat(LocalAudioFormats.normalizeLocalAudioUrl("/storage/emulated/0/Music/100% Pure.opus"))
            .isEqualTo("/storage/emulated/0/Music/100% Pure.opus")
    }

    @Test
    fun fileUriDownloadPath_fromQueueIsDecodedAndPlaysFromTheRealFile() {
        val fileUri = "file:///storage/emulated/0/Music/Onyx%20Music/track/Hozier%20-%20Too%20Sweet.opus"
        val track = GeneratedTrack(name = "Too Sweet", artist = "Hozier", url = fileUri).toPlayableTrack()

        assertThat(track.playbackUrl).isEqualTo("/storage/emulated/0/Music/Onyx Music/track/Hozier - Too Sweet.opus")
        assertThat(track.playbackMimeType).isEqualTo("audio/ogg")
    }

    @Test
    fun addingDownloadedYouTubeSongToPlaylist_storesCanonicalYouTubeUrlNotLocalPath() {
        val playing = PlayableTrack(
            title = "Homage",
            artist = "Mild High Club",
            videoId = "4u7kNELI76A",
            playbackUrl = "file:///storage/emulated/0/Music/Onyx%20Music/track/Mild%20High%20Club%20-%20Homage.opus",
        )

        val stored = playing.toGeneratedTrack()

        assertThat(stored.url).isEqualTo("https://music.youtube.com/watch?v=4u7kNELI76A")
    }

    @Test
    fun addingPureDeviceLocalFile_keepsDecodedStoragePath() {
        val playing = PlayableTrack(
            title = "My Recording",
            artist = "Me",
            playbackUrl = "file:///storage/emulated/0/Music/My%20Songs/My%20Recording.mp3",
        )

        val stored = playing.toGeneratedTrack()

        assertThat(stored.url).isEqualTo("/storage/emulated/0/Music/My Songs/My Recording.mp3")
    }

    // ---- Sync to Spotify ----

    private fun localPlaylist(id: Long, title: String) = SavedPlaylist(
        id = id,
        title = title,
        subtitle = "Custom playlist",
        mode = "custom",
        tracks = listOf(GeneratedTrack(name = "Song", artist = "Artist")),
        createdAtMillis = 1_000L * id,
    )

    private fun spotifyPlaylist(id: String, name: String, count: Int = 1) =
        SpotifyUserPlaylist(id = id, name = name, trackCount = count)

    @Test
    fun linkedOnyxSpotifyPlaylist_foldsIntoSpotifyCardAndRemembersLink() {
        val link = PlaylistCrossServiceLink(
            canonicalTitle = "road trip",
            localPlaylistId = 7L,
            spotifyPlaylistId = "spRoad",
        )

        val result = mergeLibrarySources(
            local = listOf(localPlaylist(7L, "Road Trip")),
            remote = emptyList(),
            liveSpotify = listOf(spotifyPlaylist("spRoad", "Road Trip")),
            isSpotifySyncEnabled = true,
            links = listOf(link),
        )

        assertThat(result.playlists).isEmpty()
        assertThat(result.spotifyLinkedServices["spRoad"]).containsExactly(SERVICE_SPOTIFY, SERVICE_ONYX).inOrder()
        assertThat(result.linkedSpotifyByLocalId[7L]).isEqualTo("spRoad")
    }

    @Test
    fun spotifySyncDisabled_hidesLinkState() {
        val link = PlaylistCrossServiceLink(
            canonicalTitle = "road trip",
            localPlaylistId = 7L,
            spotifyPlaylistId = "spRoad",
        )
        val result = mergeLibrarySources(
            local = listOf(localPlaylist(7L, "Road Trip")),
            remote = emptyList(),
            liveSpotify = listOf(spotifyPlaylist("spRoad", "Road Trip")),
            isSpotifySyncEnabled = false,
            links = listOf(link),
        )
        assertThat(result.playlists.map { it.id }).containsExactly(7L)
        assertThat(result.linkedSpotifyByLocalId).isEmpty()
    }

    @Test
    fun mirrorPlan_addsOnlyMissingUniqueUris() {
        val (missing, alreadyThere) = computeSpotifyMirrorPlan(
            localUris = listOf(
                "spotify:track:aaa",
                "spotify:track:bbb",
                "spotify:track:ccc",
                "spotify:track:aaa",
                "",
            ),
            existingSpotifyIds = setOf("bbb"),
        )
        assertThat(missing).containsExactly("spotify:track:aaa", "spotify:track:ccc").inOrder()
        assertThat(alreadyThere).isEqualTo(1)
    }

    @Test
    fun spotifyOnlyCard_staysSpotify_onlyWhenNotLinked() {
        val result = mergeLibrarySources(
            local = emptyList(),
            remote = emptyList(),
            liveSpotify = listOf(spotifyPlaylist("spPlain", "Discover Weekly", count = 30)),
            isSpotifySyncEnabled = true,
            links = emptyList(),
        )
        assertThat(result.spotifyLinkedServices).isEmpty()
        assertThat(result.linkedSpotifyByLocalId).isEmpty()
        // Sanity: source constants used in badges are stable.
        assertThat(SERVICE_YOUTUBE_MUSIC).isEqualTo("YouTube Music")
    }
}
