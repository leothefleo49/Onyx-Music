package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.model.formatArtistAudienceCount
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.collectObjects
import com.lastwave.app.data.music.collectObjectsMulti
import com.lastwave.app.data.music.isSuggestionItem
import com.lastwave.app.playback.resolve.ParallelProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1636RegressionTest {

    private fun jsonObject(raw: String): JsonObject =
        Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun collectObjects_keepsServerRelevanceOrder() {
        // Three sibling rows in one shelf: a LIFO traversal used to return them
        // reversed, so searchSongs(limit=10) kept the tail of the YTM response
        // and dropped the exact matches at the top.
        val root = Json.parseToJsonElement(
            """
            {"contents":{"musicShelfRenderer":{"contents":[
              {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"first"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"First"}]}}}]}},
              {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"second"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Second"}]}}}]}},
              {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"third"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Third"}]}}}]}}
            ]}}}
            """.trimIndent(),
        )
        val rows = mutableListOf<JsonObject>()
        collectObjects(root, "musicResponsiveListItemRenderer", rows)
        val ids = rows.map { it["playlistItemData"]!!.let { d -> (d as JsonObject)["videoId"].toString().trim('"') } }
        assertThat(ids).containsExactly("first", "second", "third").inOrder()

        val multi = collectObjectsMulti(root, setOf("musicResponsiveListItemRenderer"))
        val multiIds = multi.getValue("musicResponsiveListItemRenderer")
            .map { ((it["playlistItemData"] as JsonObject)["videoId"].toString().trim('"')) }
        assertThat(multiIds).containsExactly("first", "second", "third").inOrder()
    }

    @Test
    fun isSuggestionItem_playableRowsWithSignedInSaveMenuAreNotSuggestions() {
        // Signed-in YTM rows carry a "Save to playlist" menu action
        // (playlistEditEndpoint ACTION_ADD_VIDEO) on ordinary songs.
        val playableRow = jsonObject(
            """
            {"playlistItemData":{"videoId":"abc123"},
             "overlay":{"musicItemThumbnailOverlayRenderer":{"content":{"musicPlayButtonRenderer":{"playNavigationEndpoint":{"watchEndpoint":{"videoId":"abc123"}}}}}},
             "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song","navigationEndpoint":{"watchEndpoint":{"videoId":"abc123"}}}]}}}],
             "menu":{"menuRenderer":{"items":[{"menuServiceItemRenderer":{"serviceEndpoint":{"playlistEditEndpoint":{"actions":[{"action":"ACTION_ADD_VIDEO"}]}}}}]}}}
            """.trimIndent(),
        )
        assertFalse(isSuggestionItem(playableRow))

        // Real autocomplete suggestion: no watch target, only an add action.
        val suggestionRow = jsonObject(
            """
            {"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Some query","navigationEndpoint":{"searchEndpoint":{"query":"Some query"}}}]}}}],
             "menu":{"menuRenderer":{"items":[{"menuServiceItemRenderer":{"serviceEndpoint":{"playlistEditEndpoint":{"actions":[{"action":"ACTION_ADD_VIDEO"}]}}}}]}}}
            """.trimIndent(),
        )
        assertTrue(isSuggestionItem(suggestionRow))
    }

    @Test
    fun titleMatch_acceptsOfficialVideoWithBareFeaturingCredit() {
        assertTrue(
            TextMatch.isSafeTitleMatch(
                "Justin Bieber - Baby ft. Ludacris",
                "Baby",
                "Justin Bieber, Ludacris",
            ),
        )
        assertTrue(
            TextMatch.isSafeTitleMatch(
                "Baby (feat. Ludacris)",
                "Baby",
                "Justin Bieber, Ludacris",
            ),
        )
        // Legitimate different takes must still be rejected.
        assertFalse(TextMatch.isSafeTitleMatch("Baby (Acoustic)", "Baby", "Justin Bieber, Ludacris"))
        assertFalse(TextMatch.isSafeTitleMatch("Baby (Slowed + Reverb)", "Baby", "Justin Bieber, Ludacris"))
        assertFalse(TextMatch.isSafeTitleMatch("Baby Shark", "Baby", "Justin Bieber, Ludacris"))
    }

    @Test
    fun parallelProbe_bestPlayableWaitsForHigherRankedCandidate() = runBlocking {
        data class C(val id: String, val url: String)
        val started = System.nanoTime()
        val winner = ParallelProbe.selectBestPlayable(
            candidates = listOf(
                C("high-quality", "https://cdn.example/high"),
                C("low-quality", "https://cdn.example/low"),
            ),
            urlOf = { it.url },
            probe = { candidate ->
                if (candidate.id == "high-quality") {
                    delay(250L)
                    true
                } else {
                    delay(20L)
                    true
                }
            },
            limit = 4,
            perProbeTimeoutMs = 1_500L,
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals("high-quality", winner?.id)
        assertTrue("Expected parallel probes, took ${elapsedMs}ms", elapsedMs < 1_200L)
    }

    @Test
    fun parallelProbe_bestPlayableFallsThroughFailedTopCandidateWithoutWaitingForStalledLoser() = runBlocking {
        data class C(val id: String, val url: String)
        val started = System.nanoTime()
        val winner = ParallelProbe.selectBestPlayable(
            candidates = listOf(
                C("rejected", "https://cdn.example/rejected"),
                C("good", "https://cdn.example/good"),
                C("stalled", "https://cdn.example/stalled"),
            ),
            urlOf = { it.url },
            probe = { candidate ->
                when (candidate.id) {
                    "rejected" -> false
                    "good" -> {
                        delay(30L)
                        true
                    }
                    else -> {
                        delay(5_000L)
                        true
                    }
                }
            },
            limit = 4,
            perProbeTimeoutMs = 1_500L,
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals("good", winner?.id)
        assertTrue("Should not await the stalled lower-ranked probe, took ${elapsedMs}ms", elapsedMs < 800L)
    }

    @Test
    fun parallelProbe_bestPlayableReturnsNullWhenAllRejected() = runBlocking {
        data class C(val id: String, val url: String)
        val winner = ParallelProbe.selectBestPlayable(
            candidates = listOf(C("a", "https://cdn.example/a"), C("b", "https://cdn.example/b")),
            urlOf = { it.url },
            probe = { false },
            limit = 4,
            perProbeTimeoutMs = 200L,
        )
        assertNull(winner)
    }

    @Test
    fun artistAudienceFormatting_matchesServiceStyle() {
        assertEquals("102.1M monthly listeners", formatArtistAudienceCount(102_061_916L, "monthly listeners"))
        assertEquals("5.2K subscribers", formatArtistAudienceCount(5_200L, "subscribers"))
        assertEquals("842 fans", formatArtistAudienceCount(842L, "fans"))
    }
}
