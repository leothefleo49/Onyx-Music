package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.download.DownloadSearchCache
import com.lastwave.app.data.download.PlaybackSourceMemory
import com.lastwave.app.data.download.PlaylistDownloadCheck
import com.lastwave.app.data.download.areAllPlaylistTracksDownloaded
import com.lastwave.app.data.download.buildDownloadSearchQueries
import com.lastwave.app.data.download.downloadPrimaryArtist
import com.lastwave.app.data.download.downloadedRowIdentities
import com.lastwave.app.data.download.internetArchiveAudioKind
import com.lastwave.app.data.download.internetArchiveCandidateTitle
import com.lastwave.app.data.download.isPlausibleArchiveFile
import com.lastwave.app.data.download.isPlausibleJamendoTrack
import com.lastwave.app.data.download.isTrackDownloadedIn
import com.lastwave.app.data.download.parseArchiveLengthMs
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.spotify.mirror.SpotifyMirrorSettings
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test

class V1640RegressionTest {

    @Before
    fun setUp() {
        DownloadSearchCache.clear()
        PlaybackSourceMemory.clear()
    }

    // ---- Download search queries -------------------------------------------------

    @Test
    fun primaryArtist_isFirstCreditOnly() {
        assertThat(downloadPrimaryArtist("Alex Jean, De La Cruz")).isEqualTo("Alex Jean")
        assertThat(downloadPrimaryArtist("Forrest Frank & Torey D'Shaun")).isEqualTo("Forrest Frank")
        assertThat(downloadPrimaryArtist("TobyMac feat. Forrest Frank")).isEqualTo("TobyMac")
        assertThat(downloadPrimaryArtist("Connor Price, Maverick City Music, Taylor Hill")).isEqualTo("Connor Price")
        assertThat(downloadPrimaryArtist("")).isEmpty()
    }

    @Test
    fun downloadQueries_startWithPrimaryArtist_notTheWholeCreditList() {
        val q = buildDownloadSearchQueries("Matthew 18:20", "Alex Jean, De La Cruz")
        assertThat(q.first()).isEqualTo("Matthew 18:20 Alex Jean")
        assertThat(q).contains("Matthew 18:20 Alex Jean, De La Cruz")
        assertThat(q).contains("Matthew 18:20")

        val heaven = buildDownloadSearchQueries("HEAVEN ON THIS EARTH", "Forrest Frank, Torey D'Shaun")
        assertThat(heaven.first()).isEqualTo("HEAVEN ON THIS EARTH Forrest Frank")

        val theme = buildDownloadSearchQueries("More Than Gold: THEME", "Alex Jean, Caleb Gordon")
        assertThat(theme.first()).isEqualTo("More Than Gold: THEME Alex Jean")
        assertThat(theme).contains("More Than Gold: THEME")
    }

    @Test
    fun searchCache_reusesNonEmptyResults_andNeverCachesEmptySoftBlocks() = runTest {
        var calls = 0
        val sample = listOf(YouTubeMusicTrack("v1", "Song", "Artist", null, null, 180))
        val first = DownloadSearchCache.search("k1") { calls++; sample }
        val second = DownloadSearchCache.search("k1") { calls++; sample }
        assertThat(first).isEqualTo(sample)
        assertThat(second).isEqualTo(sample)
        assertThat(calls).isEqualTo(1)

        // An empty response (soft block) must not be cached: the next call retries.
        var emptyCalls = 0
        DownloadSearchCache.search("k2") { emptyCalls++; emptyList() }
        DownloadSearchCache.search("k2") { emptyCalls++; emptyList() }
        assertThat(emptyCalls).isEqualTo(2)
    }

    // ---- Persistent "all downloaded" highlights -----------------------------------

    private val downloadedSet = setOf(
        "matthew 18 20|alex jean",
        "heaven on this earth|forrest frank",
    ).flatMap { listOf(it) }.toSet()

    @Test
    fun downloadedIdentities_matchRowsAcrossArtistCreditForms() {
        val identities = downloadedRowIdentities(
            trackKey = "alex jean, de la cruz_matthew 18:20",
            title = "Matthew 18:20",
            artist = "Alex Jean, De La Cruz",
        ).toSet()
        // The playlist entry credits only the primary artist.
        assertThat(isTrackDownloadedIn("Matthew 18:20", "Alex Jean", isLocal = false, identities)).isTrue()
        assertThat(isTrackDownloadedIn("Matthew 18:20", "Alex Jean, De La Cruz", isLocal = false, identities)).isTrue()
        assertThat(isTrackDownloadedIn("Some Other Song", "Alex Jean", isLocal = false, identities)).isFalse()
        // Local/imported files never need a download.
        assertThat(isTrackDownloadedIn("Anything", "Anyone", isLocal = true, emptySet())).isTrue()
    }

    @Test
    fun allDownloadedHighlight_isDerivedFromDownloads_andClearsWhenPlaylistChanges() {
        val tracks = listOf(
            PlaylistDownloadCheck("Matthew 18:20", "Alex Jean"),
            PlaylistDownloadCheck("HEAVEN ON THIS EARTH", "Forrest Frank, Torey D'Shaun"),
        )
        assertThat(areAllPlaylistTracksDownloaded(tracks, downloadedSet)).isTrue()
        // Adding a missing song turns the highlight off.
        val withNewSong = tracks + PlaylistDownloadCheck("Brand New Song", "Artist")
        assertThat(areAllPlaylistTracksDownloaded(withNewSong, downloadedSet)).isFalse()
        // Removing a download turns it off too.
        assertThat(areAllPlaylistTracksDownloaded(tracks, setOf("matthew 18 20|alex jean"))).isFalse()
        // Empty playlist is never "fully downloaded".
        assertThat(areAllPlaylistTracksDownloaded(emptyList(), downloadedSet)).isFalse()
    }

    @Test
    fun allDownloadedHighlight_treatsLocalFilesAsDownloaded() {
        val tracks = listOf(
            PlaylistDownloadCheck("Local Track", "Me", isLocal = true),
            PlaylistDownloadCheck("Matthew 18:20", "Alex Jean", isLocal = false),
        )
        assertThat(areAllPlaylistTracksDownloaded(tracks, downloadedSet)).isTrue()
    }

    // ---- Playback source memory ("if it plays, it can be downloaded") -------------

    @Test
    fun playbackSourceMemory_remembersVideoIdAndDirectUrls() {
        PlaybackSourceMemory.record(
            title = "Loser",
            artist = "Tame Impala",
            url = "https://rr1.googlevideo.com/videoplayback?id=1",
            mimeType = "audio/webm",
            bitrateKbps = 160,
            audioCodec = "OPUS",
            youtubeVideoId = "cleanVid123",
            nowMs = 1_000L,
        )
        val recent = PlaybackSourceMemory.recent("Loser", "Tame Impala", nowMs = 2_000L)
        assertThat(recent).isNotNull()
        assertThat(recent!!.youtubeVideoId).isEqualTo("cleanVid123")

        PlaybackSourceMemory.record(
            title = "Some Song",
            artist = "Artist",
            url = "https://prod-1.storage.jamendo.com/?trackid=42&format=flac",
            mimeType = "audio/flac",
            bitrateKbps = null,
            audioCodec = "FLAC",
            losslessFormatId = 6,
            nowMs = 1_000L,
        )
        val direct = PlaybackSourceMemory.recent("Some Song", "Artist", nowMs = 2_000L)
        assertThat(direct).isNotNull()
        assertThat(direct!!.youtubeVideoId).isNull()
        assertThat(direct.isHls).isFalse()
        assertThat(direct.losslessFormatId).isEqualTo(6)

        // Local files are never remembered as downloadable sources.
        PlaybackSourceMemory.record("Local", "Me", "file:///storage/song.mp3", "audio/mpeg", 320, "MP3")
        assertThat(PlaybackSourceMemory.recent("Local", "Me")).isNull()

        // Expired entries fall out.
        assertThat(PlaybackSourceMemory.recent("Some Song", "Artist", nowMs = 1_000L + 46 * 60_000L)).isNull()
    }

    // ---- Jamendo / Internet Archive helpers ----------------------------------------

    @Test
    fun jamendoGate_acceptsCloseMatch_rejectsWrongArtistOrRuntime() {
        val ok = isPlausibleJamendoTrack(
            candidateTitle = "Morning Relaxing Lounge",
            candidateArtist = "Sevennotes",
            wantedTitle = "Morning Relaxing Lounge",
            wantedArtist = "Sevennotes",
            candidateDurationMs = 132_000L,
            expectedDurationMs = 133_000L,
        )
        assertThat(ok).isNotNull()
        assertThat(
            isPlausibleJamendoTrack("Morning Relaxing Lounge", "Some Cover Band", "Morning Relaxing Lounge", "Sevennotes", 132_000L, 133_000L),
        ).isNull()
        assertThat(
            isPlausibleJamendoTrack("Morning Relaxing Lounge", "Sevennotes", "Morning Relaxing Lounge", "Sevennotes", 200_000L, 133_000L),
        ).isNull()
    }

    @Test
    fun internetArchiveHelpers_pickFlacAndParseMetadata() {
        assertThat(internetArchiveAudioKind("track.flac", "24bit Flac")!!.isLossless).isTrue()
        assertThat(internetArchiveAudioKind("track.flac", "24bit Flac")!!.mimeType).isEqualTo("audio/flac")
        assertThat(internetArchiveAudioKind("song.mp3", "VBR MP3")!!.bitrateKbps).isEqualTo(256)
        assertThat(internetArchiveAudioKind("song.mp3", "128Kbps MP3")!!.bitrateKbps).isEqualTo(128)
        assertThat(internetArchiveAudioKind("cover.jpg", "JPEG")).isNull()
        assertThat(parseArchiveLengthMs("245.5")).isEqualTo(245_500L)
        assertThat(parseArchiveLengthMs("4:05")).isEqualTo(245_000L)
        assertThat(internetArchiveCandidateTitle("03 - Song Name.flac", null)).isEqualTo("Song Name")
        assertThat(internetArchiveCandidateTitle("x.flac", "Real Title")).isEqualTo("Real Title")

        val score = isPlausibleArchiveFile(
            fileTitle = "Song Name",
            fileArtist = "Artist",
            itemTitle = "Live at the Hall",
            wantedTitle = "Song Name",
            wantedArtist = "Artist",
            candidateDurationMs = 245_000L,
            expectedDurationMs = 246_000L,
        )
        assertThat(score).isNotNull()
        assertThat(
            isPlausibleArchiveFile("Different Song", "Artist", "Live at the Hall", "Song Name", "Artist", 245_000L, 246_000L),
        ).isNull()
    }

    @Test
    fun spotifyMirrorSettings_autoDownloadDefaultsOn() {
        assertThat(SpotifyMirrorSettings().autoDownloadMirroredTracks).isTrue()
    }
}
