package com.lastwave.app.data.playlist

import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.spotify.SpotifyAuthRepository
import com.lastwave.app.data.spotify.SpotifyWebPlayer
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.Test

class SpotifyHomePlaylistParsingTest {

    private fun importer() = SpotifyPlaylistImporter(
        okHttpClient = OkHttpClient(),
        innerTube = mockk<InnerTubeMusicApi>(relaxed = true),
        spotifyAuthRepository = mockk<SpotifyAuthRepository>(relaxed = true),
    )

    @Test
    fun `home feed playlists include Made For You and AI generated shelves`() {
        val body = """
            {"data":{"home":{"sectionContainer":{"sections":{"items":[
              {"data":{"title":{"transformedLabel":"Made For You"}},
               "sectionItems":{"items":[
                 {"content":{"data":{
                    "uri":"spotify:playlist:37i9dQZF1DXcBWIGoYBM5M",
                    "name":"Discover Weekly",
                    "ownerV2":{"data":{"name":"Spotify"}},
                    "images":{"items":[{"sources":[{"url":"https://img/discover.jpg"}]}]},
                    "content":{"totalCount":30}
                 }}},
                 {"content":{"data":{
                    "__typename":"PlaylistResponseWrapper",
                    "data":{
                      "uri":"spotify:playlist:aiPromptedPlaylist1",
                      "name":"Late Night Drive AI Mix",
                      "images":{"items":[{"sources":[{"url":"https://img/ai.jpg"}]}]}
                    }
                 }}},
                 {"content":{"data":{"uri":"spotify:album:abc","name":"Not a playlist"}}}
               ]}},
              {"data":{"title":{"transformedLabel":"Recently played"}},
               "sectionItems":{"items":[
                 {"content":{"data":{
                    "uri":"spotify:playlist:userOwnedPlaylist",
                    "name":"My Own Playlist",
                    "ownerV2":{"data":{"name":"Me"}}
                 }}}
               ]}}
            ]}}}}}
        """.trimIndent()
        val parsed = importer().parseHomePlaylists(body)
        assertThat(parsed.map { it.id }).containsExactly(
            "37i9dQZF1DXcBWIGoYBM5M",
            "aiPromptedPlaylist1",
            "userOwnedPlaylist",
        ).inOrder()
        assertThat(parsed.all { it.isFromSpotifyHome }).isTrue()
        assertThat(parsed[0].description).isEqualTo("Made For You")
        assertThat(parsed[0].artworkUrl).isEqualTo("https://img/discover.jpg")
        assertThat(parsed[0].trackCount).isEqualTo(30)
        assertThat(parsed[1].name).isEqualTo("Late Night Drive AI Mix")
        assertThat(parsed[1].artworkUrl).isEqualTo("https://img/ai.jpg")
    }

    @Test
    fun `library parser tolerates nested generated playlist wrapper shapes`() {
        val body = """
            {"data":{"me":{"libraryV3":{"items":[
              {"item":{"__typename":"PlaylistResponseWrapper","data":{
                 "uri":"spotify:playlist:normalPlaylist",
                 "name":"Normal Playlist",
                 "content":{"totalCount":12}
              }}},
              {"item":{"__typename":"SomeNewPromptedPlaylistWrapper","data":{
                 "__typename":"PlaylistResponseWrapper",
                 "data":{
                    "uri":"spotify:playlist:prompted123",
                    "name":"Prompted Playlist",
                    "content":{"totalCount":25}
                 }
              }}}
            ]}}}}
        """.trimIndent()
        val parsed = importer().parseUserPlaylists(body)
        assertThat(parsed.map { it.id }).containsExactly("normalPlaylist", "prompted123").inOrder()
        assertThat(parsed[1].name).isEqualTo("Prompted Playlist")
        assertThat(parsed[1].trackCount).isEqualTo(25)
    }

    @Test
    fun `web player query hash reads both declaration formats`() {
        val legacy = """["fetchSomething","query","0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",null]"""
        val named = """name:"home",operation:"query",sha256Hash:"abcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcd""""
        assertThat(SpotifyWebPlayer.queryHash(legacy, "fetchSomething"))
            .isEqualTo("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
        assertThat(SpotifyWebPlayer.queryHash(named, "home"))
            .isEqualTo("abcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcdefabcd")
    }
}
