package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.download.isPlausibleDownloadCandidate
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.diagnostics.AutoBugDetector
import com.lastwave.app.diagnostics.FlightEvent
import com.lastwave.app.diagnostics.FlightRecorder
import org.junit.Before
import org.junit.Test

class V1635RegressionTest {

    @Before
    fun setUp() {
        AutoBugDetector.resetForTest()
    }

    private fun netEvent(seq: Long, tsMs: Long, host: String, path: String, detail: String, result: String = "ERR") =
        FlightEvent(
            seq = seq,
            tsMs = tsMs,
            monoMs = tsMs,
            category = FlightRecorder.CAT_NETWORK,
            screen = "main_shell",
            action = "GET $host",
            target = path,
            detail = detail,
            result = result,
        )

    @Test
    fun networkStorm_ignoresOfflineAndHubHealthProbeNoise() {
        val base = 1_700_000_000_000L
        var seq = 1L
        repeat(6) { i ->
            AutoBugDetector.observe(
                netEvent(
                    seq++,
                    base + i * 100L,
                    "www.youtube.com",
                    "/youtubei/v1/player",
                    "UnknownHostException: Device offline; skipping DoH fallback for 'www.youtube.com'",
                ),
            )
        }
        repeat(6) { i ->
            AutoBugDetector.observe(
                netEvent(
                    seq++,
                    base + 2_000L + i * 100L,
                    "172.23.112.1",
                    "/api/health",
                    "SocketTimeoutException: failed to connect to /172.23.112.1 (port 3769)",
                ),
            )
        }
        assertThat(AutoBugDetector.bugs.value.map { it.code }).doesNotContain("HTTP_ERROR_STORM")
    }

    @Test
    fun networkStorm_stillReportsGenuineRepeatedServerErrors() {
        val base = 1_700_000_000_000L
        repeat(5) { i ->
            AutoBugDetector.observe(
                netEvent(
                    seq = i + 1L,
                    tsMs = base + i * 100L,
                    host = "rr3---sn-ojvgq5-c8.googlevideo.com",
                    path = "/videoplayback",
                    detail = "",
                    result = "403",
                ),
            )
        }
        assertThat(AutoBugDetector.bugs.value.map { it.code }).contains("HTTP_ERROR_STORM")
    }

    @Test
    fun downloadGate_acceptsExactCatalogUploadForFeaturedTrack() {
        // The latest phone log skipped "Beautiful (feat. Camila Cabello)" with
        // "No downloadable source found"; verify the strict gate accepts the
        // exact YouTube Music catalog upload (so that failure came from
        // transient resolver contention, not a permanently rejected track).
        val wantedTitle = "Beautiful (feat. Camila Cabello)"
        val wantedArtist = "Bazzi, Camila Cabello"
        val exact = YouTubeMusicTrack(
            videoId = "gDfBzCed95A",
            title = "Beautiful (feat. Camila Cabello)",
            artist = "Bazzi",
            durationSeconds = 180,
        )
        assertThat(isPlausibleDownloadCandidate(exact, wantedTitle, wantedArtist, 180_000L)).isTrue()
        val cover = YouTubeMusicTrack(
            videoId = "AAAAAAAAAAA",
            title = "Beautiful (Piano Cover)",
            artist = "Piano Peace",
            durationSeconds = 180,
        )
        assertThat(isPlausibleDownloadCandidate(cover, wantedTitle, wantedArtist, 180_000L)).isFalse()
    }
}
