package com.lastwave.app.data.scrobble

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.Calendar

class ScrobbleDeduplicatorTest {

    private val ownPkg = "com.leothefleo49.onyxmusic"

    private fun event(
        id: Long,
        artist: String = "Daft Punk",
        title: String = "Instant Crush",
        tsMs: Long,
        startedAtMs: Long = tsMs,
        durationMs: Long = 210_000L,
        listenedMs: Long = 210_000L,
        sourcePackage: String,
        sourceAppName: String,
        artworkUrl: String? = null,
        isLoved: Boolean = false,
        album: String = "",
        lastFmStatus: String = ScrobbleSyncStatus.SYNCED,
    ) = ScrobbleEventEntity(
        id = id,
        trackKey = normalizeScrobbleTrackKey(artist, title),
        title = title,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl,
        durationMs = durationMs,
        listenedMs = listenedMs,
        startedAtMs = startedAtMs,
        scrobbledAtMs = tsMs,
        sourcePackage = sourcePackage,
        sourceAppName = sourceAppName,
        isLoved = isLoved,
        lastFmSyncStatus = lastFmStatus,
    )

    @Test
    fun preOnyxBackToBackReplays_areNeverDeletedInAnyScope() {
        val base = 1_650_000_000_000L // 2022 pre-Onyx
        val play1 = event(1L, tsMs = base, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm")
        // Played the same 3.5-minute song again right after (3m35s later)
        val play2 = event(2L, tsMs = base + 215_000L, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm")
        // And even a quick 1-minute manual restart replay
        val play3 = event(3L, tsMs = base + 275_000L, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm")

        for (scope in DedupScope.entries) {
            val plan = ScrobbleDeduplicator.planDeduplication(
                allEvents = listOf(play1, play2, play3),
                ownPackage = ownPkg,
                scope = scope,
            )
            assertThat(plan.idsToDelete).isEmpty()
        }
    }

    @Test
    fun consecutiveReplaysLoggedByBothOnyxAndLastFm_reduce1To1ToExactPlayCount() {
        val t1 = 1_760_000_000_000L
        val t2 = t1 + 195_000L // 3m15s later (back-to-back replay!)

        val onyx1 = event(1L, tsMs = t1, sourcePackage = ownPkg, sourceAppName = "Onyx Music")
        val lastFm1 = event(2L, tsMs = t1 + 4_000L, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm", artworkUrl = "https://art/1.jpg", isLoved = true)
        val onyx2 = event(3L, tsMs = t2, sourcePackage = ownPkg, sourceAppName = "Onyx Music")
        val lastFm2 = event(4L, tsMs = t2 + 6_000L, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm", album = "Random Access Memories")

        val plan = ScrobbleDeduplicator.planDeduplication(
            allEvents = listOf(onyx1, lastFm1, onyx2, lastFm2),
            ownPackage = ownPkg,
            scope = DedupScope.CROSS_SOURCE_ONLY,
        )

        // 4 raw rows -> EXACTLY 2 plays survive (NOT 1!)
        assertThat(plan.idsToDelete).containsExactly(2L, 4L)
        val winnersById = plan.updatedWinners.associateBy { it.id }
        assertThat(winnersById[1L]?.artworkUrl).isEqualTo("https://art/1.jpg")
        assertThat(winnersById[1L]?.isLoved).isTrue()
        assertThat(winnersById[3L]?.album).isEqualTo("Random Access Memories")
    }

    @Test
    fun threeSourceOverlapForSinglePlay_collapsesToOneWhilePreservingSecondPlay() {
        val t1 = 1_760_100_000_000L
        val t2 = t1 + 220_000L

        val onyx1 = event(10L, tsMs = t1, sourcePackage = ownPkg, sourceAppName = "Onyx Music")
        val lastFm1 = event(11L, tsMs = t1 + 10_000L, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm")
        val spotify1 = event(12L, tsMs = t1 + 2_000L, listenedMs = 214_123L, sourcePackage = "com.spotify.music.export", sourceAppName = "Spotify")
        val onyx2 = event(13L, tsMs = t2, sourcePackage = ownPkg, sourceAppName = "Onyx Music")

        val plan = ScrobbleDeduplicator.planDeduplication(
            allEvents = listOf(onyx1, lastFm1, spotify1, onyx2),
            ownPackage = ownPkg,
            scope = DedupScope.CROSS_SOURCE_ONLY,
        )

        // Play #1's 3 copies collapse to 1 (keeping exact ms_played = 214_123L), Play #2 (id 13) stays untouched!
        assertThat(plan.idsToDelete).hasSize(2)
        assertThat(plan.idsToDelete).doesNotContain(13L)
        val survivingPlay1Id = (setOf(10L, 11L, 12L) - plan.idsToDelete.toSet()).single()
        assertThat(plan.updatedWinners.first { it.id == survivingPlay1Id }.listenedMs).isEqualTo(214_123L)
    }

    @Test
    fun onyxEraOnlyScope_protectsAllPreOnyxHistoryCompletely() {
        val preOnyxTs = 1_650_000_000_000L
        val onyxStartTs = 1_760_000_000_000L

        // Pre-Onyx cross-source overlap (2022)
        val oldLastFm = event(1L, tsMs = preOnyxTs, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm")
        val oldSpotify = event(2L, tsMs = preOnyxTs + 5_000L, sourcePackage = "com.spotify.music.export", sourceAppName = "Spotify")

        // Onyx-era duplicate (2025)
        val onyxPlay = event(3L, tsMs = onyxStartTs, sourcePackage = ownPkg, sourceAppName = "Onyx Music")
        val lastFmDupe = event(4L, tsMs = onyxStartTs + 8_000L, sourcePackage = "fm.last.android.sync", sourceAppName = "Last.fm")

        val plan = ScrobbleDeduplicator.planDeduplication(
            allEvents = listOf(oldLastFm, oldSpotify, onyxPlay, lastFmDupe),
            ownPackage = ownPkg,
            scope = DedupScope.ONYX_ERA_ONLY,
        )

        assertThat(plan.onyxEraStartMs).isEqualTo(onyxStartTs)
        // Only the Onyx-era duplicate (id 4) is removed; pre-Onyx rows (1, 2) are untouched!
        assertThat(plan.idsToDelete).containsExactly(4L)
    }

    @Test
    fun legacySyntheticYouTubeMusicBucketRows_areDetectedAndMergedIntoRealPlay() {
        // Construct exact legacy v1.2.x anchorTimestampForYtBucket timestamp: 19:56:00.000 local time
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, 2026)
            set(Calendar.MONTH, Calendar.OCTOBER)
            set(Calendar.DAY_OF_MONTH, 15)
            set(Calendar.HOUR_OF_DAY, 19)
            set(Calendar.MINUTE, 56)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val syntheticTs = cal.timeInMillis
        // Real play happened earlier that afternoon at 14:22:17
        val realCal = (cal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 14)
            set(Calendar.MINUTE, 22)
            set(Calendar.SECOND, 17)
        }
        val realTs = realCal.timeInMillis

        val realOnyx = event(1L, tsMs = realTs, sourcePackage = ownPkg, sourceAppName = "Onyx Music")
        val legacySyntheticYt = event(
            id = 2L,
            tsMs = syntheticTs,
            startedAtMs = syntheticTs,
            sourcePackage = "com.google.android.apps.youtube.music",
            sourceAppName = "YouTube Music",
            lastFmStatus = ScrobbleSyncStatus.SYNCED,
        )

        assertThat(ScrobbleDeduplicator.isSyntheticYtHistory(legacySyntheticYt)).isTrue()

        val plan = ScrobbleDeduplicator.planDeduplication(
            allEvents = listOf(realOnyx, legacySyntheticYt),
            ownPackage = ownPkg,
            scope = DedupScope.CROSS_SOURCE_ONLY,
        )
        assertThat(plan.idsToDelete).containsExactly(2L)
    }

    @Test
    fun rapidSameOriginGlitch_onlyCleanedInAllSafeOverlaps_neverInCrossSourceOnly() {
        val base = 1_760_000_000_000L
        val glitch1 = event(1L, tsMs = base, sourcePackage = ownPkg, sourceAppName = "Onyx Music")
        val glitch2 = event(2L, tsMs = base + 8_000L, sourcePackage = ownPkg, sourceAppName = "Onyx Music") // 8s glitch!
        val replay = event(3L, tsMs = base + 65_000L, sourcePackage = ownPkg, sourceAppName = "Onyx Music") // real replay

        val crossOnly = ScrobbleDeduplicator.planDeduplication(
            allEvents = listOf(glitch1, glitch2, replay),
            ownPackage = ownPkg,
            scope = DedupScope.CROSS_SOURCE_ONLY,
        )
        assertThat(crossOnly.idsToDelete).isEmpty()

        val withGlitches = ScrobbleDeduplicator.planDeduplication(
            allEvents = listOf(glitch1, glitch2, replay),
            ownPackage = ownPkg,
            scope = DedupScope.ALL_SAFE_OVERLAPS,
        )
        assertThat(withGlitches.idsToDelete).containsExactly(2L)
    }
}
