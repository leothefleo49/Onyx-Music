package com.lastwave.app.data.model

import androidx.compose.runtime.Immutable
import com.lastwave.app.data.local.ArtistStatSource
import com.lastwave.app.playback.PlayableTrack
import java.util.Locale

/** One service's audience figure for an artist (monthly listeners, subscribers, fans...). */
@Immutable
data class ArtistStatEntry(
    val source: ArtistStatSource,
    val sourceLabel: String,
    val metricLabel: String,
    val value: String,
    val rawCount: Long? = null,
) {
    /** Compact label used in the "All sources" strip. */
    val shortLabel: String
        get() = "$sourceLabel: $value"
}

/** Formats a raw audience count the way each service displays it. */
internal fun formatArtistAudienceCount(count: Long, metricLabel: String): String {
    val value = when {
        count >= 1_000_000_000L -> String.format(Locale.US, "%.1fB", count / 1_000_000_000.0)
        count >= 1_000_000L -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
        count >= 1_000L -> String.format(Locale.US, "%.1fK", count / 1_000.0)
        else -> count.toString()
    }
    return "$value $metricLabel"
}

@Immutable
data class ArtistAlbumItem(
    val title: String,
    val browseId: String = "",
    val year: String? = null,
    val type: String? = null, // "Album", "Single", "EP"
    val artworkUrl: String? = null,
)

@Immutable
data class ArtistSummaryItem(
    val name: String,
    val browseId: String = "",
    val artworkUrl: String? = null,
    val subtitle: String? = null,
)

@Immutable
data class ArtistPageData(
    val name: String,
    val browseId: String = "",
    val artworkUrl: String? = null,
    val bannerUrl: String? = null,
    val monthlyListeners: String? = null,
    val subscribers: String? = null,
    val bio: String? = null,
    val tags: List<String> = emptyList(),
    val topSongs: List<PlayableTrack> = emptyList(),
    val albums: List<ArtistAlbumItem> = emptyList(),
    val singles: List<ArtistAlbumItem> = emptyList(),
    val similarArtists: List<ArtistSummaryItem> = emptyList(),
    val fallbackArtworkUrl: String? = null,
    /** Audience figures from each service, in display priority order. */
    val stats: List<ArtistStatEntry> = emptyList(),
) {
    /** Stat for one service, or null for [ArtistStatSource.ALL] / when unavailable. */
    fun statFor(source: ArtistStatSource): ArtistStatEntry? =
        stats.firstOrNull { it.source == source }
}

@Immutable
data class AlbumPageData(
    val title: String,
    val artist: String,
    val artistBrowseId: String? = null,
    val browseId: String = "",
    val artworkUrl: String? = null,
    val releaseYear: String? = null,
    val trackCountText: String? = null,
    val durationText: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val tracks: List<PlayableTrack> = emptyList(),
    val otherAlbums: List<ArtistAlbumItem> = emptyList(),
)
