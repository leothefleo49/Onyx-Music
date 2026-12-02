package com.lastwave.app.v136

import com.lastwave.app.data.lossless.LosslessMusicApi
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.repository.HomeTrack
import com.lastwave.app.data.scrobble.DedupScope
import com.lastwave.app.data.scrobble.OnyxNotificationScrobblerService
import com.lastwave.app.data.scrobble.ScrobbleDeduplicator
import com.lastwave.app.data.scrobble.ScrobbleEventEntity
import com.lastwave.app.data.scrobble.normalizeScrobbleTrackKey
import com.lastwave.app.playback.resolve.BeatMatchVerifier
import com.lastwave.app.ui.home.HomeViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class V136MatchingAndDedupTest {

    // -------------------------------------------------------------------------
    // 1. Track Title, Artist & Variant Matching (e.g. "clouds" by "JVKE")
    // -------------------------------------------------------------------------

    @Test
    fun `single-word title clouds rejects unrelated two-word songs and variants`() {
        assertTrue(TextMatch.isSafeTitleMatch("clouds", "clouds", artist = "JVKE"))
        assertTrue(TextMatch.isSafeTitleMatch("Clouds (Official Audio)", "clouds", artist = "JVKE"))
        assertTrue(TextMatch.isSafeTitleMatch("JVKE - clouds (Official Lyric Video)", "clouds", artist = "JVKE"))

        // Previously Dice(1, 2) = 66 >= 65 falsely allowed unrelated 2-word songs!
        assertFalse(TextMatch.isSafeTitleMatch("Dark Clouds", "clouds"))
        assertFalse(TextMatch.isSafeTitleMatch("White Clouds", "clouds"))
        assertFalse(TextMatch.isSafeTitleMatch("Clouds Above", "clouds"))
        assertFalse(TextMatch.isSafeTitleMatch("Pink Clouds", "clouds"))

        // Variant & remix rejections
        assertFalse(TextMatch.isSafeTitleMatch("clouds (Phonk Remix)", "clouds"))
        assertFalse(TextMatch.isSafeTitleMatch("clouds (Stripped)", "clouds"))
        assertFalse(TextMatch.isSafeTitleMatch("clouds (Hardstyle)", "clouds"))
        assertFalse(TextMatch.isSafeTitleMatch("clouds (Slowed + Reverb)", "clouds"))
        assertFalse(TextMatch.isSafeTitleMatch("clouds (Piano Cover)", "clouds"))
    }

    @Test
    fun `verified artist check rejects blank, single-char substring, and stop-word collisions`() {
        assertTrue(TextMatch.isVerifiedArtistMatch("JVKE - Topic", "JVKE"))
        assertTrue(TextMatch.isVerifiedArtistMatch("JVKE", "JVKE"))
        assertTrue(TextMatch.isVerifiedArtistMatch("JVKE, Charlie Puth", "JVKE"))
        assertTrue(TextMatch.isVerifiedArtistMatch("Topic Channel", "JVKE", candidateTitle = "JVKE - clouds"))

        // Previously `want.contains("")` and `want.contains("v")` returned true!
        assertFalse(TextMatch.isVerifiedArtistMatch("", "JVKE"))
        assertFalse(TextMatch.isVerifiedArtistMatch("V", "JVKE"))
        assertFalse(TextMatch.isVerifiedArtistMatch("K", "JVKE"))
        assertFalse(TextMatch.isVerifiedArtistMatch("The Neighbourhood", "The Weeknd"))
        assertFalse(TextMatch.isVerifiedArtistMatch("JVKE Piano Covers", "JVKE"))
        assertFalse(TextMatch.isVerifiedArtistMatch("Random Lofi Channel", "JVKE", candidateTitle = "Clouds Lofi"))
    }

    @Test
    fun `LosslessMusicApi catalog candidate parsing never discards unrecognized prefix`() {
        val candidate = LosslessMusicApi.parseTitle(
            raw = "Something Else - Clouds",
            artist = "Random Artist",
            stripUnrecognizedPrefix = false,
        )
        assertNotEquals("clouds", candidate.core)
        assertTrue("something" in candidate.words)
        assertTrue("clouds" in candidate.words)
    }

    // -------------------------------------------------------------------------
    // 2. BeatMatchVerifier Cache Keys & Chorus-Offset Onset Matching
    // -------------------------------------------------------------------------

    @Test
    fun `BeatMatchVerifier envelopeCacheKey distinguishes YouTube googlevideo URLs with different query strings`() {
        val urlA = "https://rr3---sn-a5mlrnls.googlevideo.com/videoplayback?expire=1730000000&id=o-AAA111&itag=251"
        val urlB = "https://rr3---sn-a5mlrnls.googlevideo.com/videoplayback?expire=1730000000&id=o-BBB222&itag=251"

        val keyA = BeatMatchVerifier.envelopeCacheKey(urlA)
        val keyB = BeatMatchVerifier.envelopeCacheKey(urlB)
        assertNotEquals("Different googlevideo streams must never share an onset cache key", keyA, keyB)

        val explicitA = BeatMatchVerifier.envelopeCacheKey(urlA, explicitKey = "o7rdlWVnRrc")
        val explicitB = BeatMatchVerifier.envelopeCacheKey(urlB, explicitKey = "wrongVideo1")
        assertNotEquals(explicitA, explicitB)
    }

    @Test
    fun `BeatMatchVerifier locks onto a 30s chorus preview embedded at 85s inside a 150s candidate and rejects wrong beats`() {
        // 50ms hop -> 20 hops/sec. Candidate = 150s (3000 hops), reference = 28s (560 hops).
        // Use a deterministic pseudo-random transient onset sequence matching real non-periodic song structure.
        val rngA = java.util.Random(42L)
        val cand = FloatArray(3_000) {
            if (rngA.nextFloat() < 0.28f) rngA.nextFloat() * 1.5f + 0.2f else 0f
        }
        // Chorus slice starting at 85s (hop 1700), with mild bitrate/noise perturbation
        val chorusOffsetHops = 1_700
        val noiseRng = java.util.Random(7L)
        val ref = FloatArray(560) { j ->
            (cand[chorusOffsetHops + j] * 0.90f + noiseRng.nextFloat() * 0.05f)
        }

        val matched = BeatMatchVerifier.computeBeatMatchConfidence(ref, cand)
        assertTrue("Expected chorus preview at 85s to confirm same recording (corr=${matched.correlation}, margin=${matched.peakMargin})", matched.isConfirmedSameRecording)
        assertFalse(matched.isRejectedDifferentBeat)
        assertEquals(85_000L, matched.bestOffsetMs)

        // Completely different song onset pattern
        val rngB = java.util.Random(999L)
        val wrongSong = FloatArray(3_000) {
            if (rngB.nextFloat() < 0.28f) rngB.nextFloat() * 1.5f + 0.2f else 0f
        }
        val rejected = BeatMatchVerifier.computeBeatMatchConfidence(ref, wrongSong)
        assertFalse(rejected.isConfirmedSameRecording)
        assertTrue("Expected unrelated beat to be rejected (corr=${rejected.correlation})", rejected.isRejectedDifferentBeat)
    }

    // -------------------------------------------------------------------------
    // 3. Stats -> List Unified Merge (No More Minute-Boundary Duplicates!)
    // -------------------------------------------------------------------------

    @Test
    fun `mergeUnifiedRecentTracks collapses minute-boundary and latency-skewed duplicates while keeping real back-to-back replays`() {
        // Local Room play at 12:00:58.420 vs Last.fm play at 12:01:02.000 (straddles minute boundary!)
        val t1Local = 1_732_968_058_420L
        val t1Remote = 1_732_968_062_000L
        // Genuine second replay 3m10s later, logged by both Room and Last.fm (85s 50%-mark skew)
        val t2Local = t1Local + 190_000L
        val t2Remote = t2Local + 85_000L

        val localTracks = listOf(
            HomeTrack(name = "clouds", artist = "JVKE", artworkUrl = null, timestampMillis = t2Local, playCount = 1, album = "clouds - Single", durationMs = 162_615L),
            HomeTrack(name = "clouds", artist = "JVKE", artworkUrl = null, timestampMillis = t1Local, playCount = 1, album = "clouds - Single", durationMs = 162_615L),
        )
        val remoteTracks = listOf(
            HomeTrack(name = "Clouds", artist = "JVKE", artworkUrl = "https://art.example/clouds.jpg", timestampMillis = t2Remote, playCount = 1),
            HomeTrack(name = "Clouds", artist = "JVKE", artworkUrl = "https://art.example/clouds.jpg", timestampMillis = t1Remote, playCount = 1),
        )

        val merged = HomeViewModel.mergeUnifiedRecentTracks(localTracks, remoteTracks)
        assertEquals("Two genuine plays across Room + Last.fm must merge to exactly 2 (never 3 or 4)", 2, merged.size)
        // Local richer metadata preserved AND remote artwork carried over
        assertEquals(162_615L, merged[0].durationMs)
        assertEquals("https://art.example/clouds.jpg", merged[0].artworkUrl)
    }

    @Test
    fun `mergeUnifiedRecentTracks collapses single play across minute boundary to 1`() {
        val localTracks = listOf(
            HomeTrack(name = "clouds", artist = "JVKE", artworkUrl = null, timestampMillis = 1_732_968_059_500L, playCount = 1, durationMs = 162_615L),
        )
        val remoteTracks = listOf(
            HomeTrack(name = "clouds", artist = "JVKE", artworkUrl = null, timestampMillis = 1_732_968_061_000L, playCount = 1),
        )
        val merged = HomeViewModel.mergeUnifiedRecentTracks(localTracks, remoteTracks)
        assertEquals(1, merged.size)
    }

    // -------------------------------------------------------------------------
    // 4. External Scrobbler Restart Guard (PLAYBACK_POSITION_UNKNOWN & Glitches)
    // -------------------------------------------------------------------------

    @Test
    fun `external restart detector ignores PLAYBACK_POSITION_UNKNOWN and 1-tick 0ms glitches but detects genuine replay`() {
        val startedSec = 1_732_968_000L
        val nowAfterSongSec = startedSec + 170L

        // Unknown position (-1L) must NEVER reset scrobbled flag
        val unknownPos = OnyxNotificationScrobblerService.evaluateExternalRestart(
            rawPositionMs = -1L,
            lastKnownPosMs = 150_000L,
            durationMs = 180_000L,
            startedAtEpochSec = startedSec,
            nowEpochSec = nowAfterSongSec,
            alreadyScrobbled = true,
            previousNearStartTicks = 0,
        )
        assertFalse(unknownPos.shouldResetForReplay)
        assertEquals(0, unknownPos.nextNearStartTicks)

        // Single glitch tick at 0ms -> holds at tick 1 without resetting
        val tick1 = OnyxNotificationScrobblerService.evaluateExternalRestart(
            rawPositionMs = 0L,
            lastKnownPosMs = 150_000L,
            durationMs = 180_000L,
            startedAtEpochSec = startedSec,
            nowEpochSec = nowAfterSongSec,
            alreadyScrobbled = true,
            previousNearStartTicks = 0,
        )
        assertFalse(tick1.shouldResetForReplay)
        assertEquals(1, tick1.nextNearStartTicks)

        // If position returns to normal mid-song on next tick -> glitch cleared, never resets
        val glitchRecovered = OnyxNotificationScrobblerService.evaluateExternalRestart(
            rawPositionMs = 152_000L,
            lastKnownPosMs = 150_000L,
            durationMs = 180_000L,
            startedAtEpochSec = startedSec,
            nowEpochSec = nowAfterSongSec + 2L,
            alreadyScrobbled = true,
            previousNearStartTicks = tick1.nextNearStartTicks,
        )
        assertFalse(glitchRecovered.shouldResetForReplay)
        assertEquals(0, glitchRecovered.nextNearStartTicks)

        // Second consecutive playing tick near start (1.5s) -> confirmed genuine replay!
        val tick2 = OnyxNotificationScrobblerService.evaluateExternalRestart(
            rawPositionMs = 1_500L,
            lastKnownPosMs = 150_000L,
            durationMs = 180_000L,
            startedAtEpochSec = startedSec,
            nowEpochSec = nowAfterSongSec + 2L,
            alreadyScrobbled = true,
            previousNearStartTicks = tick1.nextNearStartTicks,
        )
        assertTrue(tick2.shouldResetForReplay)
        assertEquals(0, tick2.nextNearStartTicks)
    }

    // -------------------------------------------------------------------------
    // 5. ScrobbleDeduplicator: Pause/50%-Mark Skew, Collaborator Order & Real Replays
    // -------------------------------------------------------------------------

    @Test
    fun `ScrobbleDeduplicator merges collaborator-order and pause-skewed cross-origin plays while keeping real replays`() {
        val ownPkg = "com.leothefleo49.onyxmusic"
        val baseMs = 1_732_968_000_000L

        fun ev(
            id: Long,
            artist: String,
            title: String,
            startMs: Long,
            pkg: String,
            app: String,
            durMs: Long = 210_000L,
        ) = ScrobbleEventEntity(
            id = id,
            trackKey = normalizeScrobbleTrackKey(artist, title),
            title = title,
            artist = artist,
            durationMs = durMs,
            listenedMs = durMs,
            startedAtMs = startMs,
            scrobbledAtMs = startMs,
            sourcePackage = pkg,
            sourceAppName = app,
        )

        // Case A: Reversed collaborator order + 95s pause/50%-mark skew between Onyx and Spotify API
        val play1Onyx = ev(1L, "Future, Metro Boomin", "Like That", baseMs, ownPkg, "Onyx Music")
        val play1Spotify = ev(2L, "Metro Boomin, Future", "Like That", baseMs + 95_000L, "com.spotify.music.api", "Spotify")

        // Case B: Genuine back-to-back replay 220s later on Onyx only -> MUST NOT merge!
        val play2Onyx = ev(3L, "Future, Metro Boomin", "Like That", baseMs + 220_000L, ownPkg, "Onyx Music")

        val plan = ScrobbleDeduplicator.planDeduplication(
            allEvents = listOf(play1Onyx, play1Spotify, play2Onyx),
            ownPackage = ownPkg,
            scope = DedupScope.ALL_SAFE_OVERLAPS,
        )

        assertEquals("Exactly 1 cross-origin duplicate should be removed", 1, plan.idsToDelete.size)
        assertEquals(listOf(2L), plan.idsToDelete)
    }
}
