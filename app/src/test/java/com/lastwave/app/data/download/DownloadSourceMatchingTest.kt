package com.lastwave.app.data.download

import com.lastwave.app.data.music.YouTubeMusicTrack
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadSourceMatchingTest {

    private fun yt(
        id: String,
        title: String,
        artist: String,
        durationSec: Int?,
    ) = YouTubeMusicTrack(
        videoId = id,
        title = title,
        artist = artist,
        durationSeconds = durationSec,
    )

    @Test
    fun `honey pie funk rejects the wrong 134s djcelex upload and accepts the official topic upload`() {
        val wantedTitle = "HONEY PIE FUNK"
        val wantedArtist = "Habazane, nulled., Hwungii"
        val expectedMs = 122_769L
        val wrong = yt("rsZcoXOWy3s", "HONEYPIE FUNK", "djcelex.", 134)
        assertFalse(
            isPlausibleDownloadCandidate(wrong, wantedTitle, wantedArtist, expectedMs, explicitVideoId = null),
        )
        val official = yt("NxUf5zU0tME", "HONEY PIE FUNK", "Habazane, nulled., Hwungii", 123)
        assertTrue(
            isPlausibleDownloadCandidate(official, wantedTitle, wantedArtist, expectedMs, explicitVideoId = null),
        )
        // A generic distributor Topic channel with an exact title/runtime is still usable.
        val genericTopic = yt("NxUf5zU0tME", "HONEY PIE FUNK", "Release - Topic", 123)
        assertTrue(
            isPlausibleDownloadCandidate(genericTopic, wantedTitle, wantedArtist, expectedMs, explicitVideoId = null),
        )
        // Wrong slowed versions are rejected even by the right artist.
        val slowed = yt("1bopEjNZXHg", "HONEY PIE FUNK - Slowed", "Habazane, nulled., Hwungii", 138)
        assertFalse(
            isPlausibleDownloadCandidate(slowed, wantedTitle, wantedArtist, expectedMs, explicitVideoId = null),
        )
        // An explicitly stored/played videoId remains trusted for resolution.
        assertTrue(
            isPlausibleDownloadCandidate(
                yt("rsZcoXOWy3s", "", "", null),
                wantedTitle,
                wantedArtist,
                expectedMs,
                explicitVideoId = "rsZcoXOWy3s",
            ),
        )
    }

    @Test
    fun `soundcloud fallback accepts exact underground funk matches and rejects derivatives`() {
        assertTrue(
            isPlausibleSoundCloudCandidate(
                candidateTitle = "KIXIA, KREZUS - HOMAGE FUNK",
                uploader = "KREZUS",
                wantedTitle = "HOMAGE FUNK",
                wantedArtist = "KIXIA, KREZUS, Mc Kaique SP",
                expectedDurationMs = 121_771L,
                candidateDurationMs = 121_817L,
            ),
        )
        assertTrue(
            isPlausibleSoundCloudCandidate(
                candidateTitle = "BREGA DO LOVE",
                uploader = "LentG",
                wantedTitle = "BREGA DO LOVE",
                wantedArtist = "Nxxkz, -Prey, Silo, Mc Gw",
                expectedDurationMs = 110_344L,
                candidateDurationMs = 110_397L,
            ),
        )
        assertFalse(
            isPlausibleSoundCloudCandidate(
                candidateTitle = "HOMAGE FUNK - KIXIA (Slowed) 1 HOUR",
                uploader = "Konstantina",
                wantedTitle = "HOMAGE FUNK",
                wantedArtist = "KIXIA, KREZUS, Mc Kaique SP",
                expectedDurationMs = 121_771L,
                candidateDurationMs = 3_690_138L,
            ),
        )
        assertFalse(
            isPlausibleSoundCloudCandidate(
                candidateTitle = "HONEYPIE FUNK",
                uploader = "djcelex.",
                wantedTitle = "HONEY PIE FUNK",
                wantedArtist = "Habazane, nulled., Hwungii",
                expectedDurationMs = 122_769L,
                candidateDurationMs = 134_000L,
            ),
        )
        assertFalse(
            isPlausibleSoundCloudCandidate(
                candidateTitle = "HOMAGE FUNK (Lofi Cover)",
                uploader = "Lofi Girl",
                wantedTitle = "HOMAGE FUNK",
                wantedArtist = "KIXIA, KREZUS, Mc Kaique SP",
                expectedDurationMs = 121_771L,
                candidateDurationMs = 121_800L,
            ),
        )
    }
}
