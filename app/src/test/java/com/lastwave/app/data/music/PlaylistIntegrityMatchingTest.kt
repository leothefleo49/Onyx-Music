package com.lastwave.app.data.music

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the wrong MONTAGEM SANTA FE 2 match that poisoned a
 * saved playlist: "MONTAGEM SANTA FÈ" (qaraqshy, 89s) was accepted for the
 * 106s "MONTAGEM SANTA FE 2" because trailing numeric title tokens were
 * ignored as noise and non-strong-artist runtime drift allowed 30s.
 */
class PlaylistIntegrityMatchingTest {

    private val wantedTitle = "MONTAGEM SANTA FE 2"
    private val wantedArtist = "qaraqshy, Dj B7 o Piranhão"
    private val expectedMs = 105_665L

    @Test
    fun `santa fe two rejects the shorter different song santa fe`() {
        val wrong = YouTubeMusicTrack(
            videoId = "aw46jjhpytQ",
            title = "MONTAGEM SANTA FÈ",
            artist = "qaraqshy",
            durationSeconds = 89,
        )
        assertFalse(TextMatch.isSafeTitleMatch(wrong.title, wantedTitle, wantedArtist))
        assertTrue(TextMatch.isSevereDurationMismatch(expectedMs, 89, hasVerifiedArtistMatch = true))
        assertFalse(
            TextMatch.isCatalogCandidate(
                candidate = wrong,
                title = wantedTitle,
                artist = wantedArtist,
                expectedDurationMs = expectedMs,
            ),
        )
        assertFalse(
            com.lastwave.app.data.download.isPlausibleDownloadCandidate(
                candidate = wrong,
                title = wantedTitle,
                artist = wantedArtist,
                expectedDurationMs = expectedMs,
            ),
        )
    }

    @Test
    fun `santa fe two accepts its matching official uploads`() {
        val topicAudio = YouTubeMusicTrack(
            videoId = "31mfKG8uOm8",
            title = "MONTAGEM SANTA FE 2",
            artist = "qaraqshy - Topic",
            durationSeconds = 106,
        )
        val officialVideo = YouTubeMusicTrack(
            videoId = "b0ABPTCfMj0",
            title = "MONTAGEM SANTA FE 2 - qaraqshy",
            artist = "qaraqshy",
            durationSeconds = 106,
        )
        assertTrue(
            TextMatch.isCatalogCandidate(
                candidate = topicAudio,
                title = wantedTitle,
                artist = wantedArtist,
                expectedDurationMs = expectedMs,
            ),
        )
        assertTrue(
            TextMatch.isCatalogCandidate(
                candidate = officialVideo,
                title = wantedTitle,
                artist = wantedArtist,
                expectedDurationMs = expectedMs,
            ),
        )
    }

    @Test
    fun `numeric title tokens distinguish different songs`() {
        assertFalse(TextMatch.isSafeTitleMatch("MONTAGEM SANTA FÈ", "MONTAGEM SANTA FE 2", wantedArtist))
        assertFalse(TextMatch.isSafeTitleMatch("Song", "Song 2", "Artist"))
        assertFalse(TextMatch.isSafeTitleMatch("Song 1", "Song 2", "Artist"))
        assertTrue(TextMatch.isSafeTitleMatch("Song 2", "Song 2 (Official Audio)", "Artist"))
        assertTrue(TextMatch.isSafeTitleMatch("Song 2 (Remastered 2011)", "Song 2", "Artist"))
    }

    @Test
    fun `fifteen second drift is the non-verified ceiling`() {
        assertFalse(TextMatch.isSevereDurationMismatch(200_000L, 215))
        assertTrue(TextMatch.isSevereDurationMismatch(200_000L, 216))
        assertTrue(TextMatch.isSevereDurationMismatch(105_665L, 89, hasVerifiedArtistMatch = true))
        // Verified artists may still have longer official videos (intros/outros).
        assertFalse(TextMatch.isSevereDurationMismatch(200_000L, 255, hasVerifiedArtistMatch = true))
    }
}
