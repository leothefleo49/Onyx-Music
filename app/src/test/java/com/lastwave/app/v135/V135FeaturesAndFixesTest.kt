package com.lastwave.app.v135

import com.lastwave.app.data.handoff.ExternalHandoffTrack
import com.lastwave.app.data.handoff.assembleExternalHandoffQueue
import com.lastwave.app.data.handoff.mergePriorTrackLists
import com.lastwave.app.data.handoff.splitControllerQueue
import com.lastwave.app.data.lyrics.LyricLine
import com.lastwave.app.data.update.AppUpdateManager
import com.lastwave.app.data.update.ReleaseAsset
import com.lastwave.app.ui.player.AOD_QUICK_DOUBLE_TAP_MAX_MS
import com.lastwave.app.ui.player.computeInwardNormal
import com.lastwave.app.ui.player.isQuickDoubleTap
import com.lastwave.app.ui.player.nonOverlappingBarLength
import com.lastwave.app.ui.player.resolveAodLyricWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class V135FeaturesAndFixesTest {

    // -------------------------------------------------------------------------
    // 1. Cross-App Queue Handoff (Spotify / YouTube Music / MediaController)
    // -------------------------------------------------------------------------

    @Test
    fun `assembleExternalHandoffQueue preserves prior tracks before startIndex and deduplicates boundaries`() {
        val prior = listOf(
            ExternalHandoffTrack(title = "Song A", artist = "Artist 1"),
            ExternalHandoffTrack(title = "Song A", artist = "Artist 1"), // adjacent dup collapsed
            ExternalHandoffTrack(title = "Song B", artist = "Artist 2"),
            ExternalHandoffTrack(title = "Current Song", artist = "Artist 3"), // trailing dup of current dropped
        )
        val current = ExternalHandoffTrack(title = "Current Song", artist = "Artist 3", spotifyId = "sp123")
        val upcoming = listOf(
            ExternalHandoffTrack(title = "Current Song", artist = "Artist 3"), // leading dup of current dropped
            ExternalHandoffTrack(title = "Next 1", artist = "Artist 4"),
            ExternalHandoffTrack(title = "Next 1", artist = "Artist 4"), // adjacent dup collapsed
            ExternalHandoffTrack(title = "Next 2", artist = "Artist 5"),
        )

        val assembled = assembleExternalHandoffQueue(prior, current, upcoming)
        assertEquals(5, assembled.tracks.size)
        assertEquals(2, assembled.startIndex)
        assertEquals(2, assembled.priorCount)
        assertEquals(2, assembled.upcomingCount)
        assertEquals(listOf("Song A", "Song B", "Current Song", "Next 1", "Next 2"), assembled.tracks.map { it.title })
        assertEquals("sp123", assembled.tracks[assembled.startIndex].spotifyId)
    }

    @Test
    fun `splitControllerQueue separates prior and upcoming songs by activeQueueItemId and fallback key`() {
        val queue = listOf(
            ExternalHandoffTrack(title = "Intro", artist = "Band", queueId = 10L),
            ExternalHandoffTrack(title = "Track 2", artist = "Band", queueId = 20L),
            ExternalHandoffTrack(title = "Now Playing", artist = "Band", queueId = 30L),
            ExternalHandoffTrack(title = "Up Next 1", artist = "Band", queueId = 40L),
            ExternalHandoffTrack(title = "Up Next 2", artist = "Band", queueId = 50L),
        )
        val current = ExternalHandoffTrack(title = "Now Playing", artist = "Band")

        val (priorById, nextById) = splitControllerQueue(queue, activeQueueItemId = 30L, currentTrack = current)
        assertEquals(listOf("Intro", "Track 2"), priorById.map { it.title })
        assertEquals(listOf("Up Next 1", "Up Next 2"), nextById.map { it.title })

        val (priorByKey, nextByKey) = splitControllerQueue(queue, activeQueueItemId = -1L, currentTrack = current)
        assertEquals(listOf("Intro", "Track 2"), priorByKey.map { it.title })
        assertEquals(listOf("Up Next 1", "Up Next 2"), nextByKey.map { it.title })
    }

    @Test
    fun `mergePriorTrackLists preserves chronological order and upgrades richer metadata`() {
        val olderCloud = listOf(
            ExternalHandoffTrack(title = "Old 1", artist = "A", videoId = "vid1"),
            ExternalHandoffTrack(title = "Shared", artist = "B", videoId = "vidShared", artworkUrl = "https://art"),
        )
        val newerOnDevice = listOf(
            ExternalHandoffTrack(title = "Shared", artist = "B"), // lacks videoId/art
            ExternalHandoffTrack(title = "Recent", artist = "C"),
        )

        val merged = mergePriorTrackLists(olderCloud, newerOnDevice)
        assertEquals(listOf("Old 1", "Shared", "Recent"), merged.map { it.title })
        assertEquals("vidShared", merged[1].videoId)
        assertEquals("https://art", merged[1].artworkUrl)
    }

    // -------------------------------------------------------------------------
    // 2. Unified AOD Strict Quick Double-Tap & 3-Line Synced Lyrics
    // -------------------------------------------------------------------------

    @Test
    fun `isQuickDoubleTap accepts fast close taps and strictly rejects slow or far taps`() {
        // Fast double-tap (140ms, 12px apart) -> EXIT
        assertTrue(isQuickDoubleTap(firstTapElapsedMs = 1_000L, secondTapElapsedMs = 1_140L, dxPx = 8f, dyPx = 9f, maxDistancePx = 150f))
        // Boundary (250ms exact) -> EXIT
        assertTrue(isQuickDoubleTap(firstTapElapsedMs = 1_000L, secondTapElapsedMs = 1_000L + AOD_QUICK_DOUBLE_TAP_MAX_MS, dxPx = 0f, dyPx = 0f, maxDistancePx = 150f))
        // Slow double-tap (380ms, 900ms, 2400ms) -> REJECTED!
        assertFalse(isQuickDoubleTap(firstTapElapsedMs = 1_000L, secondTapElapsedMs = 1_380L, dxPx = 0f, dyPx = 0f, maxDistancePx = 150f))
        assertFalse(isQuickDoubleTap(firstTapElapsedMs = 1_000L, secondTapElapsedMs = 1_900L, dxPx = 0f, dyPx = 0f, maxDistancePx = 150f))
        assertFalse(isQuickDoubleTap(firstTapElapsedMs = 1_000L, secondTapElapsedMs = 3_400L, dxPx = 0f, dyPx = 0f, maxDistancePx = 150f))
        // Fast but far apart on opposite ends of screen -> REJECTED!
        assertFalse(isQuickDoubleTap(firstTapElapsedMs = 1_000L, secondTapElapsedMs = 1_120L, dxPx = 300f, dyPx = 10f, maxDistancePx = 150f))
        // Accidental micro-bounce (<35ms) -> REJECTED!
        assertFalse(isQuickDoubleTap(firstTapElapsedMs = 1_000L, secondTapElapsedMs = 1_010L, dxPx = 0f, dyPx = 0f, maxDistancePx = 150f))
    }

    @Test
    fun `resolveAodLyricWindow returns previous active and next synced lines cleanly`() {
        val lines = listOf(
            LyricLine(timeMs = 1_000L, text = "Line one"),
            LyricLine(timeMs = 5_000L, text = "Line two"),
            LyricLine(timeMs = 9_000L, text = "Line three"),
        )
        val win = resolveAodLyricWindow(
            showLyrics = true,
            lines = lines,
            isSynced = true,
            plainLyrics = null,
            positionMs = 6_200L,
            lyricsOffsetMs = 0L,
        )
        assertEquals("Line one", win.previous)
        assertEquals("Line two", win.current)
        assertEquals("Line three", win.next)
        assertTrue(win.hasAny)

        val hidden = resolveAodLyricWindow(false, lines, true, null, 6_200L, 0L)
        assertFalse(hidden.hasAny)
        assertNull(hidden.current)
    }

    // -------------------------------------------------------------------------
    // 3. Hardware-Curved Edge Glow & Non-Overlapping Corner Beat Bars
    // -------------------------------------------------------------------------

    @Test
    fun `computeInwardNormal always points inward along sides and curved corners`() {
        val cx = 500f
        val cy = 1000f
        // Top straight edge (tangent right) -> normal down (0, +1)
        val (nxTop, nyTop) = computeInwardNormal(500f, 0f, 1f, 0f, cx, cy)
        assertEquals(0f, nxTop, 1e-4f)
        assertEquals(1f, nyTop, 1e-4f)

        // Top-right 45 deg corner (tangent down-right) -> normal down-left (-0.707, +0.707)
        val s = sin(Math.PI / 4).toFloat()
        val c = cos(Math.PI / 4).toFloat()
        val (nxCorner, nyCorner) = computeInwardNormal(980f, 20f, c, s, cx, cy)
        assertTrue(nxCorner < -0.5f && nyCorner > 0.5f)
        assertEquals(1f, hypot(nxCorner.toDouble(), nyCorner.toDouble()).toFloat(), 1e-4f)

        // Even with inverted tangent winding, center-dot check guarantees inward normal!
        val (nxFlipped, nyFlipped) = computeInwardNormal(500f, 0f, -1f, 0f, cx, cy)
        assertEquals(1f, nyFlipped, 1e-4f)
        assertEquals(0f, nxFlipped, 1e-4f)
    }

    @Test
    fun `nonOverlappingBarLength preserves full height on straight sides and caps tight corners`() {
        // Straight side: consecutive normals identical (dot = 1.0) -> full desired bar length preserved
        val straight = nonOverlappingBarLength(desiredLen = 80f, spacingPx = 20f, normalDotWithNeighbor = 1.0f, minBarLen = 6f)
        assertEquals(80f, straight, 1e-3f)

        // Tight 30-degree turn between neighbor bars (dot = cos(30 deg) ~ 0.866):
        // Distance to convergence center is 20 / (2 * sin(15 deg)) ~ 38.6px -> safely capped < 30px!
        val corner = nonOverlappingBarLength(desiredLen = 80f, spacingPx = 20f, normalDotWithNeighbor = 0.866f, minBarLen = 6f)
        assertTrue("Expected corner bar to cap below convergence radius, got $corner", corner in 10f..35f)
    }

    // -------------------------------------------------------------------------
    // 4. Multi-Platform Release Asset Selection (Phone Never Picks Quest or x86)
    // -------------------------------------------------------------------------

    @Test
    fun `selectBestAsset picks universal APK on phones and ignores Quest VR and ABI splits`() {
        val multiPlatformAssets = listOf(
            ReleaseAsset("Onyx-Quest3-1.3.5.apk", "https://example/quest.apk"),
            ReleaseAsset("Onyx-Music-1.3.5-x86_64.apk", "https://example/x86_64.apk"),
            ReleaseAsset("Onyx-Music-1.3.5-arm64-v8a.apk", "https://example/arm64.apk"),
            ReleaseAsset("Onyx-Music-1.3.5-universal.apk", "https://example/universal.apk"),
            ReleaseAsset("Onyx-Music-1.3.5-android7-legacy.apk", "https://example/android7.apk"),
            ReleaseAsset("Onyx-Music-1.3.5-vivo-origin.apk", "https://example/vivo.apk"),
            ReleaseAsset("SHA256SUMS.txt", "https://example/SHA256SUMS.txt"),
        )
        val pickedPhone = AppUpdateManager.selectBestAsset(
            assets = multiPlatformAssets,
            isUncompressed = false,
            sdkInt = 35,
            isVivoOrigin = false,
        )
        assertEquals("Onyx-Music-1.3.5-universal.apk", pickedPhone?.name)

        // Even if only Quest + arm64 existed, phone still skips Quest!
        val noUniversal = listOf(
            ReleaseAsset("Onyx-Quest3-1.3.5.apk", "https://example/quest.apk"),
            ReleaseAsset("Onyx-Music-1.3.5-arm64-v8a.apk", "https://example/arm64.apk"),
        )
        val pickedFallback = AppUpdateManager.selectBestAsset(
            assets = noUniversal,
            isUncompressed = false,
            sdkInt = 35,
            isVivoOrigin = false,
        )
        assertEquals("Onyx-Music-1.3.5-arm64-v8a.apk", pickedFallback?.name)
    }
}
