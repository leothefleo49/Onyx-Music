package com.lastwave.app.v149

import com.lastwave.app.data.canvas.CanvasArtwork
import com.lastwave.app.data.canvas.CanvasSource
import com.lastwave.app.data.lyrics.LrclibLyricsApi
import com.lastwave.app.data.lyrics.LyricsPlusLyricsApi
import com.lastwave.app.data.lyrics.LyricsPlusMetadata
import com.lastwave.app.data.lyrics.LyricsRepository
import com.lastwave.app.data.lyrics.MegalobizLyricsApi
import com.lastwave.app.data.music.isSameSongVideo
import com.lastwave.app.data.playlist.PlaylistSyncLinkStore
import com.lastwave.app.data.search.SearchRepository
import com.lastwave.app.data.search.SearchResultItem
import com.lastwave.app.data.video.scoreVideoCandidate
import com.lastwave.app.ui.player.computePlaylistMembershipDiff
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite for every v1.4.9 bugfix:
 *  1. Search title-first ranking ("sad!" -> SAD! by XXXTENTACION #1 ahead of mood/vibe hits).
 *  2. Remix/compound-title lyrics, artwork, canvas & music video verification
 *     ("wrong things- (shut up my mom is calling)" by Cuna never pulls Hotel Ugly or wrong artist).
 *  3. PlaylistSyncLinkStore anti-chaining on mega-playlists + emoji-only titles ("🦋") + 111 vs 110 mirrors.
 *  4. Add-to-Playlist checklist membership diff (pre-checked boxes & unchecking Liked Songs).
 */
class V149BugfixesRegressionTest {

    // ── 1. Search title-first ranking ("sad!" -> SAD! by XXXTENTACION) ──

    @Test
    fun search_sadExclamation_ranksExactTitleSadByXxxtentacionFirst() {
        val candidates = listOf(
            SearchResultItem(name = "Sad Vibes Chill Mix", artist = "LoFi Radio", videoId = "yt1"),
            SearchResultItem(name = "Sad Song", artist = "We The Kings", videoId = "yt2"),
            SearchResultItem(name = "Broken Heart", artist = "Sad Boyz", videoId = "yt3"),
            SearchResultItem(name = "SAD!", artist = "XXXTENTACION", videoId = null), // e.g. from Spotify/Deezer
            SearchResultItem(name = "Sad", artist = "Maroon 5", videoId = "yt4"),
        )
        val ranked = SearchRepository.rankTrackSearchResults("sad!", candidates)
        assertEquals("SAD!", ranked.first().name)
        assertEquals("XXXTENTACION", ranked.first().artist)
        // Exact normalized title "Sad" ranks second, ahead of partial "Sad Song" and mood hit "Broken Heart"
        assertEquals("Sad", ranked[1].name)
        assertEquals("Sad Song", ranked[2].name)
    }

    @Test
    fun search_exactRawTitleScoreBeatsPartialAndMoodMatches() {
        val exact = SearchResultItem(name = "SAD!", artist = "XXXTENTACION")
        val normalized = SearchResultItem(name = "Sad", artist = "Maroon 5")
        val prefix = SearchResultItem(name = "Sad Song", artist = "We The Kings")
        val mood = SearchResultItem(name = "Crying in the Rain", artist = "Mood Playlist")

        val sExact = SearchRepository.scoreTrackTitleRelevance("sad!", exact)
        val sNorm = SearchRepository.scoreTrackTitleRelevance("sad!", normalized)
        val sPrefix = SearchRepository.scoreTrackTitleRelevance("sad!", prefix)
        val sMood = SearchRepository.scoreTrackTitleRelevance("sad!", mood)

        assertTrue("Exact raw title ($sExact) must beat normalized ($sNorm)", sExact > sNorm)
        assertTrue("Normalized ($sNorm) must beat prefix ($sPrefix)", sNorm > sPrefix)
        assertTrue("Prefix ($sPrefix) must beat mood ($sMood)", sPrefix > sMood)
    }

    // ── 2. Remix / compound-title lyrics, artwork, canvas & music video protection ──

    @Test
    fun lrclib_stripLeadingArtistPrefix_preservesCompoundRemixTitle() {
        val remixTitle = "wrong things- (shut up my mom is calling)"
        assertEquals(
            remixTitle,
            LrclibLyricsApi.stripLeadingArtistPrefix(remixTitle, "Cuna"),
        )
        assertEquals(
            remixTitle,
            LrclibLyricsApi.stripLeadingArtistPrefix(remixTitle),
        )
        // Legit "Artist - Song" prefix still strips when artist matches
        assertEquals(
            "Shape Of You",
            LrclibLyricsApi.stripLeadingArtistPrefix("Ed Sheeran - Shape Of You", "Ed Sheeran"),
        )
    }

    @Test
    fun lrclib_remixDoesNotMatchOriginalSongOrWrongArtist() {
        val remixTitle = "wrong things- (shut up my mom is calling)"
        assertFalse(
            LrclibLyricsApi.titlesMatch("Shut Up My Moms Calling", remixTitle, "Cuna"),
        )
        assertFalse(
            LrclibLyricsApi.artistMatches("Hotel Ugly", "Cuna"),
        )
        assertFalse(
            LrclibLyricsApi.artistMatches("Vacuna", "Cuna"),
        )
        assertTrue(
            LrclibLyricsApi.artistMatches("Cuna", "Cuna"),
        )
        assertTrue(
            LyricsRepository.isHighMismatchRiskTitle(remixTitle),
        )
        assertFalse(
            LyricsRepository.isHighMismatchRiskTitle("SAD!"),
        )
    }

    @Test
    fun canvasArtwork_rejectsWrongArtistOriginalSongAndNullMetadata() {
        val hotelUglyCanvas = CanvasArtwork(
            url = "https://example.com/canvas.mp4",
            title = "Shut Up My Moms Calling",
            artist = "Hotel Ugly",
            source = CanvasSource.SPOTIFY,
        )
        assertFalse(
            hotelUglyCanvas.matches(
                wantTitle = "wrong things- (shut up my mom is calling)",
                wantArtist = "Cuna",
                wantAlbum = null,
            ),
        )
        // Original track canvas must NOT match a remix of the same title
        val originalCanvas = CanvasArtwork(
            url = "https://example.com/orig.mp4",
            title = "Shut Up My Moms Calling",
            artist = "Hotel Ugly",
            source = CanvasSource.SPOTIFY,
        )
        assertFalse(
            originalCanvas.matches(
                wantTitle = "Shut Up My Moms Calling (Hoodtrap Remix)",
                wantArtist = "Hotel Ugly",
                wantAlbum = null,
            ),
        )
        // Missing title or artist must NOT bypass matching blindly
        val blankMetaCanvas = CanvasArtwork(
            url = "https://example.com/unknown.mp4",
            title = null,
            artist = null,
            source = CanvasSource.COMMUNITY,
        )
        assertFalse(blankMetaCanvas.matches("SAD!", "XXXTENTACION", null))
        // Substring artist trap ("Vacuna" contains "Cuna") must be rejected
        val substringArtistCanvas = CanvasArtwork(
            url = "https://example.com/sub.mp4",
            title = "wrong things",
            artist = "Vacuna",
            source = CanvasSource.SPOTIFY,
        )
        assertFalse(substringArtistCanvas.matches("wrong things", "Cuna", null))
    }

    @Test
    fun lyricsPlusAndMegalobiz_rejectMismatchedRemixMetadata() {
        val lyricsPlus = LyricsPlusLyricsApi(OkHttpClient())
        assertFalse(
            lyricsPlus.metadataMatches(
                metadata = LyricsPlusMetadata(title = "Shut Up My Moms Calling", artist = "Hotel Ugly"),
                wantTitle = "wrong things- (shut up my mom is calling)",
                wantArtist = "Cuna",
            ),
        )
        assertTrue(
            lyricsPlus.metadataMatches(
                metadata = LyricsPlusMetadata(title = "SAD!", artist = "XXXTENTACION"),
                wantTitle = "SAD!",
                wantArtist = "XXXTENTACION",
            ),
        )

        val megalobiz = MegalobizLyricsApi(OkHttpClient())
        val wrongSearchHtml = """
            <a href="/lrc/maker/download/Hotel+Ugly+Shut+Up+My+Moms+Calling.12345">Shut Up My Moms Calling</a>
        """.trimIndent()
        assertNull(
            megalobiz.verifiedLrcPathFromSearch(
                results = wrongSearchHtml,
                title = "wrong things- (shut up my mom is calling)",
                artist = "Cuna",
            ),
        )
    }

    @Test
    fun syncedVideo_rejectsDifferentArtistOfficialVideoAndSubstringChannel() {
        assertFalse(
            isSameSongVideo(
                candidateTitle = "Wrong Things (Official Music Video)",
                candidateChannel = "SonyMusic",
                candidateSeconds = 150,
                songTitle = "wrong things- (shut up my mom is calling)",
                songArtist = "Cuna",
                songDurationMs = 150_000L,
            ),
        )
        assertNull(
            scoreVideoCandidate(
                candidateTitle = "Wrong Things (Official Music Video)",
                candidateArtist = "Vacuna",
                candidateDurationSec = 150,
                wantedTitle = "wrong things",
                wantedArtist = "Cuna",
                expectedDurationMs = 150_000L,
            ),
        )
    }

    // ── 3. PlaylistSyncLinkStore anti-chaining & emoji preservation ──

    @Test
    fun playlistSyncLinkStore_emojiTitleIsNotGenericPlaceholder() {
        assertFalse(PlaylistSyncLinkStore.isGenericPlaceholderTitle("🦋"))
        assertEquals("🦋", PlaylistSyncLinkStore.normalizePlaylistTitle("🦋"))
        assertTrue(PlaylistSyncLinkStore.isGenericPlaceholderTitle("Playlist"))
        assertTrue(PlaylistSyncLinkStore.isGenericPlaceholderTitle("Spotify Playlist"))
        assertTrue(PlaylistSyncLinkStore.isGenericPlaceholderTitle("   "))
    }

    @Test
    fun playlistSyncLinkStore_megaPlaylistDoesNotSwallowSmallThemedPlaylist() {
        // 20-track themed playlist whose tracks all also appear inside a 1,337-track mega-playlist
        val smallTracks = (1..20).map { i -> setOf("norm:track$i|artist$i") }
        val megaTracks = (1..1337).map { i -> setOf("norm:track$i|artist$i") }
        val overlap = PlaylistSyncLinkStore.computeTrackOverlap(smallTracks, megaTracks)

        assertFalse(
            "A 1,337-track mega-playlist must NOT be treated as the same playlist as a 20-track named playlist",
            PlaylistSyncLinkStore.areSameLogicalPlaylist("Gym Bangers", "Yerrrp 2", overlap),
        )

        // Meanwhile a real 111 vs 110 cross-service mirror with different title still merges cleanly!
        val sp111 = (1..111).map { i -> setOf("norm:song$i|singer$i") }
        val yt110 = (1..110).map { i -> setOf("norm:song$i|singer$i") }
        val mirrorOverlap = PlaylistSyncLinkStore.computeTrackOverlap(sp111, yt110)
        assertTrue(
            "111 vs 110 cross-service mirror (Jaccard ~0.99) must still merge",
            PlaylistSyncLinkStore.areSameLogicalPlaylist("Good Vibes mostly", "Good Vibes", mirrorOverlap),
        )

        // And a genuine truncated generic "Playlist" stub (10 tracks inside a 48-track named playlist) still matches
        val stub10 = (1..10).map { i -> setOf("norm:hit$i|band$i") }
        val full48 = (1..48).map { i -> setOf("norm:hit$i|band$i") }
        val stubOverlap = PlaylistSyncLinkStore.computeTrackOverlap(stub10, full48)
        assertTrue(
            PlaylistSyncLinkStore.areSameLogicalPlaylist("Playlist", "Road Trip Favorites", stubOverlap),
        )
    }

    // ── 4. Add-to-Playlist checklist membership diff ──

    @Test
    fun playlistMembershipDiff_preCheckedBoxesHandleAddAndUnlikeCleanly() {
        val likedPlaylistId = 1L
        val gymPlaylistId = 2L
        val chillPlaylistId = 3L

        // Track starts already in Liked Songs & Gym
        val initial = setOf(likedPlaylistId, gymPlaylistId)
        // User unchecks Liked Songs and checks Chill
        val selected = setOf(gymPlaylistId, chillPlaylistId)

        val diff = computePlaylistMembershipDiff(initial, selected)
        assertTrue(diff.hasChanges)
        assertEquals(setOf(chillPlaylistId), diff.toAdd)
        assertEquals(setOf(likedPlaylistId), diff.toRemove)

        // No change when user keeps initial checkboxes untouched
        val noDiff = computePlaylistMembershipDiff(initial, initial)
        assertFalse(noDiff.hasChanges)
    }
}
