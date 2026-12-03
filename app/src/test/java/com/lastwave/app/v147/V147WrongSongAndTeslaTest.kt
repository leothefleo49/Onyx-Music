package com.lastwave.app.v147

import android.support.v4.media.session.PlaybackStateCompat
import com.lastwave.app.data.addon.HybridMediaServer
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.lossless.LosslessMusicApi
import com.lastwave.app.data.lossless.NativeSecrets
import com.lastwave.app.data.lossless.TidalCandidateItem
import com.lastwave.app.data.music.YouTubeAudioStream
import com.lastwave.app.data.playlist.isLikedIn
import com.lastwave.app.data.playlist.likedMarkers
import com.lastwave.app.data.plugin.ModuleManager
import com.lastwave.app.playback.MAX_AVRCP_BUFFERING_STATE_MS
import com.lastwave.app.playback.MusicPlayerState
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.resolve.BeatMatchVerifier
import com.lastwave.app.playback.resolve.TrackIdentity
import com.lastwave.app.playback.resolve.toStreamCache
import com.lastwave.app.playback.resolve.toYouTubeAudioStream
import com.lastwave.app.playback.resolveSessionPlaybackState
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.4.7 regressions:
 * - Track-scoped stored-id verdicts (one song's valid videoId must never vouch for another song poisoned with it)
 * - Stream-level resolvedTitle / resolvedArtist preservation across StreamCache round-trips
 * - Lossless single-word artist false-positive veto, strict per-word title matching, credit-clause version tags,
 *   and unconditional rejection of unrecognized DJ/remix brackets
 * - Liked-songs heart matching across harmless YouTube suffixes while keeping remixes separate
 * - Tesla AVRCP PlaybackStateCompat: never emit STATE_BUFFERING when paused, and cap prolonged buffering
 */
class V147WrongSongAndTeslaTest {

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

    private fun api() = LosslessMusicApi(
        OkHttpClient(),
        mockk<ModuleManager>(relaxed = true),
        mockk<NativeSecrets>(relaxed = true),
        mockk<SettingsPreferences>(relaxed = true),
        mockk<HybridMediaServer>(relaxed = true),
    )

    private fun candidate(
        title: String,
        artist: String,
        durationSec: Int,
        album: String = "",
        performers: String = artist,
        id: Long = 1L,
    ) = TidalCandidateItem(
        id = id,
        title = title,
        duration = durationSec,
        performerName = artist,
        albumArtistName = artist,
        albumTitle = album,
        performers = performers,
    )

    // ------------------------------------------------------------------
    // 1. Track-scoped stored videoId trust memory
    // ------------------------------------------------------------------

    @Test
    fun `stored videoId trust verdict is strictly scoped per trackKey`() {
        val songA = BeatMatchVerifier.trackKey("golden hour", "JVKE")
        val songB = BeatMatchVerifier.trackKey("this is what falling in love feels like", "JVKE")

        // Song A proves videoId PEM0Vs8jf1w belongs to Song A.
        BeatMatchVerifier.rememberStoredIdIdentity("PEM0Vs8jf1w", true, songA)
        assertEquals(true, BeatMatchVerifier.storedIdIdentity("PEM0Vs8jf1w", songA))

        // Song B poisoned with PEM0Vs8jf1w MUST NOT inherit Song A's true verdict!
        assertNull(
            "a videoId verified for Song A must never bypass verification for Song B",
            BeatMatchVerifier.storedIdIdentity("PEM0Vs8jf1w", songB),
        )

        // Marking PEM0Vs8jf1w wrong for Song B must not taint Song A.
        BeatMatchVerifier.rememberStoredIdIdentity("PEM0Vs8jf1w", false, songB)
        assertEquals(false, BeatMatchVerifier.storedIdIdentity("PEM0Vs8jf1w", songB))
        assertEquals(true, BeatMatchVerifier.storedIdIdentity("PEM0Vs8jf1w", songA))

        // Legacy v1.4.6 bare-id verdicts must not satisfy track-scoped lookups.
        BeatMatchVerifier.rememberStoredIdIdentity("LEGACY_ID", true)
        assertNull(BeatMatchVerifier.storedIdIdentity("LEGACY_ID", songB))
    }

    @Test
    fun `stream cache preserves resolved video title and artist across round-trips`() {
        val stream = YouTubeAudioStream(
            videoId = "abc12345678",
            url = "https://example.invalid/audio.webm",
            itag = 251,
            mimeType = "audio/webm",
            codec = "opus",
            bitrate = 135_000,
            sampleRateHz = 48_000,
            durationMs = 205_000L,
            contentLength = 3_400_000L,
            isAdaptive = true,
            clientProfile = "ANDROID_VR",
            authScope = "anonymous",
            expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
            resolvedTitle = "Clouds (Piano Version)",
            resolvedArtist = "Piano Cover Channel",
        )
        val cached = stream.toStreamCache(TrackIdentity("t1", "abc12345678"))
        assertEquals("Clouds (Piano Version)", cached.resolvedTitle)
        assertEquals("Piano Cover Channel", cached.resolvedArtist)

        val restored = cached.toYouTubeAudioStream()
        assertEquals("Clouds (Piano Version)", restored.resolvedTitle)
        assertEquals("Piano Cover Channel", restored.resolvedArtist)
    }

    // ------------------------------------------------------------------
    // 2. Lossless wrong-song / single-word artist / remix guards
    // ------------------------------------------------------------------

    @Test
    fun `single-word artists never match different multi-word artists`() {
        val api = api()
        assertNull(
            "Lisa must not match Lisa Ono",
            api.verifiedMatchScore(candidate("Money", "Lisa Ono", 168), "Money", "Lisa", 168, null),
        )
        assertNull(
            "Future must not match Odd Future",
            api.verifiedMatchScore(candidate("Mask Off", "Odd Future", 204), "Mask Off", "Future", 204, null),
        )
        assertNull(
            "Drake must not match Nick Drake",
            api.verifiedMatchScore(candidate("Passionfruit", "Nick Drake", 298), "Passionfruit", "Drake", 298, null),
        )
        assertNull(
            "NF must not match DJ NF Beats",
            api.verifiedMatchScore(candidate("Clouds", "DJ NF Beats", 243), "Clouds", "NF", 243, null),
        )
        // Genuine match still passes cleanly.
        assertNotNull(
            api.verifiedMatchScore(candidate("Clouds", "NF", 243), "Clouds", "NF", 243, null),
        )
    }

    @Test
    fun `lossless rejects different songs with short-word edits, digit swaps, or English transliteration collisions`() {
        val api = api()
        assertNull(
            "In My Head Tonight must not match In My Bed Tonight",
            api.verifiedMatchScore(
                candidate("In My Bed Tonight", "Same Artist", 200),
                "In My Head Tonight", "Same Artist", 200, null,
            ),
        )
        assertNull(
            "Tell Me Why must not match Tell Me Who",
            api.verifiedMatchScore(
                candidate("Tell Me Who", "Same Artist", 200),
                "Tell Me Why", "Same Artist", 200, null,
            ),
        )
        assertNull(
            "Symphony No 1 must not match Symphony No 2",
            api.verifiedMatchScore(
                candidate("Symphony No 2", "Same Artist", 200),
                "Symphony No 1", "Same Artist", 200, null,
            ),
        )
        assertNull(
            "Feel must not match Fill via Indic transliteration fold",
            api.verifiedMatchScore(
                candidate("Fill", "Same Artist", 200),
                "Feel", "Same Artist", 200, null,
            ),
        )
        // Compound hyphenation still matches.
        assertNotNull(
            api.verifiedMatchScore(
                candidate("Anti Hero", "Taylor Swift", 200),
                "Anti-Hero", "Taylor Swift", 200, null,
            ),
        )
    }

    @Test
    fun `lossless rejects version tags inside credit brackets and unlabeled DJ brackets even at identical runtime`() {
        val api = api()
        assertNull(
            "(with Piano) must be flagged as a piano version",
            api.verifiedMatchScore(
                candidate("Clouds (with Piano)", "NF", 243),
                "Clouds", "NF", 243, null,
            ),
        )
        assertNull(
            "(feat. DJ X Remix) must be flagged as a remix",
            api.verifiedMatchScore(
                candidate("Latch (feat. Sam Smith Remix)", "Disclosure", 255),
                "Latch", "Disclosure", 255, null,
            ),
        )
        assertNull(
            "unrecognized DJ bracket must be rejected even with 0s runtime diff",
            api.verifiedMatchScore(
                candidate("Latch (Jamie Jones)", "Disclosure", 255),
                "Latch", "Disclosure", 255, null,
            ),
        )
    }

    // ------------------------------------------------------------------
    // 3. Liked-song heart state matching
    // ------------------------------------------------------------------

    @Test
    fun `heart state matches across YouTube display suffixes but stays off for remixes`() {
        val likedOnYt = GeneratedTrack(
            name = "golden hour (Official 4K Music Video)",
            artist = "JVKE",
            url = "https://music.youtube.com/watch?v=PEM0Vs8jf1w",
        )
        val likedKeys = likedOnYt.likedMarkers().toSet()

        val cleanPlaylistRow = GeneratedTrack(
            name = "golden hour",
            artist = "JVKE",
            url = "",
        )
        assertTrue(
            "clean studio track should light up heart when liked with Official 4K Music Video suffix",
            cleanPlaylistRow.isLikedIn(likedKeys),
        )

        val remixTrack = GeneratedTrack(
            name = "golden hour (Piano Version)",
            artist = "JVKE",
            url = "",
        )
        assertFalse(
            "piano version must NOT light up heart for original studio song",
            remixTrack.isLikedIn(likedKeys),
        )
    }

    // ------------------------------------------------------------------
    // 4. Tesla AVRCP MediaSession state truth
    // ------------------------------------------------------------------

    @Test
    fun `paused player never publishes STATE_BUFFERING to Tesla AVRCP even if isBuffering is stale`() {
        val track = PlayableTrack(title = "Anti-Hero", artist = "Taylor Swift", videoId = "b1kbLwvqugk")
        val pausedWithStaleBuffering = MusicPlayerState(
            current = track,
            isPlaying = false,
            isBuffering = true,
        )
        assertEquals(
            "paused app with stale isBuffering must emit STATE_PAUSED so Tesla never shows Playing with frozen bar",
            PlaybackStateCompat.STATE_PAUSED,
            resolveSessionPlaybackState(pausedWithStaleBuffering, engineActuallyPlaying = false),
        )
    }

    @Test
    fun `prolonged silent buffering drops to STATE_PAUSED on AVRCP until real PCM renders`() {
        val track = PlayableTrack(title = "Anti-Hero", artist = "Taylor Swift", videoId = "b1kbLwvqugk")
        val starting = MusicPlayerState(
            current = track,
            isPlaying = true,
            isBuffering = true,
        )
        // Brief startup grace window -> STATE_BUFFERING.
        assertEquals(
            PlaybackStateCompat.STATE_BUFFERING,
            resolveSessionPlaybackState(starting, engineActuallyPlaying = false, bufferingElapsedMs = 800L),
        )
        // Prolonged stall / focus refusal -> drops to STATE_PAUSED instead of hanging Tesla in Playing.
        assertEquals(
            PlaybackStateCompat.STATE_PAUSED,
            resolveSessionPlaybackState(
                starting,
                engineActuallyPlaying = false,
                bufferingElapsedMs = MAX_AVRCP_BUFFERING_STATE_MS + 500L,
            ),
        )
        // Once ExoPlayer genuinely renders audio -> STATE_PLAYING immediately.
        val playing = starting.copy(isBuffering = false)
        assertEquals(
            PlaybackStateCompat.STATE_PLAYING,
            resolveSessionPlaybackState(playing, engineActuallyPlaying = true, bufferingElapsedMs = 0L),
        )
    }
}
