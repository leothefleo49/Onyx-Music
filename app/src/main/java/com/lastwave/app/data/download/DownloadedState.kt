package com.lastwave.app.data.download

import com.lastwave.app.data.music.TextMatch

/**
 * Pure helpers for "is every song in this playlist downloaded?" UI highlights.
 *
 * The playlists used to remember a transient toggle (`downloadToggleOn` /
 * `downloadTriggered`) that reset every time the screen or app was reopened, so
 * an already-downloaded playlist lost its highlight. These helpers derive the
 * highlight from the real downloads table (via [TrackDownloadManager.downloadedIdentities]),
 * so it persists across restarts and turns off the moment a song is added or a
 * download is removed.
 */
data class PlaylistDownloadCheck(
    val title: String,
    val artist: String,
    /** Device-local / imported files are already on the device and never need a download. */
    val isLocal: Boolean = false,
)

/** First credited artist: "Alex Jean, De La Cruz" -> "Alex Jean". */
internal fun downloadPrimaryArtist(artist: String): String {
    var name = artist.trim()
    name = name.split(Regex("(?i)\\s+(feat\\.?|ft\\.?|featuring|with)\\s+.*$"))
        .firstOrNull()?.trim().orEmpty().ifBlank { name }
    name = name.split(',', ';', '&', '/', '、', '×')
        .firstOrNull()?.trim().orEmpty().ifBlank { name }
    name = name.split(Regex("(?i)\\s+x\\s+"))
        .firstOrNull()?.trim().orEmpty().ifBlank { name }
    return name.ifBlank { artist.trim() }
}

/** Normalized title|artist identity used for downloaded-row matching. */
internal fun downloadIdentityKey(title: String, artist: String): String =
    "${TextMatch.normalize(title)}|${TextMatch.normalize(artist)}"

/** Identity keys contributed by one downloaded-track row. */
internal fun downloadedRowIdentities(trackKey: String, title: String, artist: String): List<String> {
    val keys = LinkedHashSet<String>(4)
    val key = trackKey.trim().lowercase()
    if (key.isNotBlank()) keys += key
    val full = downloadIdentityKey(title, artist)
    if (full != "|") keys += full
    val primary = downloadPrimaryArtist(artist)
    if (primary.isNotBlank() && !primary.equals(artist.trim(), ignoreCase = true)) {
        keys += downloadIdentityKey(title, primary)
    }
    // Also index the title with every credited artist individually so
    // "Artist A, Artist B" rows match "Artist B" playlist entries.
    if (artist.isNotBlank()) {
        artist.split(',', ';', '&', '/').map(String::trim).filter(String::isNotBlank).forEach { credit ->
            keys += downloadIdentityKey(title, credit)
        }
    }
    return keys.toList()
}

internal fun isTrackDownloadedIn(
    title: String,
    artist: String,
    isLocal: Boolean,
    downloadedIdentities: Set<String>,
): Boolean {
    if (isLocal) return true
    if (title.isBlank() || downloadedIdentities.isEmpty()) return false
    if (downloadIdentityKey(title, artist) in downloadedIdentities) return true
    val primary = downloadPrimaryArtist(artist)
    if (primary.isNotBlank() && downloadIdentityKey(title, primary) in downloadedIdentities) return true
    return false
}

/** True only when there is at least one song and every song is downloaded (or local). */
internal fun areAllPlaylistTracksDownloaded(
    tracks: List<PlaylistDownloadCheck>,
    downloadedIdentities: Set<String>,
): Boolean = tracks.isNotEmpty() && tracks.all { check ->
    isTrackDownloadedIn(check.title, check.artist, check.isLocal, downloadedIdentities)
}
