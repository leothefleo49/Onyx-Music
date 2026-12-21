package com.lastwave.app.data.playlist

import android.content.Context
import android.os.Build
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.StoredTrack
import com.lastwave.app.data.generate.distinctSongs
import com.lastwave.app.data.generate.isLocalFile
import com.lastwave.app.data.generate.sameSongAs
import com.lastwave.app.data.generate.toGenerated
import com.lastwave.app.data.generate.toStored
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.onyx.OnyxSyncManager
import com.lastwave.app.data.ytmusic.YtLikedSongsSync
import com.lastwave.app.data.local.SettingsPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val TRAILING_RELEASE_SUFFIX_REGEX =
    Regex("(?i)\\s*-\\s*(?:single|ep|remaster(?:ed)?(?:\\s*\\d{2,4})?)\\s*$")
private val HARMLESS_PAREN_SUFFIX_REGEX =
    Regex("(?i)\\s*[(\\[](?:bonus\\s+track|from\\s+[\"“”']?[^)\\]]+[\"“”']?|with\\s+[^)\\]]+)[)\\]]")
private val COMPACT_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]")

/**
 * What the heart state set holds for one liked song: its title|artist key,
 * canonical normalized keys, ISRC, Spotify ID, and YouTube id. Storage treats
 * two tracks as the same song when any identity overlaps, so the heart must too.
 */
private val likedMarkersCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>(2048)
private const val LIKED_MARKERS_CACHE_MAX = 8192

/**
 * Bounded memoization keyed by every field [likedMarkers] reads. Heart-state
 * checks iterate all liked tracks on sync capture, reconciliation, refresh and
 * search personalisation; recomputing base-title/normalisation markers for
 * thousands of unchanged tracks each time burned CPU and GC continuously.
 */
internal fun GeneratedTrack.likedMarkers(): List<String> {
    val cacheKey = "$name\u0000$artist\u0000$url\u0000${spotifyId.orEmpty()}\u0000${isrc.orEmpty()}"
    likedMarkersCache[cacheKey]?.let { return it }
    val computed = computeLikedMarkers()
    if (likedMarkersCache.size >= LIKED_MARKERS_CACHE_MAX) likedMarkersCache.clear()
    likedMarkersCache[cacheKey] = computed
    return computed
}

private fun GeneratedTrack.computeLikedMarkers(): List<String> {
    val normKeys = com.lastwave.app.data.spotify.mirror.SpotifyTrackNormalizer
        .canonicalTrackKeys(name, artist)
        .map { "norm:$it" }
    val baseTitleMarkers = buildList {
        val stripped = com.lastwave.app.data.music.TextMatch.baseTitle(name)
            .replace(HARMLESS_PAREN_SUFFIX_REGEX, " ")
            .replace(TRAILING_RELEASE_SUFFIX_REGEX, " ")
        if (com.lastwave.app.data.music.TextMatch.takes(name) ==
            com.lastwave.app.data.music.TextMatch.takes(stripped)
        ) {
            val baseNorm = com.lastwave.app.data.music.TextMatch.normalize(stripped)
            val rawArtists = com.lastwave.app.data.spotify.mirror.SpotifyTrackNormalizer.splitArtists(artist)
            val artists = rawArtists
                .map(com.lastwave.app.data.music.TextMatch::normalize)
                .filter { it.isNotBlank() }
            if (baseNorm.isNotBlank()) {
                for (a in artists) add("norm:$baseNorm|$a")
                // Also emit punctuation-collapsed & stylized-symbol artist forms so
                // "P!nk" == "Pink", "Ke$ha" == "Kesha", and "AC/DC" == "ACDC".
                val compactBase = COMPACT_ALNUM_REGEX.replace(baseNorm, "")
                if (compactBase.length >= 2) {
                    for (rawArtist in rawArtists) {
                        val lowerArtist = rawArtist.lowercase()
                        val compactArtist = COMPACT_ALNUM_REGEX.replace(lowerArtist, "")
                        if (compactArtist.length >= 2) {
                            add("norm:$compactBase|$compactArtist")
                        }
                        val stylized = lowerArtist
                            .replace('!', 'i')
                            .replace('$', 's')
                            .let { COMPACT_ALNUM_REGEX.replace(it, "") }
                        if (stylized.length >= 2 && stylized != compactArtist) {
                            add("norm:$compactBase|$stylized")
                        }
                    }
                }
            }
        }
    }
    val spMarker = spotifyId?.takeIf { it.isNotBlank() }?.let { "sp:${it.trim()}" }
    val isrcMarker = isrc?.trim()?.uppercase()?.takeIf { it.length >= 10 }?.let { "isrc:$it" }
    return if (isLocalFile()) {
        val normalizedUrl = url.trim().removePrefix("file://")
        buildList {
            normalizedUrl.takeIf { it.isNotBlank() }?.let { add("local:$it") }
            if (key.isNotBlank()) add(key)
            spMarker?.let(::add)
            isrcMarker?.let(::add)
            addAll(normKeys)
            addAll(baseTitleMarkers)
        }
    } else {
        buildList {
            if (key.isNotBlank()) add(key)
            youtubeVideoIdOrNull()?.let { add("vid:$it") }
            spMarker?.let(::add)
            isrcMarker?.let(::add)
            addAll(normKeys)
            addAll(baseTitleMarkers)
        }
    }
}

/** Whether this track is liked according to a heart-state set. */
fun GeneratedTrack.isLikedIn(likedKeys: Set<String>): Boolean =
    likedMarkers().any { it in likedKeys }

/** Owns the built-in local Liked Songs playlist and the player's heart state. */
@Singleton
class LikedSongsManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val playlistRepository: PlaylistRepository,
    private val applicationScope: CoroutineScope,
    private val settingsPreferences: SettingsPreferences,
    private val likeSync: YtLikedSongsSync,
    private val onyxSyncManager: OnyxSyncManager,
) {
    private val mutationMutex get() = likeSync.mutationMutex
    private val json = Json { ignoreUnknownKeys = true }
    private val _likedTrackKeys = MutableStateFlow<Set<String>>(emptySet())
    val likedTrackKeys: StateFlow<Set<String>> = _likedTrackKeys.asStateFlow()
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        applicationScope.launch(Dispatchers.IO) {
            try {
                // Capture the journal's original Liked Songs order BEFORE the
                // like-sync loop can re-capture and overwrite it with a list
                // that Hub sync had alphabetised.
                val journalOrderSnapshot = runCatching { likeSync.localLikedOrderSnapshot() }.getOrDefault(emptyList())
                likeSync.start()
                // watchLocalSync() used to sit here: it collected the (now removed)
                // "Save to Liked Songs" setting forever, so nothing below it ever
                // ran — no startup refresh, no heals, no change listener.
                migrateLocalOnlyLikes()
                bootstrapForInstalledVersion()
                runCatching { restoreLikedOrderIfCanonicalized(journalOrderSnapshot) }
                    .onFailure { android.util.Log.w("LikedSongsManager", "Liked order repair failed", it) }
                refresh()
                // One-time heal for duplicates stacked by older builds (weak
                // key dedup + unlocked YT-liked import). No-op when clean.
                runCatching { dedupe() }
                    .onSuccess { removed ->
                        if (removed > 0) android.util.Log.i("LikedSongsManager", "Healed $removed duplicate liked tracks")
                    }
                // Older builds could bootstrap a second Liked Songs row when
                // a playlist read briefly failed; each duplicate row then
                // mirrored as its own YouTube playlist. Merge them into the
                // one with the most tracks and delete the leftovers — the
                // next sync pass sweeps their remote mirrors as orphans.
                runCatching { collapseDuplicateLikedRows() }
                    .onSuccess { removed ->
                        if (removed > 0) android.util.Log.i("LikedSongsManager", "Collapsed $removed duplicate liked playlists")
                    }
                // Coalesce bursts of playlist edits (bulk imports, like sync,
                // remote merges) into one heart-state refresh. collectLatest
                // cancels an older refresh that is still scanning thousands of
                // markers when a newer change arrives.
                playlistRepository.changes.collectLatest {
                    delay(220)
                    refresh()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                // The built-in playlist is optional launch data. A corrupt
                // legacy database or a vendor filesystem failure must not
                // terminate the process; a later start() may retry it.
                started = false
                android.util.Log.e("LikedSongsManager", "Liked Songs startup disabled", error)
            } catch (error: LinkageError) {
                started = false
                android.util.Log.e("LikedSongsManager", "Liked Songs unsupported on this ROM", error)
            }
        }
    }

    /**
     * Repairs Liked Songs rows that were overwritten with the Hub payload's
     * alphabetical equality order. The YouTube like journal still carries the
     * original order, so rows that are currently alphabetically sorted (and
     * whose journal order is different) are restored to journal order, then
     * uploaded to the Hub once with that order preserved.
     */
    private suspend fun restoreLikedOrderIfCanonicalized(journalSnapshot: List<StoredTrack>) {
        if (journalSnapshot.size < 20) return
        val playlist = playlistRepository.getLikedSongs() ?: return
        val tracks = playlist.tracks
        if (tracks.size < 20) return
        val reordered = reorderedLikedTracksIfCanonicalized(
            current = tracks,
            journalTracks = journalSnapshot.map { it.toGenerated() },
        ) ?: return
        if (playlistRepository.replaceTracksForSync(playlist.id, reordered, expectedTracks = tracks) != null) {
            android.util.Log.i(
                "LikedSongsManager",
                "Restored Liked Songs order from journal (${reordered.size} tracks)",
            )
            onyxSyncManager.requestLikedOrderUpload()
        }
    }

    /** Toggles the saved state, so a stale flow or a rapid second tap cannot invert it. */
    suspend fun toggle(track: GeneratedTrack): Boolean = mutate(track, desired = null)

    /** Artwork double-tap and media ratings must never toggle an already-liked song off. */
    suspend fun like(track: GeneratedTrack): Boolean = setLiked(track, true)

    suspend fun setLiked(track: GeneratedTrack, liked: Boolean): Boolean = mutate(track, liked)

    private val heartLock = Any()
    private var pendingHeartTaps = 0
    private var heartTapGeneration = 0L

    private suspend fun mutate(track: GeneratedTrack, desired: Boolean?): Boolean =
        withContext(NonCancellable + Dispatchers.Default) {
            val markers = track.likedMarkers()
            // Apply O(1) optimistic delta immediately BEFORE waiting on mutationMutex so
            // any UI observing likedTrackKeys reflects the tap in <1ms even while a
            // remote YouTube Music sync holds the lock.
            if (desired != null && markers.isNotEmpty()) {
                synchronized(heartLock) {
                    pendingHeartTaps++
                    heartTapGeneration++
                    val next = HashSet(_likedTrackKeys.value)
                    if (desired) next.addAll(markers) else next.removeAll(markers.toSet())
                    _likedTrackKeys.value = next
                }
            }
            var optimisticIncremented = desired != null && markers.isNotEmpty()
            try {
                mutationMutex.withLock {
                    val account = likeSync.captureLocalChanges()
                    val saved = playlistRepository.getLikedSongs() ?: playlistRepository.ensureLikedSongs()
                    val markerSet = markers.toHashSet()
                    val isCurrentlyPresent = saved.tracks.any { it.sameSongAs(track) || it.isLikedIn(markerSet) }
                    val liked = desired ?: !isCurrentlyPresent
                    synchronized(heartLock) {
                        if (!optimisticIncremented) {
                            pendingHeartTaps++
                            optimisticIncremented = true
                        }
                        heartTapGeneration++
                        val next = HashSet(_likedTrackKeys.value)
                        if (liked) {
                            next.addAll(markers)
                        } else {
                            next.removeAll(markerSet)
                            // Also strip markers of any aliased saved entry being removed.
                            for (existing in saved.tracks) {
                                if (existing.sameSongAs(track) || existing.isLikedIn(markerSet)) {
                                    next.removeAll(existing.likedMarkers().toSet())
                                }
                            }
                        }
                        _likedTrackKeys.value = next
                    }
                    writeLikedPlaylist(track, liked, markerSet)
                    likeSync.recordIntent(track, liked, account, skipCapture = true)
                    liked
                }
            } finally {
                if (optimisticIncremented) {
                    synchronized(heartLock) { pendingHeartTaps-- }
                }
                refresh()
            }
        }

    /**
     * Adds or removes [track] in the Liked Songs playlist as a compare-and-swap.
     *
     * Matches on both [sameSongAs] and [likedMarkers] overlap when removing so
     * unliking a track that matched via cross-service normalization (different
     * videoId / YouTube suffix / ISRC / Spotify ID) never snaps back to red.
     */
    private suspend fun writeLikedPlaylist(
        track: GeneratedTrack,
        liked: Boolean,
        targetMarkers: Set<String> = track.likedMarkers().toHashSet(),
    ) {
        repeat(LIKE_WRITE_ATTEMPTS) {
            val playlist = playlistRepository.getLikedSongs() ?: playlistRepository.ensureLikedSongs()
            val matchesTrack: (GeneratedTrack) -> Boolean = { existing ->
                existing.sameSongAs(track) || (targetMarkers.isNotEmpty() && existing.isLikedIn(targetMarkers))
            }
            val present = playlist.tracks.any(matchesTrack)
            if (liked == present) return
            val updated = if (liked) playlist.tracks + track else playlist.tracks.filterNot(matchesTrack)
            if (playlistRepository.replaceTracksForSync(playlist.id, updated, expectedTracks = playlist.tracks) != null) return
        }
        throw IllegalStateException("Liked Songs kept changing during the write")
    }

    /**
     * One-time move of likes made while the removed "Save to Liked Songs"
     * switch was off. Those were kept in a side record instead of the
     * playlist; they go into Liked Songs and the record is cleared.
     */
    private suspend fun migrateLocalOnlyLikes() {
        val raw = runCatching { settingsPreferences.localOnlyLikedTracks.first() }.getOrDefault("")
        if (raw.isBlank()) return
        val pending = runCatching {
            json.decodeFromString<List<StoredTrack>>(raw).map { it.toGenerated() }
        }.getOrDefault(emptyList())
        if (pending.isNotEmpty() && !mergeTracks(pending)) return
        settingsPreferences.setLocalOnlyLikedTracks("")
        if (pending.isNotEmpty()) {
            android.util.Log.i("LikedSongsManager", "Moved ${pending.size} likes into Liked Songs")
        }
    }

    /**
     * Merges local and external imports such as Spotify into Liked Songs.
     * Runs under the same [mutationMutex] as [toggle]/[like], so a heart-tap
     * racing an import can no longer interleave a stale read-modify-write
     * that resurrects duplicates.
     */
    suspend fun mergeTracks(tracks: List<GeneratedTrack>): Boolean = withContext(Dispatchers.Default) { mutationMutex.withLock {
        if (tracks.isEmpty()) return@withLock true
        // CAS retry: a blind writer (sync reconcile, manual add) may commit
        // between our read and write — re-read and re-merge instead of
        // overwriting their change or duplicating ours.
        repeat(3) {
            val liked = playlistRepository.ensureLikedSongs()
            val merged = (liked.tracks + tracks).distinctSongs()
            if (merged.size == liked.tracks.size) return@withLock true
            if (playlistRepository.replaceTracksForSync(liked.id, merged, liked.tracks) != null) {
                refresh()
                return@withLock true
            }
        }
        false
    } }

    /**
     * One-click "Like all songs": adds every not-yet-liked track to the built-in
     * Liked Songs playlist in a single compare-and-swap write, records YouTube
     * like intents in one journal write (so connected YT Music syncs too), and
     * returns the tracks that were newly liked (empty when all were already liked).
     * Local device files are skipped here; TrackLikeController routes them to
     * LocalOfflineRepository like single likes do.
     */
    suspend fun likeAll(tracks: List<GeneratedTrack>): List<GeneratedTrack> =
        withContext(NonCancellable + Dispatchers.Default) {
            if (tracks.isEmpty()) return@withContext emptyList()
            mutationMutex.withLock {
                val account = likeSync.captureLocalChanges()
                repeat(4) {
                    val saved = playlistRepository.getLikedSongs() ?: playlistRepository.ensureLikedSongs()
                    val existing = saved.tracks
                    // O(n) marker check instead of sameSongAs on every pair.
                    val seenMarkers = HashSet<String>(existing.size * 4 + tracks.size * 4)
                    for (track in existing) seenMarkers.addAll(track.likedMarkers())
                    val candidates = tracks.filterNot { it.isLocalFile() }
                    val newlyLiked = ArrayList<GeneratedTrack>()
                    for (candidate in candidates) {
                        val markers = candidate.likedMarkers()
                        if (markers.any { it in seenMarkers }) continue
                        newlyLiked += candidate
                        seenMarkers.addAll(markers)
                    }
                    if (newlyLiked.isEmpty()) return@withLock emptyList()
                    val merged = (existing + newlyLiked).distinctSongs()
                    if (playlistRepository.replaceTracksForSync(saved.id, merged, expectedTracks = existing) != null) {
                        synchronized(heartLock) {
                            heartTapGeneration++
                            _likedTrackKeys.value = merged.flatMapTo(HashSet()) { it.likedMarkers() }
                        }
                        likeSync.recordIntents(newlyLiked, liked = true, account = account)
                        refresh()
                        return@withLock newlyLiked
                    }
                }
                throw IllegalStateException("Liked Songs kept changing during the bulk like")
            }
        }

    suspend fun mergeYouTubeTracks(tracks: List<GeneratedTrack>): Boolean {
        val merged = likeSync.mergeYouTubeLikes(tracks)
        if (merged) refresh()
        return merged
    }

    /**
     * One-time heal: collapses duplicate `liked`-mode rows into the one with
     * the most tracks, merging every removed row's songs into the keeper and
     * deleting the leftovers. A duplicate row's remote mirror is then swept
     * as an orphan by the next sync pass. Best-effort — never throws.
     *
     * @return number of duplicate playlists collapsed.
     */
    private suspend fun collapseDuplicateLikedRows(): Int = mutationMutex.withLock {
        val liked = try {
            playlistRepository.getAll().filter { it.mode == LIKED_SONGS_MODE }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            android.util.Log.w("LikedSongsManager", "Duplicate liked-row heal skipped", error)
            return@withLock 0
        }
        if (liked.size <= 1) return@withLock 0
        val keeper = liked.maxBy { it.tracks.size }
        val others = liked.filter { it.id != keeper.id }
        val merged = (keeper.tracks + others.flatMap { it.tracks }).distinctSongs()
        playlistRepository.replaceTracksForSync(keeper.id, merged, keeper.tracks)
        others.forEach { duplicate -> playlistRepository.delete(duplicate.id) }
        refresh()
        others.size
    }

    /**
     * One-time heal: collapses pre-existing duplicates (same videoId or same
     * normalized title+artist) keeping the first occurrence. Best-effort —
     * never throws, so startup can safely invoke it.
     *
     * @return number of duplicate entries removed.
     */
    suspend fun dedupe(): Int = mutationMutex.withLock {
        val liked = playlistRepository.getLikedSongs() ?: return@withLock 0
        val healed = liked.tracks.distinctSongs()
        val removed = liked.tracks.size - healed.size
        if (removed <= 0) return@withLock 0
        val written = runCatching {
            playlistRepository.replaceTracksForSync(liked.id, healed, liked.tracks)
        }.getOrNull()
        if (written != null) {
            refresh()
            removed
        } else {
            0
        }
    }

    private suspend fun refresh() {
        // Runs after the mutation already landed: a failed read-back must
        // neither fail the like nor blank the heart state, so keep the last
        // known keys instead.
        val generation = synchronized(heartLock) { heartTapGeneration }
        val keys = run {
            val liked = try {
                playlistRepository.getLikedSongs()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                android.util.Log.w("LikedSongsManager", "Liked Songs refresh failed", error)
                return
            }
            liked?.tracks?.flatMapTo(mutableSetOf()) { it.likedMarkers() }.orEmpty()
        }
        synchronized(heartLock) {
            // A tap that started during this read owns the heart until its own
            // final read-back; publishing this older read would flick it back.
            if (pendingHeartTaps == 0 && heartTapGeneration == generation) {
                _likedTrackKeys.value = keys
            }
        }
    }

    private suspend fun bootstrapForInstalledVersion() {
        val prefs = context.getSharedPreferences(BOOTSTRAP_PREFS, Context.MODE_PRIVATE)
        val versionCode = installedVersionCode()
        if (prefs.getLong(BOOTSTRAPPED_VERSION_KEY, Long.MIN_VALUE) == versionCode) return
        try {
            playlistRepository.ensureLikedSongs()
            prefs.edit().putLong(BOOTSTRAPPED_VERSION_KEY, versionCode).apply()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // Do not mark the version: the next process launch retries safely.
        }
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else info.versionCode.toLong()
    }

    private companion object {
        const val BOOTSTRAP_PREFS = "liked_songs_bootstrap"
        const val BOOTSTRAPPED_VERSION_KEY = "bootstrapped_version_code"
        const val LIKE_WRITE_ATTEMPTS = 4
    }
}

/**
 * Returns the Liked Songs list restored to the like-journal order when [current]
 * was overwritten with the alphabetical equality order (the Hub sync artifact),
 * or null when no repair is needed / safe.
 */
internal fun reorderedLikedTracksIfCanonicalized(
    current: List<GeneratedTrack>,
    journalTracks: List<GeneratedTrack>,
): List<GeneratedTrack>? {
    if (current.size < 20 || journalTracks.size < 20) return null
    val alphabeticalOrder = compareBy<GeneratedTrack>(
        { it.name.trim().lowercase() },
        { it.artist.trim().lowercase() },
    )
    // Only touch a list whose stored order is exactly alphabetical; a
    // user-chosen order is never overwritten.
    if (current.sortedWith(alphabeticalOrder) != current) return null
    if (journalTracks.sortedWith(alphabeticalOrder) == journalTracks) return null
    val markerPositions = HashMap<String, ArrayDeque<Int>>()
    journalTracks.forEachIndexed { index, track ->
        track.likedMarkers().forEach { marker ->
            markerPositions.getOrPut(marker) { ArrayDeque() }.addLast(index)
        }
    }
    val matched = ArrayList<Pair<Int, GeneratedTrack>>(current.size)
    val unmatched = ArrayList<Pair<Int, GeneratedTrack>>()
    current.forEachIndexed { localIndex, track ->
        val journalIndex = track.likedMarkers().firstNotNullOfOrNull { marker ->
            markerPositions[marker]?.removeFirstOrNull()
        }
        if (journalIndex != null) matched += journalIndex to track else unmatched += localIndex to track
    }
    if (matched.size < current.size / 2) return null
    val reordered = matched.sortedBy { it.first }.map { it.second } +
        unmatched.sortedBy { it.first }.map { it.second }
    return reordered.takeIf { it != current }
}
