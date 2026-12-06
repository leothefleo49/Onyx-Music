package com.lastwave.app.data.search

import org.junit.Assert.assertEquals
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
}
