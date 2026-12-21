package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.local.DefaultPlayerMode
import com.lastwave.app.data.local.EffectiveTrackOverride
import com.lastwave.app.data.local.ExplicitHandling
import com.lastwave.app.data.local.OverridePriority
import com.lastwave.app.data.local.PlaylistOverride
import com.lastwave.app.data.local.TrackOverride
import com.lastwave.app.data.local.mergeEffectiveOverrides
import com.lastwave.app.data.local.playlistTrackOverrideId
import com.lastwave.app.data.local.resolveEffectiveOverride
import com.lastwave.app.data.music.stripCleanAndNoiseMarkers
import com.lastwave.app.data.music.titleNamesArtist
import com.lastwave.app.data.ytmusic.LikeSyncJournal
import com.lastwave.app.playback.AudioRouteKind
import com.lastwave.app.playback.PlaylistShuffleMemory
import com.lastwave.app.playback.guessAudioMimeType
import com.lastwave.app.playback.isRemoteVolumeRoute
import com.lastwave.app.playback.MusicPlayer
import org.junit.Test
import kotlin.random.Random

class V1639RegressionTest {

    private fun trackOverride(
        explicit: ExplicitHandling? = null,
        cleanId: String? = null,
    ) = TrackOverride(
        id = "vid123",
        title = "Loser",
        artist = "Tame Impala",
        explicitPreference = explicit,
        cleanVideoId = cleanId,
    )

    @Test
    fun songWins_keepsSongExplicitPreferenceOverPlaylist() {
        val resolved = resolveEffectiveOverride(
            track = trackOverride(explicit = ExplicitHandling.PREFER_CLEAN, cleanId = "cleanSong"),
            playlist = PlaylistOverride(
                id = "p1",
                title = "Drive",
                explicitPreference = ExplicitHandling.PLAY_EXPLICIT,
                videoDisabled = true,
            ),
            playlistTrack = null,
            priority = OverridePriority.TRACK_WINS,
        )
        assertThat(resolved.explicitPreference).isEqualTo(ExplicitHandling.PREFER_CLEAN)
        assertThat(resolved.cleanVideoId).isEqualTo("cleanSong")
        // Disable flags accumulate from both layers.
        assertThat(resolved.videoDisabled).isTrue()
    }

    @Test
    fun playlistWins_letsPlaylistOverrideSong_exceptRowScopedOverride() {
        val playlist = PlaylistOverride(
            id = "p1",
            title = "Party",
            explicitPreference = ExplicitHandling.CLEAN_ONLY,
            defaultPlayMode = DefaultPlayerMode.LYRICS,
        )
        val song = trackOverride(explicit = ExplicitHandling.PLAY_EXPLICIT, cleanId = "cleanSong")

        val playlistWins = resolveEffectiveOverride(song, playlist, null, OverridePriority.PLAYLIST_WINS)
        assertThat(playlistWins.explicitPreference).isEqualTo(ExplicitHandling.CLEAN_ONLY)
        // Song's pinned clean upload is still reused for the clean-only playlist.
        assertThat(playlistWins.cleanVideoId).isEqualTo("cleanSong")
        assertThat(playlistWins.defaultPlayMode).isEqualTo(DefaultPlayerMode.LYRICS)

        // A song customized only inside this playlist always wins.
        val rowScoped = TrackOverride(
            id = "vid123",
            title = "Loser",
            artist = "Tame Impala",
            explicitPreference = ExplicitHandling.PLAY_EXPLICIT,
            defaultPlayMode = DefaultPlayerMode.VIDEO,
        )
        val withRow = resolveEffectiveOverride(song, playlist, rowScoped, OverridePriority.PLAYLIST_WINS)
        assertThat(withRow.explicitPreference).isEqualTo(ExplicitHandling.PLAY_EXPLICIT)
        assertThat(withRow.cleanVideoId).isNull()
        assertThat(withRow.defaultPlayMode).isEqualTo(DefaultPlayerMode.VIDEO)
    }

    @Test
    fun trackWins_playlistOnlyFillsUnsetFields() {
        val resolved = resolveEffectiveOverride(
            track = trackOverride(explicit = null),
            playlist = PlaylistOverride(
                id = "p1",
                title = "Chill",
                explicitPreference = ExplicitHandling.PREFER_CLEAN,
                canvasDisabled = true,
            ),
            playlistTrack = null,
            priority = OverridePriority.TRACK_WINS,
        )
        assertThat(resolved.explicitPreference).isEqualTo(ExplicitHandling.PREFER_CLEAN)
        assertThat(resolved.canvasDisabled).isTrue()
    }

    @Test
    fun manualAudioSource_isCarriedFromWinningLayerAsABundle() {
        val song = EffectiveTrackOverride(
            preferredAudioVideoId = "songVid",
            preferredAudioLabel = "Song pick",
        )
        val playlist = EffectiveTrackOverride(
            preferredAudioUrl = "https://example.com/p.mp3",
            preferredAudioMime = "audio/mpeg",
            preferredAudioLabel = "Playlist pick",
        )
        val trackWins = mergeEffectiveOverrides(song, playlist)
        assertThat(trackWins.preferredAudioVideoId).isEqualTo("songVid")
        assertThat(trackWins.preferredAudioUrl).isNull()
        assertThat(trackWins.hasManualAudioSource).isTrue()

        val playlistWins = mergeEffectiveOverrides(playlist, song)
        assertThat(playlistWins.preferredAudioUrl).isEqualTo("https://example.com/p.mp3")
        assertThat(playlistWins.preferredAudioVideoId).isNull()
        assertThat(playlistWins.preferredAudioMime).isEqualTo("audio/mpeg")
    }

    @Test
    fun playlistTrackOverrideId_isCompositeOfPlaylistAndSong() {
        assertThat(playlistTrackOverrideId("42", "vid123")).isEqualTo("42|vid123")
        assertThat(playlistTrackOverrideId("42", "vid123"))
            .isNotEqualTo(playlistTrackOverrideId("43", "vid123"))
    }

    @Test
    fun remoteVolumeRoute_standsDownInCarsAndBluetooth() {
        // Phone speakers / wired headphones: phone volume is what the listener hears.
        assertThat(isRemoteVolumeRoute(AudioRouteKind.SPEAKER, carMode = false, bluetoothActive = false)).isFalse()
        assertThat(isRemoteVolumeRoute(AudioRouteKind.WIRED, carMode = false, bluetoothActive = false)).isFalse()
        assertThat(isRemoteVolumeRoute(AudioRouteKind.USB_DAC, carMode = false, bluetoothActive = false)).isFalse()
        // Bluetooth sinks own their volume.
        assertThat(isRemoteVolumeRoute(AudioRouteKind.BLUETOOTH, carMode = false, bluetoothActive = false)).isTrue()
        assertThat(isRemoteVolumeRoute(AudioRouteKind.SPEAKER, carMode = false, bluetoothActive = true)).isTrue()
        // Android Auto / car mode projection (USB or wireless) owns its volume even if
        // the phone's media stream reads 0.
        assertThat(isRemoteVolumeRoute(AudioRouteKind.SPEAKER, carMode = true, bluetoothActive = false)).isTrue()
        assertThat(isRemoteVolumeRoute(AudioRouteKind.USB_DAC, carMode = true, bluetoothActive = false)).isTrue()
        // Logged Subaru/Android Auto case: TYPE_REMOTE_SUBMIX (25) + BT_SCO only, no
        // A2DP, car mode possibly unreported, route monitor still thinks "speaker".
        assertThat(
            isRemoteVolumeRoute(
                AudioRouteKind.SPEAKER,
                carMode = false,
                bluetoothActive = false,
                remoteSubmixActive = true,
            ),
        ).isTrue()
    }

    @Test
    fun guessAudioMimeType_handlesCommonSources() {
        assertThat(guessAudioMimeType("https://cdn.example/song.mp3?token=1")).isEqualTo("audio/mpeg")
        assertThat(guessAudioMimeType("https://cdn.example/song.m4a")).isEqualTo("audio/mp4")
        assertThat(guessAudioMimeType("https://cdn.example/playlist.m3u8?x=1")).isEqualTo("application/x-mpegURL")
        assertThat(guessAudioMimeType("https://cdn.example/track.flac")).isEqualTo("audio/flac")
    }

    @Test
    fun cleanMarkerStripping_preparesIndependentCleanUploadTitles() {
        assertThat(stripCleanAndNoiseMarkers("Tame Impala - Loser (Clean - Lyrics)"))
            .isEqualTo("Tame Impala - Loser")
        assertThat(stripCleanAndNoiseMarkers("Loser (Clean Version)")).isEqualTo("Loser")
        assertThat(stripCleanAndNoiseMarkers("Loser [Clean]")).isEqualTo("Loser")
        assertThat(titleNamesArtist("Tame Impala - Loser (Clean - Lyrics)", "Tame Impala")).isTrue()
        assertThat(titleNamesArtist("Loser (Clean Version)", "Tame Impala")).isFalse()
    }

    @Test
    fun shuffleOrder_alwaysPutsSelectedSongFirst_andKeepsUnplayedAhead() {
        val order = MusicPlayer.buildFreshShuffleOrder(
            totalCount = 6,
            currentIndex = 3,
            mediaKeyAt = { "vid$it" },
            songSignatureAt = { "song$it|artist" },
            playedKeys = setOf("vid0", "vid1"),
            playedSignatures = setOf("song0|artist", "song1|artist"),
            random = Random(7),
        )
        assertThat(order).hasSize(6)
        assertThat(order.first()).isEqualTo(3)
        assertThat(order.subList(0, 4)).containsExactly(3, 2, 4, 5)
        assertThat(order.subList(4, 6)).containsExactly(0, 1)
    }

    @Test
    fun bulkLikeIntents_queueAllTracksInOneJournal() {
        val tracks = (0 until 3).map { i ->
            GeneratedTrack(
                name = "Song $i",
                artist = "Artist $i",
                url = "https://music.youtube.com/watch?v=vid%08d".format(i),
            )
        }
        val journal = LikeSyncJournal().withIntents(tracks.map { it to true }, "acct")
        assertThat(journal.pending).hasSize(3)
        assertThat(journal.revision).isEqualTo(3)
        assertThat(journal.pending.all { it.liked && it.account == "acct" }).isTrue()
    }
}
