package com.lastwave.app.v145

import com.lastwave.app.data.addon.HybridMediaServer
import com.lastwave.app.data.local.MiscSettings
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.lossless.LosslessMusicApi
import com.lastwave.app.data.lossless.NativeSecrets
import com.lastwave.app.data.lossless.TidalCandidateItem
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.plugin.ModuleManager
import com.lastwave.app.data.update.AppUpdateManager
import com.lastwave.app.data.video.AudioFingerprint
import com.lastwave.app.playback.resolve.BeatMatchVerifier
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * v1.4.5: wrong-song / remix / same-artist-different-song regressions, audio verification
 * sizing, and the deferred-update-prompt + AOD clean-UI rules.
 */
class V145WrongSongAndUpdateTest {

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
        hiRes: Boolean = false,
        id: Long = 1L,
    ) = TidalCandidateItem(
        id = id,
        title = title,
        duration = durationSec,
        performerName = artist,
        albumArtistName = artist,
        albumTitle = album,
        performers = artist,
        audioQuality = if (hiRes) "HI_RES_LOSSLESS" else "LOSSLESS",
        bitDepth = if (hiRes) 24 else 16,
    )

    // -------------------------------------------------------------------------
    // 1. Same artist, different song must never match
    // -------------------------------------------------------------------------

    @Test
    fun `titles sharing stop words with the same artist are different songs`() {
        assertFalse(TextMatch.isSafeTitleMatch("In My Mind", "In My Head", "Ava Max"))
        assertFalse(TextMatch.isSafeTitleMatch("Back To Me", "Back To You", "Louis Tomlinson"))
        assertFalse(TextMatch.isSafeTitleMatch("Don't Let Me Go", "Don't Let Me Down", "The Chainsmokers"))
        assertFalse(TextMatch.isSafeTitleMatch("Take Me Back", "Take Me Home", "Cheat Codes"))
    }

    @Test
    fun `genuine title variants still match`() {
        assertTrue(TextMatch.isSafeTitleMatch("Anti-Hero", "Anti-Hero", "Taylor Swift"))
        assertTrue(TextMatch.isSafeTitleMatch("Antihero", "Anti-Hero", "Taylor Swift"))
        assertTrue(TextMatch.isSafeTitleMatch("Anti-Hero (Official Audio)", "Anti-Hero", "Taylor Swift"))
        assertTrue(TextMatch.isSafeTitleMatch("Blinding Lights - Single", "Blinding Lights", "The Weeknd"))
        assertTrue(TextMatch.isSafeTitleMatch("Taylor Swift - Anti-Hero", "Anti-Hero", "Taylor Swift"))
    }

    @Test
    fun `orchestra a cappella club and radio edit takes`() {
        assertFalse(TextMatch.isSameTake("Song (Orchestra)", "Song", "X"))
        assertFalse(TextMatch.isSameTake("Song (A Cappella)", "Song", "X"))
        assertFalse(TextMatch.isSameTake("Song (Amapiano Remix)", "Song", "X"))
        assertFalse(TextMatch.isSameTake("Song (Speed Up)", "Song", "X"))
        assertFalse(TextMatch.isSameTake("Song (Slowed Down)", "Song", "X"))
        assertTrue(TextMatch.isSameTake("Song (Radio Edit)", "Song", "X"))
        assertTrue(TextMatch.isSameTake("Song (Orchestra)", "Song (Orchestra)", "X"))
    }

    // -------------------------------------------------------------------------
    // 2. Lossless catalog parsing / ranking
    // -------------------------------------------------------------------------

    @Test
    fun `hyphenated titles are not split into a discarded prefix`() {
        assertEquals("antihero", LosslessMusicApi.parseTitle("Anti-Hero", "Taylor Swift").core)
        assertEquals("allstar", LosslessMusicApi.parseTitle("All-Star", "Smash Mouth").core)
        assertEquals("nonstop", LosslessMusicApi.parseTitle("Non-Stop", "Drake").core)
        assertEquals("selfcontrol", LosslessMusicApi.parseTitle("Self-Control", "Frank Ocean").core)
        assertEquals("18002738255", LosslessMusicApi.parseTitle("1-800-273-8255", "Logic").core)
        // A spaced dash with an unknown left half is still a prefix on messy video titles.
        assertEquals("arjanvailly", LosslessMusicApi.parseTitle("Animal - Arjan Vailly", "Bhupinder Babbal").core)
    }

    @Test
    fun `unrecognised bracketed credits are tracked as possible remixes`() {
        val parts = LosslessMusicApi.parseTitle("Latch (Jamie Jones)", "Disclosure", stripUnrecognizedPrefix = false)
        assertTrue("jamie" in parts.unrecognizedBrackets)
        assertTrue("orchestra" in LosslessMusicApi.parseTitle("Song (Orchestra)", "X").versions)
        assertTrue("acapella" in LosslessMusicApi.parseTitle("Song (A Cappella)", "X").versions)
        // Featuring credits and release packaging are not remixes.
        assertTrue(LosslessMusicApi.parseTitle("Song (feat. Someone)", "X", stripUnrecognizedPrefix = false)
            .unrecognizedBrackets.isEmpty())
        assertTrue(LosslessMusicApi.parseTitle("Song (Remastered 2011)", "X", stripUnrecognizedPrefix = false)
            .unrecognizedBrackets.isEmpty())
    }

    @Test
    fun `catalog candidates reject DJ remixes orchestral cuts and shifted runtimes`() {
        val api = api()
        fun score(title: String, durationSec: Int) = api.verifiedMatchScore(
            item = candidate(title, "Disclosure", durationSec),
            title = "Latch",
            artist = "Disclosure",
            expectedDurationSeconds = 255,
            expectedAlbum = null,
        )
        assertNotNull(score("Latch", 255))
        assertNull(score("Latch (Jamie Jones)", 350))
        assertNull(score("Latch (Orchestra)", 255))
        assertNull(score("Latch (A Cappella)", 255))
        assertNull("Alternate cut 40s long must not pass the old 45s ceiling", score("Latch", 295))
    }

    @Test
    fun `hyphenated song is not matched to a different song by the same artist`() {
        val api = api()
        val wrong = api.verifiedMatchScore(
            item = candidate("Hero", "Taylor Swift", 200),
            title = "Anti-Hero",
            artist = "Taylor Swift",
            expectedDurationSeconds = 200,
            expectedAlbum = null,
        )
        assertNull(wrong)
        val right = api.verifiedMatchScore(
            item = candidate("Anti-Hero", "Taylor Swift", 200),
            title = "Anti-Hero",
            artist = "Taylor Swift",
            expectedDurationSeconds = 200,
            expectedAlbum = null,
        )
        assertNotNull(right)
    }

    @Test
    fun `hi-res master with drifted runtime never outranks the exact studio master`() {
        val api = api()
        val exact = candidate("Song", "Artist", 200, id = 1)
        val driftedHiRes = candidate("Song", "Artist", 212, hiRes = true, id = 2)
        val matchingHiRes = candidate("Song", "Artist", 201, hiRes = true, id = 3)

        val ordered = api.orderCandidates(listOf(exact, driftedHiRes), "hi_res", false, 200)
        assertEquals(1L, ordered.first().id)

        val promoted = api.orderCandidates(listOf(exact, matchingHiRes), "hi_res", false, 200)
        assertEquals("A hi-res master within 3s still wins its tier", 3L, promoted.first().id)
    }

    // -------------------------------------------------------------------------
    // 3. Audio verification
    // -------------------------------------------------------------------------

    @Test
    fun `lossless streams are sized for their real bitrate not 128 kbps`() {
        val flac16 = BeatMatchVerifier.estimateCandidateBitrateBps(null, true, 16, 44.1)
        val flac24 = BeatMatchVerifier.estimateCandidateBitrateBps(null, true, 24, 96.0)
        assertTrue(flac16 >= 900_000)
        assertTrue(flac24 > flac16)
        // 150s of 16-bit FLAC at the old 128 kbps guess covered ~2.4 MB = ~15s of intro.
        assertTrue(flac16 * 150L / 8L > 15_000_000L)
        assertEquals(256_000, BeatMatchVerifier.estimateCandidateBitrateBps(256, false, null, null))
        assertEquals(160_000, BeatMatchVerifier.estimateCandidateBitrateBps(null, false, null, null))
    }

    private class Song(val rms: FloatArray, val low: FloatArray, val mid: FloatArray, val vocal: FloatArray)

    private fun randomSong(seed: Long, hops: Int): Song {
        val rng = Random(seed)
        fun series(scale: Float) = FloatArray(hops) { rng.nextFloat() * scale }
        val rms = FloatArray(hops) { if (rng.nextFloat() < 0.3f) 0.05f + rng.nextFloat() * 0.5f else 0.02f }
        return Song(rms, series(2f), series(2f), series(2f))
    }

    private fun Song.slice(from: Int, count: Int, noiseSeed: Long = 0L, noise: Float = 0f): AudioFingerprint {
        val rng = Random(noiseSeed)
        fun cut(a: FloatArray) = FloatArray(count) { a[from + it] + (rng.nextFloat() - 0.5f) * noise }
        return AudioFingerprint(
            rms = FloatArray(count) { (rms[from + it] + (rng.nextFloat()) * noise * 0.02f).coerceAtLeast(0f) },
            lowBand = cut(low), lowMidBand = cut(mid), vocalBand = cut(vocal),
            reachedEndOfStream = false,
        )
    }

    @Test
    fun `multi-band verifier confirms the same recording and rejects another song`() {
        val song = randomSong(11L, 3_000)
        val reference = song.slice(from = 1_700, count = 560, noiseSeed = 5L, noise = 0.05f)
        val sameMaster = song.slice(from = 0, count = 3_000)
        val confirmed = BeatMatchVerifier.computeMultiBandMatchConfidence(reference, sameMaster)
        assertTrue("same master should confirm (corr=${confirmed.correlation} spec=${confirmed.spectralCorrelation})", confirmed.isConfirmedSameRecording)
        assertFalse(confirmed.isRejectedDifferentBeat)
        assertEquals(85_000L, confirmed.bestOffsetMs)

        val other = randomSong(999L, 3_000).slice(from = 0, count = 3_000)
        val rejected = BeatMatchVerifier.computeMultiBandMatchConfidence(reference, other)
        assertFalse(rejected.isConfirmedSameRecording)
        assertTrue("unrelated song should be rejected (corr=${rejected.correlation})", rejected.isRejectedDifferentBeat)
    }

    @Test
    fun `same drum pattern with different harmony is not confirmed`() {
        val song = randomSong(21L, 3_000)
        val remix = randomSong(22L, 3_000)
        // A remix at the same tempo keeps the drum transients but not the tonal contours.
        val sameDrums = Song(song.rms, remix.low, remix.mid, remix.vocal)
        val reference = song.slice(from = 1_200, count = 560)
        val result = BeatMatchVerifier.computeMultiBandMatchConfidence(reference, sameDrums.slice(0, 3_000))
        assertFalse("onset-only agreement must not confirm", result.isConfirmedSameRecording)
    }

    @Test
    fun `short downloaded prefix never rejects a stream`() {
        val song = randomSong(31L, 3_000)
        // Preview is the chorus at 85s, but only the first 25s of the candidate were decoded.
        val reference = song.slice(from = 1_700, count = 560)
        val prefix = song.slice(from = 0, count = 500)
        val result = BeatMatchVerifier.computeMultiBandMatchConfidence(reference, prefix)
        assertFalse(result.isConfirmedSameRecording)
        assertFalse("not enough audio decoded to call it a different song", result.isRejectedDifferentBeat)
    }

    // -------------------------------------------------------------------------
    // 4. Non-intrusive updates: download in background, finalize only inside Onyx
    // -------------------------------------------------------------------------

    @Test
    fun `background pass never commits PackageInstaller sessions`() {
        assertFalse(AppUpdateManager.canCommitUpdateInBackground(isSelfOwned = true))
        assertFalse(AppUpdateManager.canCommitUpdateInBackground(isSelfOwned = false))
    }

    @Test
    fun `staged update shows in-app dialog once per version when Onyx is opened`() {
        fun prompt(already: String? = null, selfOwned: Boolean = false, installing: Boolean = false, newer: Boolean = true) =
            AppUpdateManager.shouldPromptStagedUpdateOnOpen(
                isAutoInstallEnabled = true,
                isSelfOwned = selfOwned,
                hasInstallPermission = true,
                isNewer = newer,
                alreadyPromptedVersion = already,
                targetVersion = "1.4.8",
                isInstalling = installing,
            )
        assertTrue(prompt())
        assertFalse("already shown for this version", prompt(already = "1.4.8"))
        assertTrue("a newer version shows again", prompt(already = "1.4.7"))
        assertTrue("even self-owned builds wait for explicit in-app tap so biometric popups never interrupt", prompt(selfOwned = true))
        assertFalse(prompt(installing = true))
        assertFalse(prompt(newer = false))
    }

    // -------------------------------------------------------------------------
    // 5. AOD clean UI
    // -------------------------------------------------------------------------

    @Test
    fun `AOD quick toggles default on and stay a separate setting`() {
        val defaults = MiscSettings()
        assertTrue(defaults.aodShowQuickToggles)
        val clean = defaults.copy(aodShowQuickToggles = false)
        assertFalse(clean.aodShowQuickToggles)
        // The saved defaults the clean AOD stays locked to are untouched.
        assertEquals(defaults.aodShowLyrics, clean.aodShowLyrics)
        assertEquals(defaults.aodVisualizerMode, clean.aodVisualizerMode)
    }
}
