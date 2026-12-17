package com.lastwave.app.data.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.lastwave.app.playback.resolve.BeatMatchVerifier
import org.junit.Test

class TopicArtistCreditsTest {

    private val honeyPieDescription = """
        Provided to YouTube by Label Worx Limited

        HONEY PIE FUNK ? Habazane ? nulled. ? Hwungii

        HONEY PIE FUNK

        ? Tribal Trap
        Released on: 2026-04-24
    """.trimIndent()

    @Test
    fun `release topic channel uses label-delivered artist credits from description`() {
        val artist = TextMatch.resolveYoutubeArtist(
            rawAuthor = "Release - Topic",
            videoTitle = "HONEY PIE FUNK",
            description = honeyPieDescription,
        )
        assertEquals("Habazane, nulled., Hwungii", artist)
    }

    @Test
    fun `generic topic channel without credits is unverifiable instead of a bogus artist`() {
        assertNull(TextMatch.resolveYoutubeArtist("Release - Topic", "HONEY PIE FUNK", null))
        assertTrue(TextMatch.isUninformativeArtistName("Release - Topic"))
        assertTrue(TextMatch.isUninformativeArtistName("Release"))
    }

    @Test
    fun `normal artist topic channel still resolves without a description`() {
        assertEquals("Habazane", TextMatch.resolveYoutubeArtist("Habazane - Topic", "Song", null))
        assertEquals("Some Artist", TextMatch.resolveYoutubeArtist("Some Artist", "Song", null))
    }

    @Test
    fun `honey pie funk official topic video passes strict gate and wrong versions are rejected`() {
        val artist = TextMatch.resolveYoutubeArtist("Release - Topic", "HONEY PIE FUNK", honeyPieDescription)!!
        assertTrue(TextMatch.isVerifiedArtistMatch(artist, "Habazane, nulled., Hwungii", "HONEY PIE FUNK"))

        val official = YouTubeMusicTrack(
            videoId = "NxUf5zU0tME",
            title = "HONEY PIE FUNK",
            artist = artist,
            durationSeconds = 123,
        )
        assertTrue(
            TextMatch.isCatalogCandidate(
                candidate = official,
                title = "HONEY PIE FUNK",
                artist = "Habazane, nulled., Hwungii",
                expectedDurationMs = 122_000L,
            ),
        )
        assertTrue(
            TextMatch.matchScore(official, "HONEY PIE FUNK", "Habazane, nulled., Hwungii", 122_000L) >=
                TextMatch.MIN_RELIABLE_MATCH_SCORE,
        )

        val otherFunkVersion = official.copy(title = "HONEY PIE FUNK - Slowed", durationSeconds = 137)
        assertFalse(
            TextMatch.isCatalogCandidate(
                candidate = otherFunkVersion,
                title = "HONEY PIE FUNK",
                artist = "Habazane, nulled., Hwungii",
                expectedDurationMs = 122_000L,
            ),
        )

        val beatlesHoneyPie = YouTubeMusicTrack(
            videoId = "beatles",
            title = "Honey Pie",
            artist = "The Beatles",
            durationSeconds = 162,
        )
        assertFalse(
            TextMatch.isCatalogCandidate(
                candidate = beatlesHoneyPie,
                title = "HONEY PIE FUNK",
                artist = "Habazane, nulled., Hwungii",
                expectedDurationMs = 122_000L,
            ),
        )
    }

    @Test
    fun `stale persisted rejection verdicts are discarded on upgrade`() {
        try {
            // v1.6.31 and older snapshots had no verdictVersion and may hold the
            // false "NxUf5zU0tME is poisoned" verdict produced by the Topic bug.
            val legacy = """{"confirmed":{},"rejected":{"honey":"NxUf5zU0tME"},"previews":{},"identity":{"NxUf5zU0tME@@honey":false}}"""
            BeatMatchVerifier.hydrateMemory(legacy)
            assertTrue(BeatMatchVerifier.rejectedVideoIdsFor(null, "honey").isEmpty())
            assertNull(BeatMatchVerifier.storedIdIdentity("NxUf5zU0tME", "honey"))

            // Current-version verdicts still survive a restart untouched.
            val fresh = """{"confirmed":{"honey":"NxUf5zU0tME"},"rejected":{"honey":["BAD_TAKE"]},"previews":{},"identity":{"BAD_TAKE@@honey":false},"verdictVersion":3}"""
            BeatMatchVerifier.hydrateMemory(fresh)
            assertTrue("BAD_TAKE" in BeatMatchVerifier.rejectedVideoIdsFor(null, "honey"))
            assertEquals(false, BeatMatchVerifier.storedIdIdentity("BAD_TAKE", "honey"))
            assertEquals("NxUf5zU0tME", BeatMatchVerifier.confirmedVideoIdFor(null, "honey"))
        } finally {
            BeatMatchVerifier.hydrateMemory("{}")
        }
    }
}
