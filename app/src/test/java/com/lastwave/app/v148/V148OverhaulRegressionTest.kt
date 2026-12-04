package com.lastwave.app.v148

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
import androidx.media3.common.C
import androidx.media3.common.Format
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.playlist.PlaylistRecencyStore
import com.lastwave.app.data.playlist.PlaylistSyncLinkStore
import com.lastwave.app.data.playlist.likedMarkers
import com.lastwave.app.data.recognition.ScreenAudioRecognitionService
import com.lastwave.app.data.update.AppUpdateManager
import com.lastwave.app.playback.haptics.HapticPulseListener
import com.lastwave.app.playback.haptics.MusicHapticsAnalyzer
import com.lastwave.app.ui.player.liftColorForOledGlow
import io.mockk.every
import io.mockk.mockk
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.8 regression tests covering cross-service playlist deduplication, instant/cross-service
 * likes markers, Search playback clearing Library active playlist highlight, AOD audio
 * reactivity (NaN immunity, vocal/mid-band energy, long Bluetooth lead-time clamping, dark-art
 * OLED luminance lift), screen-share 30s auto-stop, and non-intrusive background updates.
 */
class V148OverhaulRegressionTest {

    // -------------------------------------------------------------------------
    // 1. Cross-service playlist deduplication & backtracking (111 vs 110, 10-track "Playlist" stub)
    // -------------------------------------------------------------------------

    @Test
    fun `playlist title normalizer collapses duplicate suffixes and flags generic stubs`() {
        assertEquals("workout mix", PlaylistSyncLinkStore.normalizePlaylistTitle("Workout Mix"))
        assertEquals("workout mix", PlaylistSyncLinkStore.normalizePlaylistTitle("Workout Mix 2"))
        assertEquals("workout mix", PlaylistSyncLinkStore.normalizePlaylistTitle("Workout Mix (2)"))
        assertEquals("workout mix", PlaylistSyncLinkStore.normalizePlaylistTitle("Workout Mix - Copy"))
        assertEquals("workout mix", PlaylistSyncLinkStore.normalizePlaylistTitle("Workout Mix [Spotify]"))
        assertEquals("", PlaylistSyncLinkStore.normalizePlaylistTitle("Playlist"))
        assertEquals("", PlaylistSyncLinkStore.normalizePlaylistTitle("Spotify Playlist"))
        assertTrue(PlaylistSyncLinkStore.isGenericPlaceholderTitle("Playlist"))
        assertFalse(PlaylistSyncLinkStore.isGenericPlaceholderTitle("Late Night Drive"))
    }

    @Test
    fun `111-track Spotify playlist and 110-track YT Music mirror merge as the same logical playlist`() {
        val spotifyKeys = (1..111).map { i ->
            PlaylistSyncLinkStore.trackIdentityKeys("Track $i", "Artist $i")
        }
        val ytMirrorKeys = (1..110).map { i ->
            PlaylistSyncLinkStore.trackIdentityKeys("Track $i (Official Audio)", "Artist $i")
        }
        val overlap = PlaylistSyncLinkStore.computeTrackOverlap(spotifyKeys, ytMirrorKeys)
        assertEquals(110, overlap.sharedCount)
        assertTrue("Expected containment >= 0.99, got ${overlap.containment}", overlap.containment >= 0.99)
        assertTrue(
            "111 vs 110 mirror must deduplicate even if renamed",
            PlaylistSyncLinkStore.areSameLogicalPlaylist("Chill Vibes", "My Car Mix", overlap),
        )
    }

    @Test
    fun `truncated 10-track generic Playlist stub matches full 50-track Spotify playlist while unrelated stubs stay distinct`() {
        val fullSpotify = (1..50).map { i ->
            PlaylistSyncLinkStore.trackIdentityKeys("Song $i", "Band $i")
        }
        val truncatedStub = (1..10).map { i ->
            PlaylistSyncLinkStore.trackIdentityKeys("Song $i", "Band $i")
        }
        val unrelatedStub = (200..209).map { i ->
            PlaylistSyncLinkStore.trackIdentityKeys("Other $i", "Other Artist $i")
        }

        val stubOverlap = PlaylistSyncLinkStore.computeTrackOverlap(fullSpotify, truncatedStub)
        assertTrue(
            "10-track 'Playlist' stub contained in 50-track Spotify playlist should match",
            PlaylistSyncLinkStore.areSameLogicalPlaylist("Road Trip", "Playlist", stubOverlap),
        )

        val unrelatedOverlap = PlaylistSyncLinkStore.computeTrackOverlap(truncatedStub, unrelatedStub)
        assertFalse(
            "Two unrelated generic 'Playlist' entries must NOT falsely merge",
            PlaylistSyncLinkStore.areSameLogicalPlaylist("Playlist", "Playlist", unrelatedOverlap),
        )
    }

    // -------------------------------------------------------------------------
    // 2. Cross-service liked song markers (ISRC & punctuation-insensitive artists)
    // -------------------------------------------------------------------------

    @Test
    fun `likedMarkers matches punctuation-variant artists across Spotify, YT Music, and Onyx`() {
        val fromSpotify = GeneratedTrack(name = "So What", artist = "P!nk", url = "")
        val fromYouTube = GeneratedTrack(name = "So What (Official Video)", artist = "Pink", url = "https://music.youtube.com/watch?v=abc12345678")
        val markersA = fromSpotify.likedMarkers()
        val markersB = fromYouTube.likedMarkers()
        assertTrue(
            "Expected overlapping markers between P!nk and Pink: $markersA vs $markersB",
            markersA.any { it in markersB },
        )
    }

    // -------------------------------------------------------------------------
    // 3. Playing from Search clears false Library "Now Playing" playlist highlight
    // -------------------------------------------------------------------------

    @Test
    fun `starting a track from Search immediately clears active Library playlist highlight`() {
        val backing = HashMap<String, String?>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            backing[firstArg()] = secondArg()
            editor
        }
        every { editor.remove(any()) } answers {
            backing.remove(firstArg())
            editor
        }
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } answers { backing[firstArg()] ?: secondArg() }
        every { prefs.edit() } returns editor
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.getSharedPreferences(any(), any()) } returns prefs

        val store = PlaylistRecencyStore(ctx)
        store.markPlayed(key = "local:77", title = "Gym Hits")
        assertEquals("local:77", store.activePlaylistKey.value)

        // Playing from the same playlist preserves highlight
        store.onPlaybackContextChanged("Gym Hits")
        assertEquals("local:77", store.activePlaylistKey.value)

        // Playing a track from Search must immediately clear it!
        store.onPlaybackContextChanged("Search")
        assertNull(store.activePlaylistKey.value)

        // Playing another playlist then switching to an Album also clears it
        store.markPlayed(key = "spotify:sp123", title = "Favorites")
        assertEquals("spotify:sp123", store.activePlaylistKey.value)
        store.onPlaybackContextChanged("Some Other Album")
        assertNull(store.activePlaylistKey.value)
    }

    // -------------------------------------------------------------------------
    // 4. AOD audio reactivity: NaN immunity, mid/vocal band energy, lead-time clamping, OLED lift
    // -------------------------------------------------------------------------

    @Test
    fun `MusicHapticsAnalyzer stays reactive on pure 1kHz vocal-piano tone and survives NaN frames and long BT lead times`() {
        val bassLevels = mutableListOf<Float>()
        val leadTimes = mutableListOf<Long>()
        val bandPeaks = mutableListOf<Float>()
        val listener = object : HapticPulseListener {
            override fun onHapticPulse(
                bassEnergy: Float,
                vocalEnergy: Float,
                isKick: Boolean,
                isSharpTransient: Boolean,
                leadTimeMs: Long,
            ) = Unit

            override fun onBassLevel(level: Float, leadTimeMs: Long) {
                bassLevels += level
                leadTimes += leadTimeMs
            }

            override fun onSpectrumBands(bands: FloatArray, leadTimeMs: Long) {
                bandPeaks += bands.maxOrNull() ?: 0f
            }
        }
        val analyzer = MusicHapticsAnalyzer(listener).apply { isAnalysisActive = true }
        val fmt = Format.Builder()
            .setSampleRate(48_000)
            .setChannelCount(2)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT)
            .build()

        // First feed poisoned NaN/Inf samples to verify biquad state never permanently locks up.
        val poison = ByteBuffer.allocate(480 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(480 * 2) { i ->
            poison.putFloat(if (i % 2 == 0) Float.NaN else Float.POSITIVE_INFINITY)
        }
        poison.flip()
        analyzer.analyze(poison, fmt, presentationTimeUs = 0L, positionUs = { 0L }, playbackSpeed = { 1f })

        // Now feed 120ms of pure 1000 Hz mid/vocal sine wave with a 7.5s Bluetooth buffer lead time!
        val frames = 5_760 // 120ms @ 48 kHz
        val tone = ByteBuffer.allocate(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (n in 0 until frames) {
            val s = (0.35 * sin(2.0 * PI * 1000.0 * n / 48_000.0)).toFloat()
            tone.putFloat(s)
            tone.putFloat(s)
        }
        tone.flip()
        analyzer.analyze(
            buffer = tone,
            format = fmt,
            presentationTimeUs = 7_500_000L, // 7.5s ahead of audible position (previously dropped >5s!)
            positionUs = { 0L },
            playbackSpeed = { 1f },
        )

        assertTrue("Expected finite visual pulse frames even on 1kHz tone after NaN poison", bassLevels.isNotEmpty())
        assertTrue("All bass levels must be finite", bassLevels.all { it.isFinite() })
        assertTrue("Mid/vocal 1kHz tone must drive AOD visual pulse > 0.15", (bassLevels.maxOrNull() ?: 0f) > 0.15f)
        assertTrue("Spectrum bands must react to 1kHz tone", (bandPeaks.maxOrNull() ?: 0f) > 0.15f)
        assertTrue("Long Bluetooth lead times must clamp cleanly instead of dropping frames", leadTimes.all { it in 0L..10_000L })
    }

    @Test
    fun `liftColorForOledGlow ensures dark and monochrome album art stays luminous on OLED black`() {
        val fallback = Color(0xFF8B5CF6)
        val pureBlackLifted = liftColorForOledGlow(Color.Black, fallback)
        assertTrue("Pure black cover must lift to visible glow", maxOf(pureBlackLifted.red, pureBlackLifted.green, pureBlackLifted.blue) >= 0.50f)

        val darkNavyLifted = liftColorForOledGlow(Color(0xFF07112B), fallback)
        assertTrue("Dark navy cover must lift to visible luminance", maxOf(darkNavyLifted.red, darkNavyLifted.green, darkNavyLifted.blue) >= 0.50f)
        assertTrue("Dark navy cover must retain blue-dominant hue", darkNavyLifted.blue > darkNavyLifted.red)

        val darkMonoLifted = liftColorForOledGlow(Color(0xFF202020), fallback)
        assertTrue("Dark monochrome cover must lift to visible silver/accent glow", maxOf(darkMonoLifted.red, darkMonoLifted.green, darkMonoLifted.blue) >= 0.50f)
    }

    // -------------------------------------------------------------------------
    // 5. Screen-share 30s auto-stop & separate view-result intent action
    // -------------------------------------------------------------------------

    @Test
    fun `screen-share detection enforces 30s auto-stop and opens popup instead of blind playback`() {
        assertEquals(30_000L, ScreenAudioRecognitionService.AUTO_STOP_MS)
        assertNotEquals(
            ScreenAudioRecognitionService.ACTION_OPEN_RECOGNITION_RESULT,
            ScreenAudioRecognitionService.ACTION_PLAY_RECOGNIZED_SONG,
        )
    }

    // -------------------------------------------------------------------------
    // 6. Background updater NEVER auto-commits PackageInstaller sessions
    // -------------------------------------------------------------------------

    @Test
    fun `background updater downloads silently and never commits without explicit in-app tap`() {
        assertFalse(AppUpdateManager.canCommitUpdateInBackground(isSelfOwned = true))
        assertFalse(AppUpdateManager.canCommitUpdateInBackground(isSelfOwned = false))
        assertFalse(AppUpdateManager.shouldAutoCommitNow(silentBackground = true, isPlaying = false, isBuffering = false))
        assertTrue(AppUpdateManager.shouldAutoCommitNow(silentBackground = false, isPlaying = true, isBuffering = true))
    }
}
