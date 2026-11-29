package com.lastwave.app

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.scrobble.GoogleDriveStreamImporter
import com.lastwave.app.data.scrobble.ScrobbleImportExport
import com.lastwave.app.data.spotify.mirror.SpotifyTrackNormalizer
import com.lastwave.app.diagnostics.AutoBugDetector
import com.lastwave.app.diagnostics.DiagnosticsRedactor
import com.lastwave.app.diagnostics.FlightEvent
import com.lastwave.app.diagnostics.FlightRecorder
import com.lastwave.app.playback.resolve.BeatMatchVerifier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Before
import org.junit.Test

class OnyxV129FixesTest {

    @Before
    fun setUp() {
        AutoBugDetector.resetForTest()
    }

    // ── 1. Piano Remix / Lo-Fi / Relaxing Cover Rejection & Extended Intro Tolerance ──

    @Test
    fun textMatch_rejectsPianoLofiAndRelaxingRemixes() {
        assertThat(TextMatch.isSameTake("Blinding Lights (Piano Version)", "Blinding Lights")).isFalse()
        assertThat(TextMatch.isSameTake("Blinding Lights - Lo-Fi Chill Remix", "Blinding Lights")).isFalse()
        assertThat(TextMatch.isSameTake("Blinding Lights (Relaxing Sleep Beat)", "Blinding Lights")).isFalse()
        assertThat(TextMatch.isSameTake("Blinding Lights", "Blinding Lights", candidateAlbum = "Relaxing Piano Covers Vol. 3")).isFalse()
        assertThat(TextMatch.isCoverOrDerivativeArtist("Piano Peace", "The Weeknd")).isTrue()
        assertThat(TextMatch.isCoverOrDerivativeArtist("Lofi Fruits Music", "The Weeknd")).isTrue()
        assertThat(TextMatch.isCoverOrDerivativeArtist("The Weeknd", "The Weeknd")).isFalse()
        // Explicit piano request must still match piano version!
        assertThat(TextMatch.isSameTake("River Flows In You (Piano Version)", "River Flows In You (Piano)")).isTrue()
    }

    @Test
    fun textMatch_toleratesExtendedOfficialIntroWhenArtistVerified() {
        // Expected 200s track, official music video has a 55s intro/outro pause -> 255s
        assertThat(TextMatch.isSevereDurationMismatch(expectedMs = 200_000L, candidateSec = 255, hasVerifiedArtistMatch = true)).isFalse()
        // Unknown cover artist with 55s drift is still rejected
        assertThat(TextMatch.isSevereDurationMismatch(expectedMs = 200_000L, candidateSec = 255, hasVerifiedArtistMatch = false)).isTrue()
    }

    // ── 2. Pause-Tolerant & Quality-Invariant Beat/Onset Verification ──

    @Test
    fun beatMatchVerifier_confirmsSameBeatWithLongIntroPauseAndLowerAmplitude() {
        // Build a synthetic 20-second beat/onset pattern at 50ms hop (400 frames) with distinct syncopation
        val pattern = FloatArray(400) { idx ->
            when {
                idx % 10 == 0 -> 1.0f
                idx % 25 == 3 -> 0.85f
                idx % 17 == 7 -> 0.6f
                else -> 0.02f
            }
        }
        // Candidate has 6 seconds (120 frames) of silence intro + scaled amplitude (simulating lower bitrate/gain)
        val candidate = FloatArray(120 + pattern.size + 80) { i ->
            if (i in 120 until 120 + pattern.size) pattern[i - 120] * 0.45f else 0.01f
        }
        val match = BeatMatchVerifier.computeBeatMatchConfidence(pattern, candidate)
        assertThat(match.isConfirmedSameRecording).isTrue()
        assertThat(match.isRejectedDifferentBeat).isFalse()
        assertThat(match.bestOffsetMs).isEqualTo(120L * 50L)
    }

    @Test
    fun beatMatchVerifier_rejectsCompletelyDifferentPianoOrLofiCadence() {
        val original = FloatArray(400) { idx ->
            when {
                idx % 9 == 0 -> 1.0f
                idx % 13 == 4 -> 0.8f
                else -> 0.01f
            }
        }
        // Slow sparse piano ballad cadence at completely unrelated intervals
        val pianoCover = FloatArray(450) { idx ->
            if (idx % 37 == 5) 0.9f else 0.02f
        }
        val result = BeatMatchVerifier.computeBeatMatchConfidence(original, pianoCover)
        assertThat(result.isConfirmedSameRecording).isFalse()
        assertThat(result.isRejectedDifferentBeat).isTrue()
    }

    // ── 3. Cross-Service Liked Song Normalization (Apostrophes, VEVO, Collaborators) ──

    @Test
    fun spotifyNormalizer_handlesApostrophesVevoAndCollaboratorOrder() {
        val k1 = SpotifyTrackNormalizer.canonicalTrackKey("Don't Stop Me Now", "Queen")
        val k2 = SpotifyTrackNormalizer.canonicalTrackKey("Dont Stop Me Now", "Queen - Topic")
        assertThat(k1).isEqualTo(k2)

        val v1 = SpotifyTrackNormalizer.canonicalTrackKey("Sorry", "JustinBieberVEVO")
        val v2 = SpotifyTrackNormalizer.canonicalTrackKey("Sorry", "Justin Bieber")
        assertThat(v1).isEqualTo(v2)

        val keysA = SpotifyTrackNormalizer.canonicalTrackKeys("Stay", "The Kid LAROI, Justin Bieber")
        val keysB = SpotifyTrackNormalizer.canonicalTrackKeys("Stay", "Justin Bieber & The Kid LAROI")
        assertThat(keysA.intersect(keysB)).isNotEmpty()
    }

    // ── 4. ZIP Data-Descriptor Fix (Spotify Extended History + Takeout) & TGZ ──

    @Test
    fun scrobbleImport_readsDataDescriptorZipWithTechnicalLogsAndTakeout() {
        val spotifyJson = """
            [
              {
                "ts": "2024-05-01T12:00:00Z",
                "ms_played": 210000,
                "master_metadata_track_name": "Starboy",
                "master_metadata_album_artist_name": "The Weeknd",
                "master_metadata_album_album_name": "Starboy"
              }
            ]
        """.trimIndent()
        val takeoutJson = """
            [
              {
                "header": "YouTube Music",
                "title": "Watched Midnight City",
                "subtitles": [{"name": "M83 - Topic"}],
                "time": "2024-05-02T14:30:00.000Z"
              }
            ]
        """.trimIndent()

        // Create a streaming Bit-3 Data Descriptor ZIP via ZipArchiveOutputStream (the exact
        // format that threw "invalid block lengths" with Android's java.util.zip.ZipInputStream)
        val zipBytes = ByteArrayOutputStream().apply {
            ZipArchiveOutputStream(this).use { zos ->
                fun put(name: String, content: String) {
                    val entry = ZipArchiveEntry(name)
                    zos.putArchiveEntry(entry)
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeArchiveEntry()
                }
                put("Spotify Technical Log Information/RawCoreStream_0.json", """{"broken": "log"}""")
                put("Spotify Extended Streaming History/Streaming_History_Audio_2024_0.json", spotifyJson)
                put("Takeout/YouTube and YouTube Music/history/watch-history.json", takeoutJson)
            }
        }.toByteArray()

        val result = ScrobbleImportExport.importFromStream(
            ByteArrayInputStream(zipBytes),
            fileNameHint = "my_spotify_data.zip",
        )
        assertThat(result.events).hasSize(2)
        assertThat(result.events.map { it.title }).containsAtLeast("Starboy", "Midnight City")
    }

    @Test
    fun scrobbleImport_readsTgzGoogleTakeoutArchive() {
        val takeoutJson = """
            [
              {
                "header": "YouTube Music",
                "title": "Watched Instant Crush",
                "subtitles": [{"name": "Daft Punk - Topic"}],
                "time": "2024-06-01T10:00:00.000Z"
              }
            ]
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val tgzBytes = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { gz ->
                TarArchiveOutputStream(gz).use { tos ->
                    val entry = TarArchiveEntry("Takeout/YouTube and YouTube Music/history/watch-history.json")
                    entry.size = takeoutJson.size.toLong()
                    tos.putArchiveEntry(entry)
                    tos.write(takeoutJson)
                    tos.closeArchiveEntry()
                }
            }
        }.toByteArray()

        val result = ScrobbleImportExport.importFromStream(
            ByteArrayInputStream(tgzBytes),
            fileNameHint = "takeout-2026.tgz",
        )
        assertThat(result.events).hasSize(1)
        assertThat(result.events.first().title).isEqualTo("Instant Crush")
    }

    // ── 5. Google Drive Zero-Download Link Parsing ──

    @Test
    fun googleDriveImporter_extractsFileIdAndConfirmForm() {
        val id = "1AbCdEfGhIjKlMnOpQrStUvWxYz012345"
        assertThat(GoogleDriveStreamImporter.extractDriveFileId("https://drive.google.com/file/d/$id/view?usp=sharing")).isEqualTo(id)
        assertThat(GoogleDriveStreamImporter.extractDriveFileId("https://drive.google.com/open?id=$id")).isEqualTo(id)
        assertThat(GoogleDriveStreamImporter.extractDriveFileId("https://drive.usercontent.google.com/download?id=$id&export=download")).isEqualTo(id)
        assertThat(GoogleDriveStreamImporter.extractDriveFileId(id)).isEqualTo(id)

        val html = """
            <html><body>
              <form id="download-form" action="https://drive.usercontent.google.com/download" method="get">
                <input type="hidden" name="id" value="$id">
                <input type="hidden" name="export" value="download">
                <input type="hidden" name="confirm" value="t">
                <input type="hidden" name="uuid" value="abc-123">
              </form>
            </body></html>
        """.trimIndent()
        val confirmed = GoogleDriveStreamImporter.buildConfirmedDownloadUrl(html, id)
        assertThat(confirmed).contains("confirm=t")
        assertThat(confirmed).contains("uuid=abc-123")
        assertThat(confirmed).contains("id=$id")
    }

    // ── 6. Developer Options Auto-Bug Detector & Secret Redactor ──

    @Test
    fun autoBugDetector_detectsRageTapImportErrorAndRedactsSecrets() {
        val baseTs = 1_700_000_000_000L
        repeat(4) { i ->
            AutoBugDetector.observe(
                FlightEvent(
                    seq = i.toLong() + 1L,
                    tsMs = baseTs + i * 300L,
                    monoMs = i * 300L,
                    category = FlightRecorder.CAT_UI_TAP,
                    screen = "PlaylistScreen",
                    action = "tap",
                    target = "PlayButton",
                ),
            )
        }
        AutoBugDetector.observe(
            FlightEvent(
                seq = 10L,
                tsMs = baseTs + 5_000L,
                monoMs = 5_000L,
                category = FlightRecorder.CAT_IMPORT_SYNC,
                screen = "Stats",
                action = "HistoryImport.failed",
                detail = "invalid block lengths",
                result = "ERROR",
            ),
        )
        val codes = AutoBugDetector.bugs.value.map { it.code }
        assertThat(codes).contains("RAGE_TAP")
        assertThat(codes).contains("IMPORT_SYNC_BUG")

        val redacted = DiagnosticsRedactor.redact("Authorization: Bearer secretToken1234567890 Cookie: sp_dc=abc123 user@example.com")
        assertThat(redacted).doesNotContain("secretToken1234567890")
        assertThat(redacted).doesNotContain("sp_dc=abc123")
        assertThat(redacted).doesNotContain("user@example.com")
    }
}
