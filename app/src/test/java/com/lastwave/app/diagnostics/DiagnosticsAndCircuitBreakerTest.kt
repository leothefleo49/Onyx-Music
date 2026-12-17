package com.lastwave.app.diagnostics

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.canvas.TidalApiCircuitBreaker
import com.lastwave.app.data.canvas.TidalCanvas
import org.junit.After
import org.junit.Before
import org.junit.Test

class DiagnosticsAndCircuitBreakerTest {

    @Before
    fun setUp() {
        AutoBugDetector.clearAll()
        TidalApiCircuitBreaker.resetForTesting()
    }

    @After
    fun tearDown() {
        AutoBugDetector.clearAll()
        TidalApiCircuitBreaker.resetForTesting()
    }

    @Test
    fun tidalCircuitBreaker_opensOn401And403AndIgnoresNormalStatuses() {
        val t0 = 1_000_000L
        assertThat(TidalApiCircuitBreaker.isOpen(t0)).isFalse()

        TidalApiCircuitBreaker.recordHttpStatus(200, t0)
        TidalApiCircuitBreaker.recordHttpStatus(404, t0)
        assertThat(TidalApiCircuitBreaker.isOpen(t0)).isFalse()

        TidalApiCircuitBreaker.recordHttpStatus(401, t0)
        assertThat(TidalApiCircuitBreaker.isOpen(t0 + 1_000L)).isTrue()
        assertThat(TidalApiCircuitBreaker.isOpen(t0 + 5L * 60L * 60L * 1000L)).isTrue()
        assertThat(TidalApiCircuitBreaker.isOpen(t0 + 6L * 60L * 60L * 1000L + 1L)).isFalse()
    }

    @Test
    fun tidalCanvas_hasNoHardcodedTokenByDefault() {
        assertThat(TidalCanvas.activeTokenOrNull()).isNull()
    }

    @Test
    fun debugBundleExporter_sanitizesWindowsIllegalZipCharacters() {
        val raw = "06_CRASHES/crash-2026-11-29 09:38:40.902-28955.txt"
        val sanitized = DebugBundleExporter.sanitizeZipEntryName(raw)
        assertThat(sanitized).isEqualTo("06_CRASHES/crash-2026-11-29 09-38-40.902-28955.txt")
        assertThat(sanitized).doesNotContain(":")
    }

    @Test
    fun anrWatchdog_identifiesIdleNativePollOnceStackAsNonAnr() {
        val idleStack = arrayOf(
            StackTraceElement("android.os.MessageQueue", "nativePollOnce", "MessageQueue.java", -2),
            StackTraceElement("android.os.MessageQueue", "next", "MessageQueue.java", 773),
        )
        val blockedStack = arrayOf(
            StackTraceElement("java.lang.Object", "wait", "Object.java", -2),
            StackTraceElement("com.lastwave.app.ui.MainShell", "render", "MainShell.kt", 120),
        )
        assertThat(AnrWatchdog.isIdleMainStack(idleStack)).isTrue()
        assertThat(AnrWatchdog.isIdleMainStack(emptyArray())).isTrue()
        assertThat(AnrWatchdog.isIdleMainStack(blockedStack)).isFalse()
    }

    @Test
    fun autoBugDetector_ignoresCoilCancelledRequestsAndGenericComposeDeadTaps() {
        val t0 = 1_760_000_000_000L
        // 6 benign Coil image cancellations while scrolling fast
        for (i in 0 until 6) {
            AutoBugDetector.observe(
                FlightEvent(
                    seq = i.toLong() + 1L,
                    tsMs = t0 + i * 200L,
                    monoMs = i * 200L,
                    category = FlightRecorder.CAT_NETWORK,
                    action = "GET yt3.googleusercontent.com",
                    target = "/art_$i.jpg",
                    detail = "IOException: Canceled",
                    result = "ERR",
                    screen = "main_shell",
                ),
            )
        }
        // Generic Compose root taps spaced 4s apart should NOT produce false DEAD_TAP
        AutoBugDetector.observe(
            FlightEvent(
                seq = 10L,
                tsMs = t0 + 1_000L,
                monoMs = 1_000L,
                category = FlightRecorder.CAT_UI_TAP,
                action = "tap",
                target = "AndroidViewsHandler",
                screen = "settings",
            ),
        )
        AutoBugDetector.observe(
            FlightEvent(
                seq = 11L,
                tsMs = t0 + 5_000L,
                monoMs = 5_000L,
                category = FlightRecorder.CAT_UI_TAP,
                action = "tap",
                target = "AndroidViewsHandler",
                screen = "settings",
            ),
        )
        assertThat(AutoBugDetector.bugs.value).isEmpty()

        // Real 429 storm MUST still be detected!
        for (i in 0 until 4) {
            AutoBugDetector.observe(
                FlightEvent(
                    seq = 20L + i,
                    tsMs = t0 + 20_000L + i * 500L,
                    monoMs = 20_000L + i * 500L,
                    category = FlightRecorder.CAT_NETWORK,
                    action = "GET api-partner.spotify.com",
                    target = "/pathfinder/v1/query",
                    detail = "rate limited",
                    result = "429",
                    screen = "main_shell",
                ),
            )
        }
        assertThat(AutoBugDetector.bugs.value.map { it.code }).contains("HTTP_ERROR_STORM")
    }

    @Test
    fun autoBugDetector_ignoresBenignExternalPlayAndEmptyErrorTelemetryButStillFlagsRealFaults() {
        val t0 = 1_770_000_000_000L
        AutoBugDetector.observe(
            FlightEvent(
                seq = 1L,
                tsMs = t0,
                monoMs = 0L,
                category = FlightRecorder.CAT_PLAYBACK,
                action = "external_play",
                detail = "track='Standby' pos=135886ms statePlaying=false buffering=false error=false pendingRequest=false",
                result = "requested",
                screen = "main_shell",
            ),
        )
        AutoBugDetector.observe(
            FlightEvent(
                seq = 2L,
                tsMs = t0 + 100L,
                monoMs = 100L,
                category = FlightRecorder.CAT_PLAYBACK,
                action = "Stream",
                detail = "stage=next-prepared videoId=abc123 client=WEB itag=251 mime=audio/webm expiry=fresh retry=0 http=0 error=",
                result = "",
                screen = "main_shell",
            ),
        )
        AutoBugDetector.observe(
            FlightEvent(
                seq = 3L,
                tsMs = t0 + 200L,
                monoMs = 200L,
                category = FlightRecorder.CAT_PLAYBACK,
                action = "QualitySwitch",
                detail = "track='Song' q=27 outcome=no-candidate gateMs=1200 resolveMs=-1 validationMs=-1",
                result = "",
                screen = "main_shell",
            ),
        )
        assertThat(AutoBugDetector.bugs.value).isEmpty()

        // A real stream failure must still be reported as PLAYBACK_FAULT.
        AutoBugDetector.observe(
            FlightEvent(
                seq = 4L,
                tsMs = t0 + 300L,
                monoMs = 300L,
                category = FlightRecorder.CAT_PLAYBACK,
                action = "Stream",
                detail = "stage=loader-resolve videoId=abc123 client=unresolved itag=-1 mime=unknown expiry=unknown retry=0 http=0 error=IOException",
                result = "",
                screen = "main_shell",
            ),
        )
        assertThat(AutoBugDetector.bugs.value.map { it.code }).contains("PLAYBACK_FAULT")
    }
}
