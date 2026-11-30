package com.lastwave.app.data.scrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrobbleImportExportTest {

    @Test
    fun `Onyx JSON export and import round-trips fields cleanly`() {
        val original = listOf(
            ScrobbleEventEntity(
                trackKey = normalizeScrobbleTrackKey("Radiohead", "Weird Fishes/Arpeggi"),
                title = "Weird Fishes/Arpeggi",
                artist = "Radiohead",
                album = "In Rainbows",
                genre = "Alternative Rock",
                artworkUrl = "https://example.com/in-rainbows.jpg",
                durationMs = 318_000L,
                listenedMs = 318_000L,
                startedAtMs = 1_700_000_000_000L,
                scrobbledAtMs = 1_700_000_318_000L,
                sourcePackage = "com.lastwave.app",
                sourceAppName = "Onyx",
                isLoved = true,
            ),
        )

        val json = ScrobbleImportExport.exportToJson(original)
        val imported = ScrobbleImportExport.importFromText(json)

        assertEquals("Onyx JSON", imported.formatDetected)
        assertEquals(0, imported.skippedCount)
        assertEquals(1, imported.events.size)
        val item = imported.events.first()
        assertEquals("Weird Fishes/Arpeggi", item.title)
        assertEquals("Radiohead", item.artist)
        assertEquals("In Rainbows", item.album)
        assertEquals(318_000L, item.durationMs)
        assertEquals(1_700_000_318_000L, item.scrobbledAtMs)
        assertTrue(item.isLoved)
    }

    @Test
    fun `CSV export and import handles quoted commas and quotes`() {
        val original = listOf(
            ScrobbleEventEntity(
                trackKey = normalizeScrobbleTrackKey("Earth, Wind & Fire", "Hello, \"World\""),
                title = "Hello, \"World\"",
                artist = "Earth, Wind & Fire",
                album = "Greatest Hits",
                durationMs = 215_000L,
                listenedMs = 200_000L,
                startedAtMs = 1_700_100_000_000L,
                scrobbledAtMs = 1_700_100_200_000L,
                sourcePackage = "com.spotify.music",
                sourceAppName = "Spotify",
                isLoved = false,
            ),
        )

        val csv = ScrobbleImportExport.exportToCsv(original)
        val imported = ScrobbleImportExport.importFromText(csv)

        assertEquals("CSV", imported.formatDetected)
        assertEquals(1, imported.events.size)
        val item = imported.events.first()
        assertEquals("Hello, \"World\"", item.title)
        assertEquals("Earth, Wind & Fire", item.artist)
        assertEquals("Greatest Hits", item.album)
        assertEquals("Spotify", item.sourceAppName)
        assertEquals(1_700_100_200_000L, item.scrobbledAtMs)
    }

    @Test
    fun `imports Spotify Extended Streaming History and filters short skips and podcasts`() {
        val spotifyExtendedJson = """
            [
              {
                "ts": "2025-10-12T18:30:00Z",
                "ms_played": 214000,
                "master_metadata_track_name": "Instant Crush",
                "master_metadata_album_artist_name": "Daft Punk",
                "master_metadata_album_album_name": "Random Access Memories"
              },
              {
                "ts": "2025-10-12T18:35:00Z",
                "ms_played": 12000,
                "master_metadata_track_name": "Skipped Track",
                "master_metadata_album_artist_name": "Daft Punk",
                "master_metadata_album_album_name": "Random Access Memories"
              },
              {
                "ts": "2025-10-12T19:00:00Z",
                "ms_played": 1800000,
                "master_metadata_track_name": null,
                "master_metadata_album_artist_name": null,
                "episode_name": "Some Podcast Episode"
              }
            ]
        """.trimIndent()

        val result = ScrobbleImportExport.importFromText(spotifyExtendedJson)
        assertEquals("Spotify Extended History", result.formatDetected)
        assertEquals(1, result.events.size)
        assertEquals(2, result.skippedCount)
        val track = result.events.first()
        assertEquals("Instant Crush", track.title)
        assertEquals("Daft Punk", track.artist)
        assertEquals("Random Access Memories", track.album)
        assertEquals(214_000L, track.listenedMs)
        assertEquals("Spotify", track.sourceAppName)
    }

    @Test
    fun `imports Spotify Account Data Streaming History`() {
        val spotifyAccountJson = """
            [
              {
                "endTime": "2025-11-01 21:15",
                "artistName": "Tame Impala",
                "trackName": "Let It Happen",
                "msPlayed": 466000
              }
            ]
        """.trimIndent()

        val result = ScrobbleImportExport.importFromText(spotifyAccountJson)
        assertEquals("Spotify Streaming History", result.formatDetected)
        assertEquals(1, result.events.size)
        val track = result.events.first()
        assertEquals("Let It Happen", track.title)
        assertEquals("Tame Impala", track.artist)
        assertEquals(466_000L, track.listenedMs)
    }

    @Test
    fun `imports Lastfm JSON envelope and skips nowplaying entry`() {
        val lastFmJson = """
            {
              "recenttracks": {
                "track": [
                  {
                    "name": "Currently Playing",
                    "artist": { "#text": "Bonobo" },
                    "album": { "#text": "Migration" },
                    "@attr": { "nowplaying": "true" }
                  },
                  {
                    "name": "Kerala",
                    "artist": { "#text": "Bonobo" },
                    "album": { "#text": "Migration" },
                    "date": { "uts": "1730000000", "#text": "27 Oct 2024, 03:33" }
                  }
                ]
              }
            }
        """.trimIndent()

        val result = ScrobbleImportExport.importFromText(lastFmJson)
        assertEquals("Last.fm JSON", result.formatDetected)
        assertEquals(1, result.events.size)
        assertEquals(1, result.skippedCount)
        val track = result.events.first()
        assertEquals("Kerala", track.title)
        assertEquals("Bonobo", track.artist)
        assertEquals("Migration", track.album)
        assertEquals(1_730_000_000_000L, track.scrobbledAtMs)
        assertEquals(ScrobbleSyncStatus.SYNCED, track.lastFmSyncStatus)
    }

    @Test
    fun `full Spotify ZIP skips Technical Log Information error logs and avoids Account overlap`() {
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            fun addEntry(path: String, body: String) {
                zos.putNextEntry(java.util.zip.ZipEntry(path))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            addEntry(
                "Spotify Technical Log Information/PlaybackError.json",
                """[{"name":"Error 500","artist":"PlaybackEngine","timestamp":1730000000}]""",
            )
            addEntry(
                "Spotify Technical Log Information/RawCoreStream.json",
                """[{"name":"raw_chunk","artist":"cdn","timestamp":1730000005}]""",
            )
            addEntry(
                "Spotify Extended Streaming History/Streaming_History_Audio_2025.json",
                """[{"ts":"2025-11-01T21:15:00Z","ms_played":240000,"master_metadata_track_name":"Let It Happen","master_metadata_album_artist_name":"Tame Impala","master_metadata_album_album_name":"Currents"}]""",
            )
            addEntry(
                "Spotify Account Data/StreamingHistory_music_0.json",
                """[{"endTime":"2025-11-01 21:15","artistName":"Tame Impala","trackName":"Let It Happen","msPlayed":240000}]""",
            )
        }
        val result = ScrobbleImportExport.importFromZipBytes(baos.toByteArray())
        assertEquals(1, result.events.size)
        assertEquals("Let It Happen", result.events.first().title)
        assertEquals("Tame Impala", result.events.first().artist)
        assertEquals("Currents", result.events.first().album)
    }

    @Test
    fun `full Google Takeout ZIP handles ALL YouTube plus YT Music and skips non-YouTube and Ads`() {
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            fun addEntry(path: String, body: String) {
                zos.putNextEntry(java.util.zip.ZipEntry(path))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            addEntry(
                "Takeout/Chrome/BrowserHistory.json",
                """[{"name":"Random Page","artist":"Chrome","timestamp":1730000000}]""",
            )
            addEntry(
                "Takeout/YouTube and YouTube Music/playlists/Liked videos.csv",
                "Video Id,Time Added\nabcdef12345,2025-01-01T00:00:00Z",
            )
            addEntry(
                "Takeout/YouTube and YouTube Music/history/watch-history.json",
                """[
                  {
                    "header": "YouTube Music",
                    "title": "Watched Midnight City - Radio Edit",
                    "titleUrl": "https://music.youtube.com/watch?v=dX3k_QDnzHE",
                    "subtitles": [{"name": "M83 - Topic"}],
                    "time": "2025-11-02T10:00:00.123456Z"
                  },
                  {
                    "header": "YouTube",
                    "title": "Watched Sponsored Car Ad",
                    "titleUrl": "https://www.youtube.com/watch?v=aaaaaaaaaaa",
                    "subtitles": [{"name": "Ad Brand Official"}],
                    "details": [{"name": "From Google Ads"}],
                    "time": "2025-11-02T10:05:00Z"
                  },
                  {
                    "header": "YouTube",
                    "title": "Watched Best Smartphones 2026 - Full Review",
                    "titleUrl": "https://www.youtube.com/watch?v=bbbbbbbbbbb",
                    "subtitles": [{"name": "Tech Reviewer Official"}],
                    "time": "2025-11-02T10:10:00Z"
                  }
                ]""",
            )
        }
        val result = ScrobbleImportExport.importFromZipBytes(baos.toByteArray())
        assertEquals(2, result.events.size)
        val ytMusicSong = result.events.first { it.sourceAppName == "YouTube Music" }
        assertEquals("M83", ytMusicSong.artist)
        assertTrue(ytMusicSong.title.startsWith("Midnight City"))
        assertEquals(ScrobbleMediaCategory.MUSIC, ytMusicSong.mediaCategory)

        val ytVideo = result.events.first { it.sourceAppName == "YouTube" }
        assertEquals(ScrobbleMediaCategory.VIDEO, ytVideo.mediaCategory)
        assertEquals("com.google.android.apps.youtube.music.takeout", ytMusicSong.sourcePackage)
        assertEquals("com.google.android.youtube.takeout", ytVideo.sourcePackage)
    }

    @Test
    fun `streaming JSON array parser handles unfiltered YouTube plus Shorts plus YT Music cleanly`() {
        val json = """
            [
              {
                "header": "YouTube Music",
                "title": "Watched Nikes",
                "titleUrl": "https://music.youtube.com/watch?v=11111111111",
                "subtitles": [{"name": "Frank Ocean - Topic"}],
                "time": "2024-05-01T12:00:00Z"
              },
              {
                "header": "YouTube",
                "title": "Watched Funny Cat Moment",
                "titleUrl": "https://www.youtube.com/shorts/22222222222",
                "subtitles": [{"name": "Frank Ocean"}],
                "time": "2024-05-01T12:02:00Z"
              },
              {
                "header": "YouTube",
                "title": "Watched Kendrick Lamar - Not Like Us (Official Music Video)",
                "titleUrl": "https://www.youtube.com/watch?v=33333333333",
                "subtitles": [{"name": "Kendrick Lamar"}],
                "time": "2024-05-01T12:10:00Z"
              }
            ]
        """.trimIndent()
        val res = ScrobbleImportExport.importFromStream(
            java.io.ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)),
            fileNameHint = "watch-history.json",
        )
        assertEquals(3, res.events.size)
        val musicEvents = res.events.filter { ScrobbleMediaCategory.isMusic(it.mediaCategory) }
        val videoEvents = res.events.filter { !ScrobbleMediaCategory.isMusic(it.mediaCategory) }
        assertEquals(2, musicEvents.size)
        assertEquals(1, videoEvents.size)
        assertTrue(videoEvents.first().title.contains("Funny Cat"))
    }

    @Test
    fun `YouTube Takeout watch-history html with trailing newlines and narrow nbsp parses 100 percent of entries`() {
        val html = """
            <!DOCTYPE html>
            <html><body>
            <div class="outer-cell mdl-cell mdl-cell--12-col mdl-shadow--2dp">
              <div class="mdl-grid">
                <div class="header-cell mdl-cell mdl-cell--12-col"><p class="mdl-typography--title">YouTube Music<br></p></div>
                <div class="content-cell mdl-cell mdl-cell--6-col mdl-typography--body-1">
                  Watched <a href="https://music.youtube.com/watch?v=abc12345678">Blinding Lights</a><br>
                  <a href="https://www.youtube.com/channel/UC123">The Weeknd - Topic</a><br>
                  Nov 28, 2026, 3:14:22&#x202f;PM MST
                </div>
              </div>
            </div>
            <div class="outer-cell mdl-cell mdl-cell--12-col mdl-shadow--2dp">
              <div class="mdl-grid">
                <div class="header-cell mdl-cell mdl-cell--12-col"><p class="mdl-typography--title">YouTube<br></p></div>
                <div class="content-cell mdl-cell mdl-cell--6-col mdl-typography--body-1">
                  Watched <a href="https://www.youtube.com/watch?v=def87654321">Galaxy Z Flip 7 Full Review</a><br>
                  <a href="https://www.youtube.com/channel/UC999">Tech Channel</a><br>
                  Nov 27, 2026, 9:05:10 PM GMT-07:00
                </div>
              </div>
            </div>
            </body></html>
        """.trimIndent()

        val res = ScrobbleImportExport.importFromText(html)
        assertEquals(2, res.events.size)
        val music = res.events.first { it.sourceAppName == "YouTube Music" }
        assertEquals("The Weeknd", music.artist)
        assertEquals("Blinding Lights", music.title)
        assertEquals(ScrobbleMediaCategory.MUSIC, music.mediaCategory)

        val video = res.events.first { it.sourceAppName == "YouTube" }
        assertEquals(ScrobbleMediaCategory.VIDEO, video.mediaCategory)
    }

    @Test
    fun `ZIP with standalone MyActivity json and products YouTube Music tag imports cleanly`() {
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("MyActivity.json"))
            val body = """
                [
                  {"note": "leading non-matching header row"},
                  {
                    "header": "YouTube",
                    "products": ["YouTube Music"],
                    "title": "Watched Starboy",
                    "titleUrl": "https://www.youtube.com/watch?v=34Na4j8AVgA",
                    "subtitles": [{"name": "The Weeknd - Topic"}],
                    "time": "2026-01-10T18:20:00Z"
                  }
                ]
            """.trimIndent()
            zos.write(body.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val res = ScrobbleImportExport.importFromZipBytes(baos.toByteArray())
        assertEquals(1, res.events.size)
        assertEquals("YouTube Music", res.events.first().sourceAppName)
        assertEquals(ScrobbleMediaCategory.MUSIC, res.events.first().mediaCategory)
        assertEquals("The Weeknd", res.events.first().artist)
        assertEquals("Starboy", res.events.first().title)
    }

    @Test
    fun `unified Home stats immediately reflect imported Spotify and YouTube Music totals above Lastfm`() {
        val lastFmOnly = com.lastwave.app.data.repository.HomeStats(
            scrobbles = 1_200L,
            trackCount = 400L,
            artistCount = 120L,
            albumCount = 90L,
            avatarUrl = "https://lastfm.example/avatar.png",
        )
        val importedLocalMusic = com.lastwave.app.data.repository.HomeStats(
            scrobbles = 48_500L,
            trackCount = 9_400L,
            artistCount = 2_100L,
            albumCount = 1_850L,
            avatarUrl = null,
        )
        val merged = com.lastwave.app.ui.home.HomeViewModel.mergeUnifiedHomeStats(lastFmOnly, importedLocalMusic)!!
        assertEquals(48_500L, merged.scrobbles)
        assertEquals(9_400L, merged.trackCount)
        assertEquals(2_100L, merged.artistCount)
        assertEquals(1_850L, merged.albumCount)
        assertEquals("https://lastfm.example/avatar.png", merged.avatarUrl)
        assertTrue(com.lastwave.app.ui.home.HomeViewModel.shouldUseUnifiedLocalCharts(lastFmOnly, importedLocalMusic))
    }
}
