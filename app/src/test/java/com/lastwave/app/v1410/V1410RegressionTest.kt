package com.lastwave.app.v1410

import com.lastwave.app.data.artwork.ArtworkNormalizer
import com.lastwave.app.data.network.LastFmRateGuard
import com.lastwave.app.data.playlist.DiagnosticPlaylistEntry
import com.lastwave.app.data.playlist.DiagnosticTrackEntry
import com.lastwave.app.data.playlist.PlaylistDiagnosticAndFixManager
import com.lastwave.app.data.playlist.QuickFixActionKind
import com.lastwave.app.diagnostics.AutoBugDetector
import com.lastwave.app.diagnostics.FlightEvent
import com.lastwave.app.diagnostics.FlightRecorder
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.ui.common.UnlockTouchGuard
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V1410RegressionTest {

    // ── 1. 750ms Unlock / Screen-On Accidental Touch Guard ──

    @Test
    fun unlockTouchGuard_blocksSingleAndDoubleTapsWithin750ms_andDropsOrphanUp() {
        val guard = UnlockTouchGuard(bufferMs = 750L)
        guard.onWakeOrUnlock(nowElapsedMs = 1_000L)

        // Accidental tap at +100ms is completely swallowed (DOWN, MOVE, UP).
        assertTrue(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_DOWN, 1_100L))
        assertTrue(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_MOVE, 1_250L))
        assertTrue(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_UP, 1_300L))

        // Accidental second tap (double-tap) at +600ms is swallowed even if UP arrives after +750ms!
        assertTrue(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_DOWN, 1_600L))
        assertTrue(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_MOVE, 1_760L))
        assertTrue(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_UP, 1_800L))

        // Intentional fresh tap at +750ms passes straight through!
        assertFalse(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_DOWN, 1_810L))
        assertFalse(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_MOVE, 1_830L))
        assertFalse(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_UP, 1_850L))
    }

    @Test
    fun unlockTouchGuard_allowsTouchesNormallyWhenNotWoken() {
        val guard = UnlockTouchGuard(bufferMs = 750L)
        assertFalse(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_DOWN, 5_000L))
        assertFalse(guard.shouldConsumeTouch(UnlockTouchGuard.ACTION_UP, 5_050L))
    }

    // ── 2. Reshuffle Never Replays Current or Already-Played Songs Before Unplayed ──

    @Test
    fun reshuffle_keepsCurrentAtSlot0_andPlacesAllUnplayedAheadOfPlayed() {
        val titles = (0 until 10).map { "Song $it" }
        val keys = (0 until 10).map { "vid_$it" }
        val playedKeys = setOf("vid_0", "vid_1", "vid_2", "vid_3")
        val playedSigs = setOf("song 0|artist", "song 1|artist", "song 2|artist", "song 3|artist")

        val order = MusicPlayer.buildFreshShuffleOrder(
            totalCount = 10,
            currentIndex = 4,
            mediaKeyAt = { keys[it] },
            songSignatureAt = { MusicPlayer.normalizedSongSignature(titles[it], "Artist") },
            playedKeys = playedKeys,
            playedSignatures = playedSigs,
            random = Random(42L),
        )

        assertEquals(10, order.size)
        assertEquals(10, order.toSet().size)
        // Currently playing song stays at slot 0 and NEVER appears later in the cycle.
        assertEquals(4, order[0])
        assertFalse(order.drop(1).contains(4))
        // Slots 1..5 MUST be exclusively the 5 unplayed tracks (5, 6, 7, 8, 9).
        assertEquals(setOf(5, 6, 7, 8, 9), order.subList(1, 6).toSet())
        // Previously played tracks (0, 1, 2, 3) are pushed strictly to the tail.
        assertEquals(setOf(0, 1, 2, 3), order.subList(6, 10).toSet())
    }

    @Test
    fun reshuffle_pickStartIndex_neverPicksCurrentOrRecentlyPlayedWhenUnplayedExist() {
        val titles = (0 until 8).map { "Track $it" }
        val keys = (0 until 8).map { "k_$it" }
        val playedKeys = setOf("k_0", "k_1", "k_2", "k_3")
        val playedSigs = setOf("track 0|art", "track 1|art", "track 2|art", "track 3|art")

        // Even if the caller randomly requested the currently playing track (index 3) or an old song (index 1),
        // pickFreshShuffleStartIndex selects strictly from unplayed indices (4, 5, 6, 7).
        for (req in listOf(0, 1, 2, 3)) {
            val picked = MusicPlayer.pickFreshShuffleStartIndex(
                totalCount = 8,
                requestedIndex = req,
                currentKey = "k_3",
                currentSignature = "track 3|art",
                mediaKeyAt = { keys[it] },
                songSignatureAt = { MusicPlayer.normalizedSongSignature(titles[it], "Art") },
                playedKeys = playedKeys,
                playedSignatures = playedSigs,
                random = Random(req + 99L),
            )
            assertTrue("Expected unplayed index in 4..7, got $picked", picked in 4..7)
        }
    }

    @Test
    fun reshuffle_pickStartIndex_whenAllPlayedStillAvoidsCurrentSong() {
        val keys = listOf("k_0", "k_1", "k_2")
        val picked = MusicPlayer.pickFreshShuffleStartIndex(
            totalCount = 3,
            requestedIndex = 1,
            currentKey = "k_1",
            currentSignature = "t1|a",
            mediaKeyAt = { keys[it] },
            songSignatureAt = { "t$it|a" },
            playedKeys = keys.toSet(),
            playedSignatures = setOf("t0|a", "t1|a", "t2|a"),
            random = Random(7L),
        )
        assertNotEquals(1, picked)
    }

    // ── 3. Tesla -> Headphones Network & Route Handoff Resume Logic ──

    @Test
    fun resume_refreshesRemoteStreamImmediatelyWhenNetworkChangedWhilePaused() {
        // User left Tesla (Cellular) and got home (Wi-Fi) 3 minutes later:
        // stream isn't expired yet, pause is short, but IP changed -> MUST refresh!
        assertTrue(
            MusicPlayer.shouldRefreshRemoteStreamOnResume(
                isLocalTrack = false,
                hasNonPlaceholderUri = true,
                hasPreparedEntry = true,
                isPreparedExpired = false,
                pausedDurationMs = 180_000L,
                networkChangedSincePause = true,
            ),
        )
        // Local device files never need remote network resolution.
        assertFalse(
            MusicPlayer.shouldRefreshRemoteStreamOnResume(
                isLocalTrack = true,
                hasNonPlaceholderUri = true,
                hasPreparedEntry = true,
                isPreparedExpired = false,
                pausedDurationMs = 180_000L,
                networkChangedSincePause = true,
            ),
        )
    }

    @Test
    fun resume_reanchorsAudioTrackWhenOutputRouteChangedAcrossIntermediateHop() {
        assertTrue(
            MusicPlayer.shouldReanchorAudioTrackOnResume(
                routeChangedWhilePaused = true,
                fromExternalController = false,
                onBluetoothOutput = true,
                pausedDurationMs = 500L,
            ),
        )
    }

    // ── 4. Last.fm 403 Circuit Breaker & Non-Track Playlist Artist Guard ──

    @Test
    fun lastFmRateGuard_blocksAuthRejectedRequestsUntilCooldownExpires() {
        val guard = LastFmRateGuard()
        assertFalse(guard.isAuthBlocked(nowMs = 10_000L))
        guard.onAuthRejected(cooldownMs = 30 * 60_000L, nowMs = 10_000L)
        assertTrue(guard.isAuthBlocked(nowMs = 10_001L))
        assertTrue(guard.isAuthBlocked(nowMs = 10_000L + 29 * 60_000L))
        assertFalse(guard.isAuthBlocked(nowMs = 10_000L + 30 * 60_000L + 1L))
    }

    @Test
    fun artworkNormalizer_rejectsPlaylistCountSubtitlesAsTrackArtists() {
        assertTrue(ArtworkNormalizer.isNonTrackArtist("100 songs"))
        assertTrue(ArtworkNormalizer.isNonTrackArtist("30 songs"))
        assertTrue(ArtworkNormalizer.isNonTrackArtist("1 song"))
        assertTrue(ArtworkNormalizer.isNonTrackArtist("50 tracks"))
        assertTrue(ArtworkNormalizer.isNonTrackArtist("Spotify • 111 songs"))
        assertTrue(ArtworkNormalizer.isNonTrackArtist("Playlist"))
        assertTrue(ArtworkNormalizer.isNonTrackArtist("Spotify"))
        assertFalse(ArtworkNormalizer.isNonTrackArtist("Joji"))
        assertFalse(ArtworkNormalizer.isNonTrackArtist("XXXTENTACION"))
        assertFalse(ArtworkNormalizer.isNonTrackArtist("50 Cent"))
    }

    @Test
    fun autoBugDetector_doesNotFlagBenignEmptyErrorFieldInNextPreparedTelemetry() {
        AutoBugDetector.resetForTest()
        AutoBugDetector.observe(
            FlightEvent(
                seq = 1L,
                tsMs = 100_000L,
                monoMs = 100_000L,
                category = FlightRecorder.CAT_PLAYBACK,
                action = "Stream",
                target = "player",
                detail = "stage=next-prepared videoId=ZY2A3d4SElo client=VISIONOS@0.1 itag=250 mime=audio/webm expiry=fresh retry=0 http=0 error=",
                result = "OK",
                screen = "settings",
            ),
        )
        assertTrue(AutoBugDetector.bugs.value.none { it.code == "PLAYBACK_FAULT" })
    }

    // ── 5. Upgraded Smart Auto Fix: Anti-Mega-Clustering, Cross-Service Sync >50, & Generic Rename ──

    @Test
    fun diagnosticAndAutoFix_preventsMegaClustering_andSyncsLargeDriftAndLocalToYt() {
        val tempDir = Files.createTempDirectory("onyx-v1410-test").toFile()
        val mockCtx = mockk<android.content.Context>(relaxed = true)
        every { mockCtx.filesDir } returns tempDir
        every { mockCtx.cacheDir } returns tempDir
        val manager = PlaylistDiagnosticAndFixManager(
            context = mockCtx,
            playlistRepository = mockk(relaxed = true),
            localOfflineRepository = mockk(relaxed = true),
            spotifyPreferences = mockk(relaxed = true),
            spotifyPlaylistImporter = mockk(relaxed = true),
            spotifyPlaylistWriter = mockk(relaxed = true),
            spotifyLikedSongsSync = mockk(relaxed = true),
            ytAuth = mockk(relaxed = true),
            ytPreferences = mockk(relaxed = true),
            ytLibraryManager = mockk(relaxed = true),
            innerTube = mockk(relaxed = true),
            linkStore = mockk(relaxed = true),
            fileExportHelper = mockk(relaxed = true),
        )

        fun makeTracks(prefix: String, count: Int): List<DiagnosticTrackEntry> =
            (1..count).map { i ->
                DiagnosticTrackEntry(
                    trackNumber = i,
                    title = "$prefix Track $i",
                    artist = "Artist $i",
                    spotifyId = "sp_${prefix}_$i",
                    videoId = "yt_${prefix}_$i",
                )
            }

        // Two distinct Spotify playlists that overlap heavily (like Awesome vs Yep...) must NOT merge together.
        val spAwesome = DiagnosticPlaylistEntry(
            service = "spotify",
            id = "sp_awesome",
            title = "Awesome",
            reportedTrackCount = 59,
            fetchedTrackCount = 59,
            tracks = makeTracks("shared", 52) + makeTracks("awesome_only", 7),
        )
        val spYep = DiagnosticPlaylistEntry(
            service = "spotify",
            id = "sp_yep",
            title = "Yep...",
            reportedTrackCount = 65,
            fetchedTrackCount = 65,
            tracks = makeTracks("shared", 52) + makeTracks("yep_only", 13),
        )

        // Real cross-service drift > 50 tracks (e.g. Onyx has 160 tracks, YT Music mirror has 100 tracks,
        // and YT Music has a generic "Playlist" title that should be renamed).
        val onyxHits = DiagnosticPlaylistEntry(
            service = "onyx_local",
            id = "1001",
            title = "Road Trip Hits",
            reportedTrackCount = 160,
            fetchedTrackCount = 160,
            linkedLocalId = 1001L,
            linkedYtId = "PL_ROADTRIP",
            tracks = makeTracks("road", 160),
        )
        val ytHits = DiagnosticPlaylistEntry(
            service = "youtube_music",
            id = "PL_ROADTRIP",
            title = "Playlist",
            reportedTrackCount = 100,
            fetchedTrackCount = 100,
            linkedLocalId = 1001L,
            linkedYtId = "PL_ROADTRIP",
            tracks = makeTracks("road", 100),
        )

        val entries = listOf(spAwesome, spYep, onyxHits, ytHits)
        val (dupGroups, _) = manager.analyzeDuplicatesAndAnomalies(entries)

        // Distinct Spotify playlists ("Awesome" vs "Yep...") must NOT be merged into a duplicate group.
        assertEquals(1, dupGroups.size)
        assertEquals("Road Trip Hits", dupGroups.single().canonicalTitle)

        val report = com.lastwave.app.data.playlist.PlaylistDiagnosticReport(
            onyxLocalPlaylists = listOf(onyxHits),
            spotifyPlaylists = listOf(spAwesome, spYep),
            ytMusicPlaylists = listOf(ytHits),
            duplicateGroups = dupGroups,
        )
        val plan = manager.buildQuickFixPlan(report)

        // Should plan a generic YT Music rename AND a 60-track additive sync to YT Music (> old 50 cap!).
        assertTrue(plan.actions.any { it.kind == QuickFixActionKind.RENAME_GENERIC_REMOTE_MIRROR && it.canonicalTitle == "Road Trip Hits" })
        val ytSyncAction = plan.actions.firstOrNull { it.kind == QuickFixActionKind.SYNC_MISSING_TRACKS_TO_YT }
        assertTrue("Expected >50 track sync action to YT Music", ytSyncAction != null && ytSyncAction.missingTracks.size == 60)
    }
}
