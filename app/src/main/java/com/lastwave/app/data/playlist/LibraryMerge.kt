package com.lastwave.app.data.playlist

import com.lastwave.app.data.ytmusic.YtPlaylistMapping

/** Service badge labels shown on Library cards and used by the Library filter chips. */
const val SERVICE_ONYX = "Onyx"
const val SERVICE_SPOTIFY = "Spotify"
const val SERVICE_YOUTUBE_MUSIC = "YouTube Music"

/**
 * Result of merging Room playlists + YouTube Music account playlists + live Spotify
 * playlists into one consistent Library view.
 */
data class LibraryMergeResult(
    /** Deduplicated Onyx / YouTube Music playlists shown as Saved cards. */
    val playlists: List<SavedPlaylist>,
    /** Service badges for live Spotify cards, e.g. `["Spotify", "Onyx", "YouTube Music"]`. */
    val spotifyLinkedServices: Map<String, List<String>>,
    /** Live Spotify playlists enriched with linked dates/counts. */
    val spotifyPlaylists: List<SpotifyUserPlaylist>,
    /** Service badges for Saved cards, e.g. `["Onyx", "YouTube Music"]` or `["YouTube Music"]`. */
    val savedServices: Map<Long, List<String>>,
    /** Onyx local playlist id -> linked Spotify playlist id (for "Sync to Spotify" / mirror status). */
    val linkedSpotifyByLocalId: Map<Long, String> = emptyMap(),
)

/**
 * Unified three-way cross-service merge across **Onyx Local Room + YouTube Music + Spotify**.
 *
 * - YouTube Music mirrors/duplicates of local playlists fold into the local card, and the
 *   local card is tagged with [SERVICE_YOUTUBE_MUSIC] because it is also on YouTube Music
 *   (via the YT sync mapping, an explicit link, or an account playlist folded into it).
 * - Onyx / YouTube-only copies of a Spotify playlist collapse into the Spotify card, and
 *   that card carries every service the playlist lives on ("Spotify + Onyx", or
 *   "Spotify + Onyx + YouTube Music" when the local list is also mirrored to YouTube Music).
 * - Live Spotify playlists keep their library added-date / track count / linked dates.
 *
 * Pure and synchronous so the ViewModel can run it off the main thread and tests can
 * exercise every matching rule without Android.
 */
fun mergeLibrarySources(
    local: List<SavedPlaylist>,
    remote: List<SavedPlaylist>,
    liveSpotify: List<SpotifyUserPlaylist>,
    isSpotifySyncEnabled: Boolean,
    links: List<PlaylistCrossServiceLink>,
    ytMappings: Map<Long, YtPlaylistMapping> = emptyMap(),
    enrichLiked: (SavedPlaylist) -> SavedPlaylist = { it },
    sort: (List<SavedPlaylist>) -> List<SavedPlaylist> = { it },
): LibraryMergeResult {
    val linkByLocalId = links.mapNotNull { l -> l.localPlaylistId?.let { it to l } }.toMap()
    val linkByYtId = links.mapNotNull { l ->
        l.ytPlaylistId?.let { PlaylistSyncLinkStore.cleanYtId(it) to l }
    }.toMap()
    val linkBySpId = links.mapNotNull { l -> l.spotifyPlaylistId?.let { it to l } }.toMap()

    fun normTitleOf(title: String) = PlaylistSyncLinkStore.normalizePlaylistTitle(title)

    // 1. Deduplicate YouTube remote playlists against local Room playlists (by remoteId,
    //    link, or normalized title) and remember which local card each one folds into.
    val localYtId = local.associate { l ->
        l.id to (
            l.remotePlaylistId?.let { PlaylistSyncLinkStore.cleanYtId(it) }
                ?: linkByLocalId[l.id]?.ytPlaylistId?.let { PlaylistSyncLinkStore.cleanYtId(it) }
            )
    }

    fun localForRemote(remotePl: SavedPlaylist): SavedPlaylist? {
        val cleanRemoteId = remotePl.remotePlaylistId?.let { PlaylistSyncLinkStore.cleanYtId(it) }
        val normTitle = normTitleOf(remotePl.title)
        return local.firstOrNull { l ->
            (cleanRemoteId != null && localYtId[l.id] == cleanRemoteId) ||
                (normTitle.isNotBlank() && normTitleOf(l.title) == normTitle) ||
                l.title.equals(remotePl.title, ignoreCase = true)
        }
    }

    // Local playlists that are also on YouTube Music: mirrored by YtMusicSyncManager
    // (mapping table), matched to an account playlist that was folded into them, or
    // explicitly linked.
    val localOnYt = HashSet<Long>()
    val dedupedRemote = remote.filterNot { r ->
        val match = localForRemote(r)
        if (match != null) {
            localOnYt += match.id
            true
        } else {
            false
        }
    }
    for (l in local) {
        if (localYtId[l.id] != null) localOnYt += l.id
        if (!ytMappings[l.id]?.remotePlaylistId.isNullOrBlank()) localOnYt += l.id
        if (!linkByLocalId[l.id]?.ytPlaylistId.isNullOrBlank()) localOnYt += l.id
    }
    val combined = (local + dedupedRemote).distinctBy { it.id }

    // 2. Deduplicate BOTH local AND YouTube-only copies against live Spotify playlists.
    val spNonLiked = if (isSpotifySyncEnabled) liveSpotify.filter { it.id != "liked" } else emptyList()
    val liveSpById = spNonLiked.associateBy { it.id }
    val liveSpByNormTitle = spNonLiked.mapNotNull { sp ->
        val norm = normTitleOf(sp.name)
        if (norm.isNotBlank()) norm to sp else null
    }.toMap()

    val linkedServices = HashMap<String, MutableList<String>>()
    val earliestDateBySpId = HashMap<String, Long>()
    val maxTrackCountBySpId = HashMap<String, Int>()
    fun noteLinked(spId: String, serviceLabel: String, createdMs: Long?, count: Int?) {
        val list = linkedServices.getOrPut(spId) { mutableListOf(SERVICE_SPOTIFY) }
        if (serviceLabel !in list) list += serviceLabel
        if (createdMs != null && createdMs > 0L) {
            val prev = earliestDateBySpId[spId]
            if (prev == null || createdMs < prev) earliestDateBySpId[spId] = createdMs
        }
        if (count != null && count > 0) {
            val prev = maxTrackCountBySpId[spId] ?: 0
            if (count > prev) maxTrackCountBySpId[spId] = count
        }
    }

    // A Spotify playlist explicitly linked to a YouTube Music playlist is shared with YT.
    for (sp in spNonLiked) {
        if (!linkBySpId[sp.id]?.ytPlaylistId.isNullOrBlank()) {
            noteLinked(sp.id, SERVICE_YOUTUBE_MUSIC, null, null)
        }
    }

    val filtered = combined.filterNot { pl ->
        if (pl.mode == LIKED_SONGS_MODE ||
            pl.mode == LOCAL_SONGS_MODE ||
            pl.mode == DETECTED_SONGS_MODE
        ) {
            return@filterNot false
        }
        if (!isSpotifySyncEnabled || spNonLiked.isEmpty()) return@filterNot false

        val cleanYtId = pl.remotePlaylistId?.let { PlaylistSyncLinkStore.cleanYtId(it) }
        val explicitLink = if (pl.isYouTubeOnly) {
            cleanYtId?.let { linkByYtId[it] }
        } else {
            linkByLocalId[pl.id]
        }
        val linkedSp = explicitLink?.spotifyPlaylistId?.let { liveSpById[it] }
        val normTitle = normTitleOf(pl.title)
        val titleMatchSp = linkedSp ?: (if (normTitle.isNotBlank()) liveSpByNormTitle[normTitle] else null)

        if (titleMatchSp != null) {
            val plCount = pl.remoteTrackCount ?: pl.tracks.size
            val shouldCollapse = linkedSp != null ||
                pl.isYouTubeOnly ||
                pl.mode == "imported" ||
                pl.subtitle.contains("Spotify", ignoreCase = true) ||
                (titleMatchSp.trackCount ?: plCount) >= plCount - 2
            if (shouldCollapse) {
                noteLinked(
                    spId = titleMatchSp.id,
                    serviceLabel = if (pl.isYouTubeOnly) SERVICE_YOUTUBE_MUSIC else SERVICE_ONYX,
                    createdMs = pl.createdAtMillis.takeIf { it > 0L },
                    count = plCount,
                )
                // An Onyx list that is mirrored/linked on YouTube Music makes the
                // merged Spotify card shared across all three services.
                if (!pl.isYouTubeOnly && pl.id in localOnYt) {
                    noteLinked(titleMatchSp.id, SERVICE_YOUTUBE_MUSIC, null, null)
                }
                return@filterNot true
            }
        }
        false
    }.map(enrichLiked)

    // Service badges for every Saved card: Onyx local lists + YouTube-only lists that
    // stayed separate (not folded into a Spotify card).
    val savedServices = HashMap<Long, List<String>>(filtered.size * 2)
    for (pl in filtered) {
        savedServices[pl.id] = when {
            pl.isYouTubeOnly -> listOf(SERVICE_YOUTUBE_MUSIC)
            pl.id in localOnYt -> listOf(SERVICE_ONYX, SERVICE_YOUTUBE_MUSIC)
            else -> listOf(SERVICE_ONYX)
        }
    }

    // Enrich SpotifyUserPlaylist cards with linked dates & fallback counts so cards never show bare "Spotify"
    val enrichedSpotify = liveSpotify.map { sp ->
        if (sp.id == "liked") return@map sp
        val link = linkBySpId[sp.id]
        val bestDate = listOfNotNull(
            sp.createdAtMillis?.takeIf { it > 0L },
            link?.createdAtSpotifyMs?.takeIf { it > 0L },
            earliestDateBySpId[sp.id],
            link?.createdAtLocalMs?.takeIf { it > 0L },
        ).minOrNull()
        val bestCount = sp.trackCount ?: maxTrackCountBySpId[sp.id]
        sp.copy(
            trackCount = bestCount,
            createdAtMillis = bestDate,
        )
    }

    val linkedSpotifyByLocalId = links.mapNotNull { link ->
        val localId = link.localPlaylistId
        val spId = link.spotifyPlaylistId?.takeIf { it.isNotBlank() }
        if (localId != null && spId != null && isSpotifySyncEnabled) localId to spId else null
    }.toMap()

    return LibraryMergeResult(
        playlists = sort(filtered),
        spotifyLinkedServices = linkedServices.mapValues { it.value.toList() },
        spotifyPlaylists = enrichedSpotify,
        savedServices = savedServices,
        linkedSpotifyByLocalId = linkedSpotifyByLocalId,
    )
}

/**
 * Filter-chip predicate for Saved (Onyx / YouTube Music) cards under the library filter
 * identified by [filterName] (`ALL`, `GENERATED`, `YTMUSIC`, `SPOTIFY`, `IMPORTED`,
 * `PINNED`). The caller still hides the duplicate YouTube "Liked Music" card in `ALL`.
 *
 * The YT Music tab lists every playlist *available on* YouTube Music, not only ones
 * imported from it: YouTube-only lists, Onyx lists mirrored to YouTube Music (tagged
 * with [SERVICE_YOUTUBE_MUSIC]), and explicitly linked ones.
 */
fun savedCardMatchesFilter(
    filterName: String,
    mode: String,
    isYouTubeOnly: Boolean,
    isPinned: Boolean,
    services: List<String>,
): Boolean = when (filterName) {
    "ALL" -> true
    "GENERATED" -> mode == "discover" || mode == "generate" || mode == "recommendations" || mode == "mix"
    "YTMUSIC" -> isYouTubeOnly || SERVICE_YOUTUBE_MUSIC in services
    "SPOTIFY" -> SERVICE_SPOTIFY in services && !isYouTubeOnly
    "IMPORTED" -> mode == "imported" || mode == "custom"
    "PINNED" -> isPinned
    else -> true
}

/**
 * Filter-chip predicate for live Spotify cards. Spotify cards already represent every
 * merged "Spotify + Onyx (+ YouTube Music)" playlist, so:
 * - `SPOTIFY` shows all of them (including Liked Songs);
 * - `ALL` hides Liked Songs (it lives inside the unified Onyx Liked Songs card);
 * - `YTMUSIC` shows the shared ones that are also on YouTube Music;
 * - `IMPORTED` shows the ones that also exist as an Onyx playlist;
 * - `GENERATED` shows Spotify's Home / Made-For-You lists;
 * - `PINNED` shows the pinned Liked Songs card.
 */
fun spotifyCardMatchesFilter(
    filterName: String,
    isSpotifyHome: Boolean,
    isSpotifyLiked: Boolean,
    services: List<String>,
): Boolean = when (filterName) {
    "ALL" -> !isSpotifyLiked
    "GENERATED" -> !isSpotifyLiked && isSpotifyHome
    "YTMUSIC" -> !isSpotifyLiked && SERVICE_YOUTUBE_MUSIC in services
    "SPOTIFY" -> true
    "IMPORTED" -> !isSpotifyLiked && SERVICE_ONYX in services
    "PINNED" -> isSpotifyLiked
    else -> false
}
