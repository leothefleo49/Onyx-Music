package com.lastwave.app.data.search

import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchResultTypeTest {
    @Test
    fun allTabUsesEachItemsRealType() {
        val artist = SearchResultItem(name = "art", resultType = SearchResultType.ARTIST)
        val track = SearchResultItem(name = "song", resultType = SearchResultType.TRACK)
        assertEquals(SearchTab.ARTISTS, artist.effectiveTab(SearchTab.ALL))
        assertEquals(SearchTab.TRACKS, track.effectiveTab(SearchTab.ALL))
    }

    @Test
    fun untaggedFallbackUsesSelectedFilterAndDefaultsToTracks() {
        val item = SearchResultItem(name = "song")
        assertEquals(SearchTab.ALBUMS, item.effectiveTab(SearchTab.ALBUMS))
        assertEquals(SearchTab.TRACKS, item.effectiveTab(SearchTab.ALL))
    }

    @Test
    fun composeAllResultsSurfacesMatchingAlbumBeforeBuryingUnderTenSongs() {
        val repo = SearchRepository(
            api = mockk(relaxed = true),
            sessionPreferences = mockk(relaxed = true),
            innerTube = mockk(relaxed = true),
            relatedGraph = mockk(relaxed = true),
            http = mockk(relaxed = true),
            playlistRepository = mockk(relaxed = true),
            localOfflineRepository = mockk(relaxed = true),
            multiSourceSearch = mockk(relaxed = true),
            geniusLyricsApi = mockk(relaxed = true),
            musixmatchLyricsApi = mockk(relaxed = true),
            downloadedTrackDao = mockk(relaxed = true),
            songPlayStatsDao = mockk(relaxed = true),
            searchHistoryRepository = mockk(relaxed = true),
            audiusApi = mockk(relaxed = true),
        )
        val songs = (1..10).map { i ->
            SearchResultItem(
                name = "Grinch Track $i",
                artist = "Tyler, The Creator",
                videoId = "vid$i",
                entityId = "vid$i",
                resultType = SearchResultType.TRACK,
            )
        }
        val album = SearchResultItem(
            name = "Music Inspired by Illumination & Dr. Seuss' The Grinch",
            artist = "Tyler, The Creator",
            entityId = "MPREb_grinch",
            resultType = SearchResultType.ALBUM,
        )

        val composed = repo.composeAllResults(
            query = "the grinch",
            tracks = songs,
            local = emptyList(),
            artists = emptyList(),
            albums = listOf(album),
            playlists = emptyList(),
            podcasts = emptyList(),
        )

        val albumIndex = composed.indexOfFirst { it.resultType == SearchResultType.ALBUM }
        assertTrue("Expected matching album near the top, got index $albumIndex", albumIndex in 0..2)
    }
}
