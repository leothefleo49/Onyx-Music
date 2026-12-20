package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.jam.JamNearbyDiscovery
import com.lastwave.app.data.jam.JamProtocolConstants
import com.lastwave.app.data.jam.NearbyJamRoom
import com.lastwave.app.data.search.SearchRepository
import com.lastwave.app.data.search.SearchResultItem
import com.lastwave.app.data.search.SearchResultType
import com.lastwave.app.data.search.searchNormalize
import com.lastwave.app.diagnostics.AutoBugDetector
import com.lastwave.app.diagnostics.FlightEvent
import com.lastwave.app.diagnostics.FlightRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1637RegressionTest {

    @Test
    fun autoBug_expectedThirdPartyRateLimitsAreNotAppNetworkStorms() {
        val spotify429 = FlightEvent(
            seq = 1, tsMs = 1, monoMs = 1, category = FlightRecorder.CAT_NETWORK,
            screen = "search", action = "GET api.spotify.com", target = "/v1/search",
            detail = "", result = "429",
        )
        val lyrics403 = spotify429.copy(action = "GET lyrics-api.boidu.dev", result = "403")
        val google403 = spotify429.copy(action = "GET rr3---sn-ojvgq5-c8.googlevideo.com", target = "/videoplayback", result = "403")
        assertTrue(AutoBugDetector.isExpectedThirdPartyFailure(spotify429))
        assertTrue(AutoBugDetector.isExpectedThirdPartyFailure(lyrics403))
        assertFalse(AutoBugDetector.isExpectedThirdPartyFailure(google403))
    }

    @Test
    fun searchNormalization_foldsApostrophesSoCantMatchesCantStop() {
        assertEquals(searchNormalize("cant stop"), searchNormalize("Can't Stop"))
        assertEquals(searchNormalize("dont stop"), searchNormalize("Don't Stop"))
        assertEquals(searchNormalize("im yours"), searchNormalize("I'm Yours"))
    }

    @Test
    fun rankedSearch_putsRhcpCantStopAtTheTopForTypedQueryWithoutApostrophe() {
        val rhcp = SearchResultItem(
            name = "Can't Stop",
            artist = "Red Hot Chili Peppers",
            subtitle = "By the Way",
            url = "https://www.youtube.com/watch?v=tJolH6I3fvs",
            entityId = "tJolH6I3fvs",
            resultType = SearchResultType.TRACK,
        )
        val donToliver = SearchResultItem(
            name = "CANT STOP",
            artist = "Don Toliver",
            url = "https://www.youtube.com/watch?v=donToliver1",
            entityId = "donToliver1",
            resultType = SearchResultType.TRACK,
        )
        val unrelated = listOf(
            SearchResultItem(
                name = "Don't Stop Me Now",
                artist = "Queen",
                url = "https://www.youtube.com/watch?v=HgzGwKwLmgM",
                resultType = SearchResultType.TRACK,
            ),
            SearchResultItem(
                name = "Can't Stop Loving You Now",
                artist = "Matthew Fisher",
                url = "https://www.youtube.com/watch?v=other1",
                resultType = SearchResultType.TRACK,
            ),
            SearchResultItem(
                name = "Cant Stop This Thing We Started",
                artist = "Bryan Adams",
                url = "https://www.youtube.com/watch?v=other2",
                resultType = SearchResultType.TRACK,
            ),
        )
        val ranked = SearchRepository.rankTrackSearchResults("cant stop", listOf(unrelated[0], unrelated[1], rhcp, donToliver, unrelated[2]))
        assertThat(ranked.take(2).map { it.name }).containsExactly("CANT STOP", "Can't Stop")
        assertThat(ranked.indexOf(rhcp)).isLessThan(ranked.indexOf(unrelated[0]))
        assertThat(ranked.indexOf(rhcp)).isLessThan(ranked.indexOf(unrelated[1]))
        assertThat(ranked.indexOf(rhcp)).isLessThan(ranked.indexOf(unrelated[2]))
    }

    @Test
    fun uncleanSession_isNotReportedAsCrashAfterUpdateOrWhileIdle() {
        val updateMarker = "running pid=14639 at=1797739146853 playing=false trackLoaded=true uiVisible=true versionCode=85"
        assertFalse(
            com.lastwave.app.diagnostics.Diagnostics.shouldRecordUncleanSessionCrash(
                updateMarker,
                currentVersionCode = 86,
                packageUpdateTime = 1797739200000L,
            ),
        )
        val legacyMarker = "running pid=14639 at=1000 playing=false trackLoaded=true uiVisible=true"
        assertFalse(
            com.lastwave.app.diagnostics.Diagnostics.shouldRecordUncleanSessionCrash(
                legacyMarker,
                currentVersionCode = 86,
                packageUpdateTime = 2000L,
            ),
        )
        assertFalse(
            com.lastwave.app.diagnostics.Diagnostics.shouldRecordUncleanSessionCrash(
                "running pid=1 at=3000 playing=false trackLoaded=true uiVisible=false versionCode=86",
                currentVersionCode = 86,
                packageUpdateTime = 2000L,
            ),
        )
        assertTrue(
            com.lastwave.app.diagnostics.Diagnostics.shouldRecordUncleanSessionCrash(
                "running pid=1 at=3000 playing=true trackLoaded=true uiVisible=false versionCode=86",
                currentVersionCode = 86,
                packageUpdateTime = 2000L,
            ),
        )
    }

    @Test
    fun jamNearbyBeacon_roundTripsRoomInfo() {
        val room = NearbyJamRoom(
            code = "ab12cd",
            hostName = "Tyler",
            roomName = "Kitchen",
            roomMode = JamProtocolConstants.MODE_HOST_ONLY,
            serverUrl = "wss://jam.clashgram.org/ws",
        )
        val encoded = JamNearbyDiscovery.encodeBeacon(room)
        val decoded = JamNearbyDiscovery.parseBeacon(encoded)
        assertThat(decoded).isEqualTo(room.copy(code = "AB12CD"))
        assertNull(JamNearbyDiscovery.parseBeacon("not json"))
        assertNull(JamNearbyDiscovery.parseBeacon("""{"magic":"OTHER","code":"AB12CD"}"""))
        assertNull(JamNearbyDiscovery.parseBeacon("""{"magic":"ONYX_JAM_ROOM_V1","code":"x"}"""))
    }
}
