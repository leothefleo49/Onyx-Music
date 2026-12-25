package com.lastwave.app.data.playlist

import android.content.Context
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.spotify.mirror.SpotifyTrackNormalizer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PlaylistCrossServiceLink(
    val canonicalTitle: String,
    val localPlaylistId: Long? = null,
    val spotifyPlaylistId: String? = null,
    val ytPlaylistId: String? = null,
    val spotifySnapshotId: String? = null,
    val createdAtLocalMs: Long? = null,
    val createdAtSpotifyMs: Long? = null,
    val createdAtYtMs: Long? = null,
    val lastSyncedAtMs: Long = System.currentTimeMillis(),
)

data class TrackOverlapMetrics(
    val sharedCount: Int,
    val minSize: Int,
    val maxSize: Int,
    val jaccard: Double,
    val containment: Double,
)

/**
 * Persistent cross-service playlist identity registry (`Onyx local <-> Spotify <-> YouTube Music`)
 * plus pure matching/deduplication helpers shared by Library display, live sync, and Quick Fix.
 */
@Singleton
class PlaylistSyncLinkStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }
    private val lock = Any()
    private val storeFile: File
        get() = File(context.filesDir, FILE_NAME)

    private val _links = MutableStateFlow<List<PlaylistCrossServiceLink>>(loadFromDisk())
    val links: StateFlow<List<PlaylistCrossServiceLink>> = _links.asStateFlow()

    fun currentLinks(): List<PlaylistCrossServiceLink> = _links.value

    fun upsertLink(link: PlaylistCrossServiceLink) {
        synchronized(lock) {
            val list = _links.value.toMutableList()
            val idx = list.indexOfFirst { existing ->
                (link.localPlaylistId != null && existing.localPlaylistId == link.localPlaylistId) ||
                    (link.spotifyPlaylistId != null && existing.spotifyPlaylistId == link.spotifyPlaylistId) ||
                    (link.ytPlaylistId != null && existing.ytPlaylistId == link.ytPlaylistId)
            }
            val merged = if (idx >= 0) {
                val old = list[idx]
                PlaylistCrossServiceLink(
                    canonicalTitle = link.canonicalTitle.ifBlank { old.canonicalTitle },
                    localPlaylistId = link.localPlaylistId ?: old.localPlaylistId,
                    spotifyPlaylistId = link.spotifyPlaylistId ?: old.spotifyPlaylistId,
                    ytPlaylistId = link.ytPlaylistId ?: old.ytPlaylistId,
                    spotifySnapshotId = link.spotifySnapshotId ?: old.spotifySnapshotId,
                    createdAtLocalMs = link.createdAtLocalMs ?: old.createdAtLocalMs,
                    createdAtSpotifyMs = link.createdAtSpotifyMs ?: old.createdAtSpotifyMs,
                    createdAtYtMs = link.createdAtYtMs ?: old.createdAtYtMs,
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
            } else {
                link
            }
            if (idx >= 0) list[idx] = merged else list += merged
            // Collapse any remaining entries that now collide on the same IDs.
            val collapsed = collapseLinks(list)
            _links.value = collapsed
            persistLocked(collapsed)
        }
    }

    /** Removes the cross-service link that points at [localId] (unlink Spotify mirror etc.). */
    fun removeLinkForLocal(localId: Long) {
        synchronized(lock) {
            val next = _links.value.filterNot { it.localPlaylistId == localId }
            if (next.size != _links.value.size) {
                _links.value = next
                persistLocked(next)
            }
        }
    }

    /** Removes the cross-service link that points at Spotify playlist [spotifyId]. */
    fun removeLinkForSpotify(spotifyId: String) {
        val clean = cleanSpotifyId(spotifyId)
        if (clean.isBlank()) return
        synchronized(lock) {
            val next = _links.value.filterNot { it.spotifyPlaylistId == clean }
            if (next.size != _links.value.size) {
                _links.value = next
                persistLocked(next)
            }
        }
    }

    fun replaceAll(newLinks: List<PlaylistCrossServiceLink>) {
        synchronized(lock) {
            val collapsed = collapseLinks(newLinks)
            _links.value = collapsed
            persistLocked(collapsed)
        }
    }

    fun findByLocalId(localId: Long): PlaylistCrossServiceLink? =
        _links.value.firstOrNull { it.localPlaylistId == localId }

    fun findBySpotifyId(spotifyId: String): PlaylistCrossServiceLink? =
        _links.value.firstOrNull { it.spotifyPlaylistId == cleanSpotifyId(spotifyId) }

    fun findByYtId(ytId: String): PlaylistCrossServiceLink? {
        val clean = cleanYtId(ytId)
        return _links.value.firstOrNull { it.ytPlaylistId?.let(::cleanYtId) == clean }
    }

    private fun collapseLinks(input: List<PlaylistCrossServiceLink>): List<PlaylistCrossServiceLink> {
        val result = mutableListOf<PlaylistCrossServiceLink>()
        for (item in input) {
            val existingIdx = result.indexOfFirst { e ->
                (item.localPlaylistId != null && e.localPlaylistId == item.localPlaylistId) ||
                    (item.spotifyPlaylistId != null && e.spotifyPlaylistId == item.spotifyPlaylistId) ||
                    (item.ytPlaylistId != null && e.ytPlaylistId == item.ytPlaylistId)
            }
            if (existingIdx >= 0) {
                val e = result[existingIdx]
                result[existingIdx] = PlaylistCrossServiceLink(
                    canonicalTitle = item.canonicalTitle.ifBlank { e.canonicalTitle },
                    localPlaylistId = item.localPlaylistId ?: e.localPlaylistId,
                    spotifyPlaylistId = item.spotifyPlaylistId ?: e.spotifyPlaylistId,
                    ytPlaylistId = item.ytPlaylistId ?: e.ytPlaylistId,
                    spotifySnapshotId = item.spotifySnapshotId ?: e.spotifySnapshotId,
                    createdAtLocalMs = item.createdAtLocalMs ?: e.createdAtLocalMs,
                    createdAtSpotifyMs = item.createdAtSpotifyMs ?: e.createdAtSpotifyMs,
                    createdAtYtMs = item.createdAtYtMs ?: e.createdAtYtMs,
                    lastSyncedAtMs = maxOf(item.lastSyncedAtMs, e.lastSyncedAtMs),
                )
            } else {
                result += item
            }
        }
        return result
    }

    private fun loadFromDisk(): List<PlaylistCrossServiceLink> = runCatching {
        val f = storeFile
        if (!f.isFile) return emptyList()
        val raw = f.readText(Charsets.UTF_8)
        if (raw.isBlank()) emptyList() else json.decodeFromString<List<PlaylistCrossServiceLink>>(raw)
    }.getOrDefault(emptyList())

    private fun persistLocked(links: List<PlaylistCrossServiceLink>) {
        runCatching {
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(links), Charsets.UTF_8)
            if (!tmp.renameTo(storeFile)) {
                tmp.copyTo(storeFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val FILE_NAME = "playlist_sync_links_v1.json"
        private val TRAILING_DUP_SUFFIX = Regex("""(?i)(?:\s+\(\d+\)|\s+\d+|\s+-\s*copy|\s*\(copy\)|\s*\[spotify]|\s*\[yt\s*music])+$""")
        private val NON_ALNUM_SPACE = Regex("""[^\p{L}\p{N}\s]+""")
        private val MULTI_SPACE = Regex("""\s+""")

        fun cleanSpotifyId(raw: String): String =
            raw.removePrefix("sp_").removePrefix("sp:").removePrefix("spotify:playlist:").trim()

        fun cleanYtId(raw: String): String =
            raw.removePrefix("VL").trim()

        /**
         * Normalizes a playlist title so `"Workout Mix"`, `"Workout Mix 2"`, `"Workout Mix (Copy)"`,
         * and case/punctuation variants collapse to the same key. Generic fallback titles like
         * `"Playlist"` or `"Spotify Playlist"` return empty string so unrelated generic stubs never
         * falsely merge by name alone (they only match by track-overlap!).
         */
        fun normalizePlaylistTitle(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            val stripped = TRAILING_DUP_SUFFIX.replace(trimmed, "").trim()
            val norm = MULTI_SPACE.replace(
                NON_ALNUM_SPACE.replace(stripped.lowercase(Locale.ROOT), " "),
                " ",
            ).trim()
            // Preserve emoji-only / symbol-only titles (e.g. "🦋") instead of treating them as blank/generic.
            if (norm.isBlank()) return stripped.lowercase(Locale.ROOT)
            if (norm in GENERIC_PLAYLIST_TITLES) return ""
            return norm
        }

        fun isGenericPlaceholderTitle(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return true
            val norm = MULTI_SPACE.replace(
                NON_ALNUM_SPACE.replace(trimmed.lowercase(Locale.ROOT), " "),
                " ",
            ).trim()
            // Emoji-only titles (e.g. "🦋") strip to blank under NON_ALNUM_SPACE but are intentional user titles.
            if (norm.isBlank()) return false
            return norm in GENERIC_PLAYLIST_TITLES
        }

        fun trackIdentityKeys(title: String, artist: String, isrc: String? = null, spotifyId: String? = null, videoId: String? = null): Set<String> {
            val out = HashSet<String>(6)
            isrc?.trim()?.uppercase()?.takeIf { it.length >= 10 }?.let { out += "isrc:$it" }
            spotifyId?.trim()?.takeIf { it.isNotBlank() }?.let { out += "sp:$it" }
            videoId?.trim()?.takeIf { it.isNotBlank() }?.let { out += "vid:$it" }
            for (k in SpotifyTrackNormalizer.canonicalTrackKeys(title, artist)) {
                if (k.isNotBlank()) out += "norm:$k"
            }
            val baseTitle = TextMatch.normalize(TextMatch.baseTitle(title))
            val primaryArtist = SpotifyTrackNormalizer.splitArtists(artist)
                .firstOrNull()?.let(TextMatch::normalize).orEmpty()
            if (baseTitle.isNotBlank() && primaryArtist.isNotBlank()) {
                out += "norm:$baseTitle|$primaryArtist"
            }
            return out
        }

        /**
         * Computes cross-service overlap between two track lists (each track represented by its
         * identity key set from [trackIdentityKeys]). Handles 111 vs 110 mirrors AND truncated
         * 10-track stubs cleanly!
         */
        fun computeTrackOverlap(
            trackKeySetsA: List<Set<String>>,
            trackKeySetsB: List<Set<String>>,
        ): TrackOverlapMetrics {
            if (trackKeySetsA.isEmpty() || trackKeySetsB.isEmpty()) {
                return TrackOverlapMetrics(0, 0, maxOf(trackKeySetsA.size, trackKeySetsB.size), 0.0, 0.0)
            }
            val (smaller, larger) = if (trackKeySetsA.size <= trackKeySetsB.size) {
                trackKeySetsA to trackKeySetsB
            } else {
                trackKeySetsB to trackKeySetsA
            }
            val largerIndex = HashSet<String>(larger.size * 3)
            for (keys in larger) largerIndex.addAll(keys)
            var shared = 0
            for (keys in smaller) {
                if (keys.any { it in largerIndex }) shared++
            }
            val union = (smaller.size + larger.size - shared).coerceAtLeast(1)
            val jaccard = shared.toDouble() / union.toDouble()
            val containment = shared.toDouble() / smaller.size.toDouble()
            return TrackOverlapMetrics(
                sharedCount = shared,
                minSize = smaller.size,
                maxSize = larger.size,
                jaccard = jaccard,
                containment = containment,
            )
        }

        /**
         * Decides whether two playlists represent the same logical playlist across services
         * (e.g., 111-track Spotify original vs 110-track YT Music mirror created earlier by Onyx,
         * OR a 10-track `"Playlist"` stub that is a strict subset of a 48-track Spotify playlist).
         */
        fun areSameLogicalPlaylist(
            titleA: String,
            titleB: String,
            overlap: TrackOverlapMetrics,
        ): Boolean {
            val normA = normalizePlaylistTitle(titleA)
            val normB = normalizePlaylistTitle(titleB)
            val genericA = isGenericPlaceholderTitle(titleA)
            val genericB = isGenericPlaceholderTitle(titleB)
            val sameNormTitle = normA.isNotBlank() && normA == normB

            // 1. Same normalized title + meaningful track overlap (or either side has no cached tracks yet)
            if (sameNormTitle) {
                if (overlap.minSize == 0) return true
                if (overlap.containment >= 0.50 || overlap.jaccard >= 0.40) return true
            }
            // 2. Different real titles / artwork / slight count drift (e.g. 111 vs 110):
            //    require strong symmetric Jaccard similarity (>= 0.65) so a 1,300-track mega-playlist
            //    NEVER swallows smaller themed playlists that share tracks with it!
            if (!genericA && !genericB && overlap.minSize >= 3 && overlap.jaccard >= 0.65) return true
            // 3. Truncated generic "Playlist" stub (e.g. 10 tracks all inside a larger named playlist).
            //    Only match one generic stub against a real named playlist, never two generic stubs blindly.
            if ((genericA != genericB) &&
                overlap.minSize >= 4 && overlap.containment >= 0.80
            ) {
                return true
            }
            return false
        }

        private val GENERIC_PLAYLIST_TITLES = setOf(
            "playlist",
            "spotify playlist",
            "youtube playlist",
            "my playlist",
            "untitled",
            "untitled playlist",
            "new playlist",
        )
    }
}
