package com.lastwave.app.ui.playlist

import com.lastwave.app.data.generate.GeneratedTrack
import java.text.Collator

// Keep source indices through sorting/filtering: a song may occur more than once.
internal fun playlistTrackDisplayIndices(
    tracks: List<GeneratedTrack>,
    folderTracks: List<GeneratedTrack>,
    sort: PlaylistTrackSort,
    ascending: Boolean,
    query: String,
    // YouTube's Liked Music arrives newest-first; every other playlist appends new songs.
    newestFirst: Boolean = false,
): List<Int> {
    val cleanQuery = query.trim().lowercase()
    // Fast path: skip allocating a HashSet when folderTracks IS tracks (the 99% case) and
    // filter by search query BEFORE sorting so typing in large playlists stays instant.
    val visibleSet = if (folderTracks === tracks) null else folderTracks.toHashSet()
    val indices = ArrayList<Int>(tracks.size)
    for (i in tracks.indices) {
        val t = tracks[i]
        if (visibleSet != null && t !in visibleSet) continue
        if (cleanQuery.isNotEmpty() &&
            !t.name.lowercase().contains(cleanQuery) &&
            !t.artist.lowercase().contains(cleanQuery)
        ) continue
        indices += i
    }
    if (indices.size <= 1) return indices

    return when (sort) {
        PlaylistTrackSort.CUSTOM -> if (ascending) indices else indices.reversed()
        PlaylistTrackSort.DATE_ADDED -> if (ascending != newestFirst) indices else indices.reversed()
        PlaylistTrackSort.NAME, PlaylistTrackSort.ARTIST, PlaylistTrackSort.PLAY_TIME -> {
            // Locale collation so "Émile" sorts with "E", like YouTube Music; only allocated when needed.
            val collator = Collator.getInstance().apply { strength = Collator.PRIMARY }
            fun by(text: (GeneratedTrack) -> String): Comparator<Int> =
                Comparator { a, b ->
                    val sa = text(tracks[a]).trim()
                    val sb = text(tracks[b]).trim()
                    val c = collator.compare(sa, sb)
                    if (c != 0) c else sa.compareTo(sb, ignoreCase = true).let { if (it != 0) it else sa.compareTo(sb) }
                }
            when (sort) {
                PlaylistTrackSort.NAME -> indices.sortedWith(
                    (by { it.name }.thenComparing(by { it.artist })).let { if (ascending) it else it.reversed() },
                )
                PlaylistTrackSort.ARTIST -> indices.sortedWith(
                    (by { it.artist }.thenComparing(by { it.name })).let { if (ascending) it else it.reversed() },
                )
                PlaylistTrackSort.PLAY_TIME -> indices.sortedWith(
                    compareBy<Int> { tracks[it].durationMs == null }
                        .then(compareBy<Int> { tracks[it].durationMs ?: 0L }.let { if (ascending) it else it.reversed() })
                        .thenComparing(by { it.name }),
                )
                else -> indices
            }
        }
    }
}

internal fun selectedPlaylistTrackIndex(tracks: List<GeneratedTrack>, sourceIndex: Int, selected: GeneratedTrack): Int? {
    fun GeneratedTrack.matchesSelected() = this == selected || (selected.url.isNotBlank() && url == selected.url)
    if (tracks.getOrNull(sourceIndex)?.matchesSelected() == true) return sourceIndex
    return tracks.indexOf(selected).takeIf { it >= 0 }
        ?: tracks.indexOfFirst { it.matchesSelected() }.takeIf { it >= 0 }
}
