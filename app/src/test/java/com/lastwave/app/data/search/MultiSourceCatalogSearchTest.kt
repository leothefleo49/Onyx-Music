package com.lastwave.app.data.search

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MultiSourceCatalogSearchTest {

    @Test
    fun parseDeezerPlaylists_extractsIdMetadataAndSkipsEmptyPlaylists() {
        val body = """
            {
              "data": [
                {
                  "id": 908622995,
                  "title": "Christmas Jazz Classics",
                  "nb_tracks": 64,
                  "picture_xl": "https://cdn.deezer.com/xl.jpg",
                  "user": { "name": "Deezer Jazz Editor" }
                },
                {
                  "id": 999999,
                  "title": "Empty List",
                  "nb_tracks": 0,
                  "user": { "name": "Nobody" }
                }
              ]
            }
        """.trimIndent()

        val results = MultiSourceCatalogSearch.parseDeezerPlaylists(body)
        assertThat(results).hasSize(1)
        val first = results.first()
        assertThat(first.entityId).isEqualTo("dz_908622995")
        assertThat(first.name).isEqualTo("Christmas Jazz Classics")
        assertThat(first.artist).isEqualTo("Deezer Jazz Editor")
        assertThat(first.artworkUrl).isEqualTo("https://cdn.deezer.com/xl.jpg")
        assertThat(first.subtitle).contains("Deezer")
        assertThat(first.subtitle).contains("64 tracks")
    }

    @Test
    fun parseDeezerPlaylistDetail_returnsPlayableTracksAndHeader() {
        val body = """
            {
              "id": 908622995,
              "title": "Cozy Christmas Jazz",
              "nb_tracks": 2,
              "picture_xl": "https://cdn.deezer.com/cover.jpg",
              "creator": { "name": "Jazz Lounge" },
              "tracks": {
                "data": [
                  {
                    "title": "Christmas Time Is Here",
                    "duration": 165,
                    "artist": { "name": "Vince Guaraldi Trio" },
                    "album": { "title": "A Charlie Brown Christmas", "cover_xl": "https://cdn.deezer.com/t1.jpg" }
                  },
                  {
                    "title": "Winter Wonderland",
                    "duration": 192,
                    "artist": { "name": "Bill Evans" },
                    "album": { "title": "Holiday Sessions", "cover_big": "https://cdn.deezer.com/t2.jpg" }
                  }
                ]
              }
            }
        """.trimIndent()

        val detail = MultiSourceCatalogSearch.parseDeezerPlaylistDetail("dz_908622995", body)
        assertThat(detail).isNotNull()
        assertThat(detail!!.id).isEqualTo("dz_908622995")
        assertThat(detail.title).isEqualTo("Cozy Christmas Jazz")
        assertThat(detail.author).isEqualTo("Deezer • Jazz Lounge")
        assertThat(detail.isComplete).isTrue()
        assertThat(detail.tracks).hasSize(2)
        assertThat(detail.tracks[0].title).isEqualTo("Christmas Time Is Here")
        assertThat(detail.tracks[0].artist).isEqualTo("Vince Guaraldi Trio")
        assertThat(detail.tracks[0].durationSeconds).isEqualTo(165)
        assertThat(detail.tracks[1].artworkUrl).isEqualTo("https://cdn.deezer.com/t2.jpg")
    }

    @Test
    fun parseSpotifyCatalog_parsesPlaylistsAlbumsArtistsAndTracks() {
        val playlistBody = """
            {
              "playlists": {
                "items": [
                  null,
                  {
                    "id": "37i9dQZF1DX6R7QUWePReA",
                    "name": "Christmas Jazz",
                    "owner": { "display_name": "Spotify" },
                    "tracks": { "total": 110 },
                    "images": [{ "url": "https://i.scdn.co/pl.jpg" }]
                  }
                ]
              }
            }
        """.trimIndent()

        val playlists = MultiSourceCatalogSearch.parseSpotifyPlaylists(playlistBody)
        assertThat(playlists).hasSize(1)
        assertThat(playlists.first().entityId).isEqualTo("sp_37i9dQZF1DX6R7QUWePReA")
        assertThat(playlists.first().subtitle).contains("Spotify")
        assertThat(playlists.first().subtitle).contains("110 tracks")

        val albumBody = """
            {
              "albums": {
                "items": [
                  {
                    "name": "A Charlie Brown Christmas",
                    "release_date": "1965-12-01",
                    "artists": [{ "name": "Vince Guaraldi Trio" }],
                    "images": [{ "url": "https://i.scdn.co/alb.jpg" }]
                  }
                ]
              }
            }
        """.trimIndent()
        val albums = MultiSourceCatalogSearch.parseSpotifyAlbums(albumBody)
        assertThat(albums).hasSize(1)
        assertThat(albums.first().name).isEqualTo("A Charlie Brown Christmas")
        assertThat(albums.first().artist).isEqualTo("Vince Guaraldi Trio")
        assertThat(albums.first().subtitle).contains("1965")

        val artistBody = """
            {
              "artists": {
                "items": [
                  { "name": "Bill Evans", "images": [{ "url": "https://i.scdn.co/art.jpg" }] }
                ]
              }
            }
        """.trimIndent()
        val artists = MultiSourceCatalogSearch.parseSpotifyArtists(artistBody)
        assertThat(artists).hasSize(1)
        assertThat(artists.first().name).isEqualTo("Bill Evans")

        val trackBody = """
            {
              "tracks": {
                "items": [
                  {
                    "name": "Skating",
                    "duration_ms": 144000,
                    "artists": [{ "name": "Vince Guaraldi Trio" }],
                    "album": {
                      "name": "A Charlie Brown Christmas",
                      "images": [{ "url": "https://i.scdn.co/tr.jpg" }]
                    }
                  }
                ]
              }
            }
        """.trimIndent()
        val tracks = MultiSourceCatalogSearch.parseSpotifyTracks(trackBody)
        assertThat(tracks).hasSize(1)
        assertThat(tracks.first().durationMs).isEqualTo(144_000L)
        assertThat(tracks.first().subtitle).isEqualTo("A Charlie Brown Christmas")
    }

    @Test
    fun parseItunesAlbums_upgradesArtworkResolution() {
        val body = """
            {
              "results": [
                {
                  "collectionName": "Ella Wishes You a Swinging Christmas",
                  "artistName": "Ella Fitzgerald",
                  "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/100x100bb.jpg",
                  "releaseDate": "1960-07-15T07:00:00Z"
                }
              ]
            }
        """.trimIndent()

        val albums = MultiSourceCatalogSearch.parseItunesAlbums(body)
        assertThat(albums).hasSize(1)
        assertThat(albums.first().artworkUrl).contains("600x600bb")
        assertThat(albums.first().subtitle).contains("Apple Music")
        assertThat(albums.first().subtitle).contains("1960")
    }

    @Test
    fun interleaveDistinct_mergesSourcesFairlyWithoutDuplicates() {
        val ytm = listOf("A", "B", "C")
        val spotify = listOf("a", "D", "E")
        val deezer = listOf("F", "b", "G")

        val merged = MultiSourceCatalogSearch.interleaveDistinct(
            lists = listOf(ytm, spotify, deezer),
            limit = 6,
            keyOf = { it },
        )
        assertThat(merged).containsExactly("A", "D", "F", "B", "E", "G").inOrder()
    }
}
