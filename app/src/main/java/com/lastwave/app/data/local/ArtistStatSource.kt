package com.lastwave.app.data.local

import kotlinx.serialization.Serializable

/**
 * Which service's audience figure the artist page shows. Every source is
 * fetched independently, so "All sources" can show Spotify monthly listeners,
 * YouTube Music subscribers, Last.fm listeners and Deezer fans side by side.
 */
@Serializable
enum class ArtistStatSource(val id: String, val label: String) {
    ALL("all", "All sources"),
    SPOTIFY("spotify", "Spotify"),
    YOUTUBE_MUSIC("youtube_music", "YouTube Music"),
    LAST_FM("last_fm", "Last.fm"),
    DEEZER("deezer", "Deezer");

    companion object {
        fun fromId(raw: String?): ArtistStatSource =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}
