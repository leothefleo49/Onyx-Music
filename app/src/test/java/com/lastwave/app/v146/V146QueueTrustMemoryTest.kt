package com.lastwave.app.v146

import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.playback.resolve.BeatMatchVerifier
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.4.6: stored queue videoIds must re-prove their identity against catalog
 * metadata (the exact gate fresh playback search uses), and the trust memory
 * proving them must survive restarts — so pre-fix queues heal in place instead
 * of replaying a remix or completely different song forever.
 */
class V146QueueTrustMemoryTest {

    @Before
    fun resetMemory() {
        BeatMatchVerifier.setMemoryWriter(null)
        BeatMatchVerifier.hydrateMemory("{}")
    }

    @After
    fun tearDown() {
        BeatMatchVerifier.setMemoryWriter(null)
        BeatMatchVerifier.hydrateMemory("{}")
    }

    private fun video(
        title: String,
        artist: String,
        durationSec: Int?,
        album: String? = null,
        videoId: String = "vid_$title",
    ) = YouTubeMusicTrack(
        videoId = videoId,
        title = title,
        artist = artist,
        album = album,
        durationSeconds = durationSec,
    )

    // ------------------------------------------------------------------
    // 1. Stored-id metadata verdicts (same gate fresh search applies)
    // ------------------------------------------------------------------

    @Test
    fun `exact recording metadata is accepted as a stored id`() {
        assertTrue(
            TextMatch.isAcceptedPlaybackMatch(
                video("Anti-Hero", "Taylor Swift", 200),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
        // Official video with a longer intro/outro still counts as the same take.
        assertTrue(
            TextMatch.isAcceptedPlaybackMatch(
                video("Anti-Hero", "Taylor Swift", 240),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
    }

    @Test
    fun `remix metadata is rejected for the original`() {
        assertFalse(
            "remix title must not answer for the studio cut",
            TextMatch.isAcceptedPlaybackMatch(
                video("Anti-Hero (Remix)", "Taylor Swift", 200),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
        assertFalse(
            TextMatch.isAcceptedPlaybackMatch(
                video("Anti-Hero (Sped Up)", "Taylor Swift", 200),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
    }

    @Test
    fun `completely different song by the same artist is rejected`() {
        assertFalse(
            TextMatch.isAcceptedPlaybackMatch(
                video("Cruel Summer", "Taylor Swift", 200),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
        // Same runtime, same artist, different song — the exact poison an old
        // queue could carry past the duration-only guard.
        assertFalse(
            TextMatch.isAcceptedPlaybackMatch(
                video("In My Head", "Ava Max", 180),
                title = "In My Mind",
                artist = "Ava Max",
                expectedDurationMs = 180_000L,
            ),
        )
    }

    @Test
    fun `cover channel metadata is rejected`() {
        assertFalse(
            TextMatch.isAcceptedPlaybackMatch(
                video("Anti-Hero", "Lofi Girl", 200),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
    }

    @Test
    fun `severely shifted runtime is rejected even with identical title and artist`() {
        assertFalse(
            "90s snippet vs 200s catalog runtime is not the same master",
            TextMatch.isAcceptedPlaybackMatch(
                video("Anti-Hero", "Taylor Swift", 90),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
    }

    @Test
    fun `album take markers are rejected`() {
        assertFalse(
            TextMatch.isAcceptedPlaybackMatch(
                video("Anti-Hero", "Taylor Swift", 200, album = "Lo-Fi Remixes"),
                title = "Anti-Hero",
                artist = "Taylor Swift",
                expectedDurationMs = 200_000L,
            ),
        )
    }

    @Test
    fun `tracks without artist metadata still validate on title and runtime`() {
        assertTrue(
            TextMatch.isAcceptedPlaybackMatch(
                video("Some Song", "", 199),
                title = "Some Song",
                artist = "Unknown artist",
                expectedDurationMs = 200_000L,
            ),
        )
    }

    // ------------------------------------------------------------------
    // 2. Trust memory survives restarts (the "previous queue" fix)
    // ------------------------------------------------------------------

    @Test
    fun `rejections confirmations previews and verdicts survive a restart round trip`() {
        val preview = "https://audio.example/preview-abc.mp3"
        val key = BeatMatchVerifier.trackKey("Anti-Hero", "Taylor Swift")

        BeatMatchVerifier.rememberPreviewUrl(key, preview)
        BeatMatchVerifier.rememberRejectedVideoId(preview, "POISONED_ID", key)
        BeatMatchVerifier.rememberStoredIdIdentity("POISONED_ID", false)
        BeatMatchVerifier.rememberStoredIdIdentity("GOOD_ID", true)
        BeatMatchVerifier.recordVerification(
            previewUrl = preview,
            videoId = "GOOD_ID",
            trackKey = key,
            result = BeatMatchVerifier.BeatMatchResult(
                correlation = 0.9f,
                peakMargin = 2f,
                bestOffsetMs = 120L,
                isConfirmedSameRecording = true,
                isRejectedDifferentBeat = false,
            ),
        )
        val persisted = BeatMatchVerifier.snapshotMemory()

        // Simulate an app restart: memory is wiped, then rehydrated from disk.
        BeatMatchVerifier.hydrateMemory("{}")
        assertTrue(BeatMatchVerifier.rejectedVideoIdsFor(preview, key).isEmpty())

        BeatMatchVerifier.hydrateMemory(persisted)
        assertTrue(
            "a poisoned queue id must stay rejected after restart",
            "POISONED_ID" in BeatMatchVerifier.rejectedVideoIdsFor(preview, key),
        )
        assertEquals("GOOD_ID", BeatMatchVerifier.confirmedVideoIdFor(preview, key))
        assertEquals(preview, BeatMatchVerifier.cachedPreviewUrlFor(key))
        assertEquals(false, BeatMatchVerifier.storedIdIdentity("POISONED_ID"))
        assertEquals(true, BeatMatchVerifier.storedIdIdentity("GOOD_ID"))
        assertNull(BeatMatchVerifier.storedIdIdentity("NEVER_CHECKED"))
    }

    @Test
    fun `rejecting an id drops any stale confirmation of it`() {
        val preview = "https://audio.example/preview-xyz.mp3"
        val key = BeatMatchVerifier.trackKey("Latch", "Disclosure")
        BeatMatchVerifier.recordVerification(
            previewUrl = preview,
            videoId = "BAD_TAKE",
            trackKey = key,
            result = BeatMatchVerifier.BeatMatchResult(
                correlation = 0.1f,
                peakMargin = 0.5f,
                bestOffsetMs = 0L,
                isConfirmedSameRecording = true,
                isRejectedDifferentBeat = false,
            ),
        )
        assertEquals("BAD_TAKE", BeatMatchVerifier.confirmedVideoIdFor(preview, key))

        BeatMatchVerifier.rememberRejectedVideoId(preview, "BAD_TAKE", key)
        assertNull(BeatMatchVerifier.confirmedVideoIdFor(preview, key))
        assertTrue("BAD_TAKE" in BeatMatchVerifier.rejectedVideoIdsFor(preview, key))
    }

    @Test
    fun `hydrating garbage or missing memory is a safe no-op`() {
        val key = BeatMatchVerifier.trackKey("Anti-Hero", "Taylor Swift")
        BeatMatchVerifier.rememberStoredIdIdentity("KEEP_ME", true)

        BeatMatchVerifier.hydrateMemory(null)
        BeatMatchVerifier.hydrateMemory("")
        BeatMatchVerifier.hydrateMemory("not json {{")
        assertEquals("corrupt memory must never wipe fresh state", true, BeatMatchVerifier.storedIdIdentity("KEEP_ME"))

        // A valid empty snapshot, however, replaces everything (fresh install).
        BeatMatchVerifier.hydrateMemory("{}")
        assertNull(BeatMatchVerifier.storedIdIdentity("KEEP_ME"))
    }

    // ------------------------------------------------------------------
    // 3. Write-through wiring
    // ------------------------------------------------------------------

    @Test
    fun `new verdicts are written through and unchanged verdicts are not`() {
        val written = mutableListOf<String>()
        BeatMatchVerifier.setMemoryWriter { written += it }
        try {
            BeatMatchVerifier.rememberStoredIdIdentity("VID_1", false)
            assertEquals(1, written.size)
            assertTrue("VID_1" in written.last())

            // Same verdict again: no snapshot churn.
            BeatMatchVerifier.rememberStoredIdIdentity("VID_1", false)
            assertEquals(1, written.size)

            BeatMatchVerifier.rememberStoredIdIdentity("VID_1", true)
            assertEquals(2, written.size)
            assertTrue(written.last().contains("VID_1"))
        } finally {
            BeatMatchVerifier.setMemoryWriter(null)
        }
    }
}
