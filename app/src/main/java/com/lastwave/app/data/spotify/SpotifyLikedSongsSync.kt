package com.lastwave.app.data.spotify

import android.content.Context
import android.util.Log
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.playlist.SpotifyPlaylistImporter
import com.lastwave.app.data.playlist.SpotifyUserPlaylist
import com.lastwave.app.data.spotify.mirror.SpotifyTrackNormalizer
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.ui.feed.FeedPlaylistDetailViewModel
import com.lastwave.app.util.AppVisibility
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "SpotifyLiveSync"
private const val PREFS_NAME = "onyx_spotify_liked_sync_v1"
private const val KEY_ENTRIES = "liked_entries_json"
private const val KEY_LAST_SYNC = "last_sync_ms"
private const val KEY_TOTAL_COUNT = "liked_total_count"
private const val KEY_LAST_FULL_FETCH = "last_full_fetch_ms"
private const val FULL_LIKES_MIN_INTERVAL_MS = 10L * 60_000L

/**
 * Decides whether a non-forced foreground resume must re-paginate every Spotify
 * Liked Song. Comparing the API totalCount directly with cachedEntries.size
 * re-fetched all 76 pages on every resume whenever the parser dropped an
 * unavailable/local item; use the stored API total instead and throttle.
 */
internal fun shouldFullRefreshLikedSongs(
    force: Boolean,
    cachedCount: Int,
    cachedTopId: String?,
    cachedTotalCount: Int,
    headTotalCount: Int?,
    headTopId: String?,
    cacheAgeMs: Long,
    lastFullFetchAtMs: Long,
    nowMs: Long,
    minIntervalMs: Long = FULL_LIKES_MIN_INTERVAL_MS,
): Boolean {
    if (force || cachedCount == 0) return true
    if (nowMs - lastFullFetchAtMs < minIntervalMs) return false
    if (headTotalCount == null) return cacheAgeMs >= STALE_LIKES_FALLBACK_MS
    val topChanged = headTopId != null && cachedTopId != null && headTopId != cachedTopId
    val totalChanged = cachedTotalCount > 0 && headTotalCount != cachedTotalCount
    return topChanged || totalChanged
}
// Spotify's REST API 429s quickly when a large library is re-paginated.
// Writes still happen immediately; background reconciliation is gentler.
private const val FOREGROUND_POLL_MS = 300_000L
private const val RESUME_SYNC_COOLDOWN_MS = 60_000L
private const val STALE_LIKES_FALLBACK_MS = 5L * 60_000L
private const val PARTIAL_LIKES_BACKOFF_MS = 10L * 60_000L
/** Hard caps so one slow Spotify pagination can never hold syncMutex forever. */
private const val LIKED_FETCH_BUDGET_MS = 25_000L
private const val PLAYLIST_FETCH_BUDGET_MS = 15_000L
private const val PLAYLIST_COUNT_HYDRATE_BUDGET_MS = 3_000L
private val SPOTIFY_TRAILING_RELEASE_SUFFIX_REGEX =
    Regex("(?i)\\s*-\\s*(?:single|ep|remaster(?:ed)?(?:\\s*\\d{2,4})?)\\s*$")
private val SPOTIFY_HARMLESS_PAREN_SUFFIX_REGEX =
    Regex("(?i)\\s*[(\\[](?:bonus\\s+track|from\\s+[\"“”']?[^)\\]]+[\"“”']?|with\\s+[^)\\]]+)[)\\]]")
private val SPOTIFY_COMPACT_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]")

@Serializable
private data class CachedSpotifyLike(
    val spotifyId: String? = null,
    val title: String,
    val artist: String,
    val album: String? = null,
    val artworkUrl: String? = null,
    val durationMs: Long? = null,
    val isrc: String? = null,
    val previewUrl: String? = null,
)

/**
 * Live Spotify library & Liked Songs sync manager.
 *
 * Keeps Spotify Liked Songs in its own persisted store (separate from Room
 * `Liked Songs` so [com.lastwave.app.data.ytmusic.YtLikedSongsSync] never
 * deletes Spotify likes during YouTube Music reconciliation), exposes them both
 * as cross-service heart markers AND as playable [GeneratedTrack] items for
 * Onyx's unified Liked Songs playlist, and reacts instantly when returning from
 * Spotify via [AppVisibility.foregroundFlow] plus a 5-minute foreground heartbeat.
 */
@Singleton
class SpotifyLikedSongsSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val spotifyPreferences: SpotifyPreferences,
    private val spotifyPlaylistImporter: SpotifyPlaylistImporter,
    private val spotifyPlaylistWriter: SpotifyPlaylistWriter,
    private val applicationScope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val syncMutex = Mutex()
    @Volatile private var started = false
    @Volatile private var isConnectedCached = false

    private val _likedTrackMarkers = MutableStateFlow<Set<String>>(emptySet())
    val likedTrackMarkers: StateFlow<Set<String>> = _likedTrackMarkers.asStateFlow()

    private val _likedTracks = MutableStateFlow<List<GeneratedTrack>>(emptyList())
    val likedTracks: StateFlow<List<GeneratedTrack>> = _likedTracks.asStateFlow()

    private val _likedCount = MutableStateFlow(0)
    val likedCount: StateFlow<Int> = _likedCount.asStateFlow()

    private val _livePlaylists = MutableStateFlow<List<SpotifyUserPlaylist>>(emptyList())
    val livePlaylists: StateFlow<List<SpotifyUserPlaylist>> = _livePlaylists.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _lastSyncedAtMs = MutableStateFlow(0L)
    val lastSyncedAtMs: StateFlow<Long> = _lastSyncedAtMs.asStateFlow()

    private val entriesLock = Any()
    private var cachedEntries: MutableList<CachedSpotifyLike> = mutableListOf()
    @Volatile private var cachedTotalCount: Int = 0
    @Volatile private var lastFullLikesFetchAtMs: Long = 0L
    private var spotifyIdByNormKey: MutableMap<String, String> = mutableMapOf()
    /** Per-entry marker lists cached by title/artist/id so rebuildMarkers only
     *  computes the one entry that changed instead of re-normalising hundreds. */
    private val entryMarkersCache = java.util.concurrent.ConcurrentHashMap<String, CachedEntryMarkers>(1024)
    private class CachedEntryMarkers(
        val markers: List<String>,
        val normKeys: List<String>,
        val baseIdMarkers: List<String>,
    )

    private fun entryMarkers(entry: CachedSpotifyLike): CachedEntryMarkers {
        val key = "${entry.title}\u0000${entry.artist}\u0000${entry.spotifyId.orEmpty()}\u0000${entry.isrc.orEmpty()}"
        entryMarkersCache[key]?.let { return it }
        val gen = GeneratedTrack(
            name = entry.title,
            artist = entry.artist,
            artworkUrl = entry.artworkUrl,
            url = "",
            album = entry.album,
            durationMs = entry.durationMs,
            isrc = entry.isrc,
            spotifyId = entry.spotifyId,
            previewUrl = entry.previewUrl,
        )
        val markers = ArrayList<String>(10)
        if (gen.key.isNotBlank()) markers += gen.key
        val sid = entry.spotifyId?.trim()?.takeIf { it.isNotBlank() }
        if (sid != null) markers += "sp:$sid"
        entry.isrc?.trim()?.uppercase()?.takeIf { it.length >= 10 }?.let { isrc -> markers += "isrc:$isrc" }
        val normKeys = SpotifyTrackNormalizer.canonicalTrackKeys(entry.title, entry.artist)
        for (norm in normKeys) markers += "norm:$norm"
        val baseIdMarkers = ArrayList<String>(4)
        val strippedTitle = com.lastwave.app.data.music.TextMatch.baseTitle(entry.title)
            .replace(SPOTIFY_HARMLESS_PAREN_SUFFIX_REGEX, " ")
            .replace(SPOTIFY_TRAILING_RELEASE_SUFFIX_REGEX, " ")
        if (com.lastwave.app.data.music.TextMatch.takes(entry.title) ==
            com.lastwave.app.data.music.TextMatch.takes(strippedTitle)
        ) {
            val baseNorm = com.lastwave.app.data.music.TextMatch.normalize(strippedTitle)
            val rawArtists = SpotifyTrackNormalizer.splitArtists(entry.artist)
            val artists = rawArtists
                .map(com.lastwave.app.data.music.TextMatch::normalize)
                .filter { it.isNotBlank() }
            if (baseNorm.isNotBlank()) {
                for (a in artists) {
                    val markerKey = "$baseNorm|$a"
                    markers += "norm:$markerKey"
                    baseIdMarkers += markerKey
                }
                val compactBase = SPOTIFY_COMPACT_ALNUM_REGEX.replace(baseNorm, "")
                if (compactBase.length >= 2) {
                    for (rawArtist in rawArtists) {
                        val lowerArtist = rawArtist.lowercase()
                        val compactArtist = SPOTIFY_COMPACT_ALNUM_REGEX.replace(lowerArtist, "")
                        if (compactArtist.length >= 2) markers += "norm:$compactBase|$compactArtist"
                        val stylized = lowerArtist
                            .replace('!', 'i')
                            .replace('$', 's')
                            .let { SPOTIFY_COMPACT_ALNUM_REGEX.replace(it, "") }
                        if (stylized.length >= 2 && stylized != compactArtist) {
                            markers += "norm:$compactBase|$stylized"
                        }
                    }
                }
            }
        }
        val computed = CachedEntryMarkers(markers, normKeys.toList(), baseIdMarkers)
        if (entryMarkersCache.size >= 8192) entryMarkersCache.clear()
        entryMarkersCache[key] = computed
        return computed
    }
    @Volatile private var partialLikesBackoffUntilMs: Long = 0L
    @Volatile private var playlistAddedSyncJob: Job? = null

    @Synchronized
    fun start() {
        if (started) return
        started = true
        loadPersistedCache()

        // 1. Sync politely when Spotify connects (use head check if cached likes already exist
        // so cold starts don't hammer 60 sequential pages into HTTP 429 rate-limit lockouts!).
        applicationScope.launch(Dispatchers.IO) {
            spotifyPreferences.isConnected.distinctUntilChanged().collect { connected ->
                isConnectedCached = connected
                if (connected) {
                    val hasCache = synchronized(entriesLock) { cachedEntries.isNotEmpty() }
                    syncNow(force = !hasCache)
                } else {
                    clearAll()
                }
            }
        }

        // 2. Instant resume sync whenever the user actually brings Onyx back on screen
        // (resumed, interactive activity ? not a lock-screen/broadcast process start).
        applicationScope.launch(Dispatchers.IO) {
            AppVisibility.foregroundFlow.collect { foreground ->
                if (!foreground || !isConnectedCached) return@collect
                val elapsed = System.currentTimeMillis() - _lastSyncedAtMs.value
                if (elapsed >= RESUME_SYNC_COOLDOWN_MS) {
                    runCatching { syncNow(force = false) }
                }
            }
        }

        // 3. Polite foreground heartbeat (every 5 min while Onyx is on screen)
        applicationScope.launch(Dispatchers.IO) {
            while (true) {
                delay(FOREGROUND_POLL_MS)
                if (!AppVisibility.isForeground || !isConnectedCached) continue
                val elapsed = System.currentTimeMillis() - _lastSyncedAtMs.value
                if (elapsed >= FOREGROUND_POLL_MS - 5_000L) {
                    runCatching { syncNow(force = false) }
                }
            }
        }
    }

    /**
     * Syncs Spotify Liked Songs and user playlists.
     *
     * When [force] is false (background/resume sync), performs a single-call `limit=1` head check
     * on Liked Songs and only paginates all pages if the total count or newest liked track changed,
     * eliminating Spotify HTTP 429 rate-limit storms while staying live when songs are added.
     *
     * [force] refreshes the user's playlist list (the part Library shows) and re-checks the
     * Liked Songs head; it no longer re-paginates thousands of liked songs — pass
     * [forceLikes] for that (restore/quick-fix paths). Re-paginating ~70 liked pages on every
     * pull-to-refresh took longer than the Library refresh timeout, so playlists were never
     * refreshed at all and the spinner ran for the whole timeout.
     */
    suspend fun syncNow(force: Boolean = true, forceLikes: Boolean = false) {
        // Never paginate Spotify while the process is only running for a broadcast, a
        // package-update notification, or a lock-screen launch. Onyx fetches the live
        // library as soon as an interactive screen resumes.
        if (!AppVisibility.isForeground) return
        if (!spotifyPreferences.isConnected.first()) return
        if (spotifyPlaylistImporter.isRateLimited()) return
        syncMutex.withLock {
            if (!AppVisibility.isForeground) return@withLock
            if (spotifyPlaylistImporter.isRateLimited()) return@withLock
            _isSyncing.value = true
            try {
                if (force) spotifyPlaylistImporter.invalidateCache()

                // 1. Sync Spotify Liked Songs -> heart markers & unified Liked Songs tracks
                val nowForCheck = System.currentTimeMillis()
                val (cachedCount, cachedTopId) = synchronized(entriesLock) {
                    cachedEntries.size to cachedEntries.firstOrNull()?.spotifyId
                }
                val cacheAgeMs = nowForCheck - _lastSyncedAtMs.value
                val inPartialBackoff = !force && nowForCheck < partialLikesBackoffUntilMs
                val needsFullLikesFetch = if (inPartialBackoff) {
                    false
                } else if (forceLikes || cachedCount == 0) {
                    true
                } else {
                    val head = runCatching { spotifyPlaylistImporter.fetchLikedSongsHeadSnapshot() }.getOrNull()
                    shouldFullRefreshLikedSongs(
                        force = false,
                        cachedCount = cachedCount,
                        cachedTopId = cachedTopId,
                        cachedTotalCount = cachedTotalCount,
                        headTotalCount = head?.totalCount,
                        headTopId = head?.topTrackId,
                        cacheAgeMs = cacheAgeMs,
                        lastFullFetchAtMs = lastFullLikesFetchAtMs,
                        nowMs = nowForCheck,
                    )
                }
                if (needsFullLikesFetch) lastFullLikesFetchAtMs = nowForCheck

                if (needsFullLikesFetch && !spotifyPlaylistImporter.isRateLimited()) {
                    runCatching {
                        // Bounded: a stalled Spotify pagination must never hold
                        // syncMutex (and with it pull-to-refresh) for minutes.
                        kotlinx.coroutines.withTimeoutOrNull(LIKED_FETCH_BUDGET_MS) {
                            spotifyPlaylistImporter.fetchLikedSongsWithStatus(
                                forceRefresh = true,
                                cancelWhenBackgrounded = true,
                            )
                        }
                    }
                        .onSuccess { fetchResult ->
                            if (fetchResult == null) {
                                Log.w(TAG, "Spotify Liked Songs live sync timed out after ${LIKED_FETCH_BUDGET_MS}ms — keeping cached likes")
                                lastFullLikesFetchAtMs = 0L
                                return@onSuccess
                            }
                            if (fetchResult.abortedByBackground) {
                                // Leaving Onyx mid-pagination is not a partial/rate-limit
                                // failure: keep the existing cache untouched and let the next
                                // foreground resume start cleanly without backoff.
                                lastFullLikesFetchAtMs = 0L
                                Log.i(TAG, "Spotify Liked Songs live sync paused while backgrounded")
                                return@onSuccess
                            }
                            val entries = fetchResult.entries
                            if (entries.isNotEmpty()) {
                                val prevSize = _likedCount.value
                                val incoming = entries.map {
                                    CachedSpotifyLike(
                                        spotifyId = it.spotifyId,
                                        title = it.title,
                                        artist = it.artist,
                                        album = it.album,
                                        artworkUrl = it.artworkUrl,
                                        durationMs = it.durationMs,
                                        isrc = it.isrc,
                                        previewUrl = it.previewUrl,
                                    )
                                }
                                synchronized(entriesLock) {
                                    if (fetchResult.isComplete) {
                                        partialLikesBackoffUntilMs = 0L
                                        cachedEntries = incoming.toMutableList()
                                        if (fetchResult.totalCount > 0) cachedTotalCount = fetchResult.totalCount
                                    } else {
                                        // Partial fetch (e.g. HTTP 429 mid-pagination) must NEVER
                                        // wipe older cached Spotify likes — merge additively instead
                                        // and back off full pagination so we don't spin in a 429 loop.
                                        partialLikesBackoffUntilMs = System.currentTimeMillis() + PARTIAL_LIKES_BACKOFF_MS
                                        val incomingIds = incoming.mapNotNullTo(HashSet()) { it.spotifyId }
                                        val incomingKeys = incoming.mapTo(HashSet()) {
                                            SpotifyTrackNormalizer.canonicalTrackKey(it.title, it.artist)
                                        }
                                        val preservedTail = cachedEntries.filter { old ->
                                            (old.spotifyId == null || old.spotifyId !in incomingIds) &&
                                                SpotifyTrackNormalizer.canonicalTrackKey(old.title, old.artist) !in incomingKeys
                                        }
                                        cachedEntries = (incoming + preservedTail).toMutableList()
                                    }
                                }
                                rebuildMarkersAndPersist()
                                if (_likedCount.value != prevSize) {
                                    FeedPlaylistDetailViewModel.invalidateCache("sp_liked")
                                }
                                Log.i(TAG, "Live-synced ${entries.size} Spotify Liked Songs (complete=${fetchResult.isComplete})")
                            } else if (fetchResult.isComplete && cachedCount > 0) {
                                synchronized(entriesLock) { cachedEntries.clear() }
                                if (fetchResult.totalCount > 0) cachedTotalCount = fetchResult.totalCount
                                rebuildMarkersAndPersist()
                                FeedPlaylistDetailViewModel.invalidateCache("sp_liked")
                            }
                        }
                        .onFailure { err ->
                            if (err is CancellationException) throw err
                            Log.w(TAG, "Spotify Liked Songs live sync skipped: ${err.message}")
                        }
                }

                // 2. Sync Spotify User Playlists -> live Library list & invalidate changed detail caches.
                // Never hydrate per-playlist track counts here: libraryV3 omits them and resolving
                // 40 counts via separate Pathfinder reads on every foreground resume flooded the
                // network and stalled startup. Counts come from the 1-2 call Web API enrichment
                // when available, or are hydrated lazily (persisted in-memory) from Library.
                if (AppVisibility.isForeground && !spotifyPlaylistImporter.isRateLimited()) {
                    runCatching {
                        kotlinx.coroutines.withTimeoutOrNull(PLAYLIST_FETCH_BUDGET_MS) {
                            refreshPlaylists(force = force, hydrateCounts = true)
                        }
                    }
                        .onSuccess { playlists ->
                            if (playlists == null) {
                                Log.w(TAG, "Spotify playlists live sync timed out after ${PLAYLIST_FETCH_BUDGET_MS}ms — keeping cached playlists")
                            }
                        }
                        .onFailure { err ->
                            if (err is CancellationException) throw err
                            Log.w(TAG, "Spotify playlists live sync skipped: ${err.message}")
                        }
                }

                if (AppVisibility.isForeground) {
                    val now = System.currentTimeMillis()
                    _lastSyncedAtMs.value = now
                    prefs.edit().putLong(KEY_LAST_SYNC, now).apply()
                }
            } finally {
                _isSyncing.value = false
            }
        }
    }

    /**
     * Refreshes the live Spotify playlist list and publishes it to [livePlaylists].
     *
     * Single-flight inside [SpotifyPlaylistImporter]: concurrent callers (Library
     * refresh, live sync, foreground resume) share one libraryV3 + home fetch. The
     * base list is published as soon as it arrives; missing track counts are then
     * hydrated in a bounded second pass and republished when they arrive. Returns the
     * freshest known list — never an empty list over a list we already had.
     */
    suspend fun refreshPlaylists(force: Boolean = false, hydrateCounts: Boolean = true): List<SpotifyUserPlaylist> {
        if (!spotifyPreferences.isConnected.first()) return _livePlaylists.value
        val fetched = try {
            spotifyPlaylistImporter.fetchUserPlaylists(
                forceRefresh = force,
                resolveMissingCounts = false,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Spotify playlist refresh failed: ${e.message}")
            emptyList()
        }
        if (fetched.isEmpty()) return _livePlaylists.value
        publishLivePlaylists(fetched)
        if (hydrateCounts) {
            val hydrated = try {
                kotlinx.coroutines.withTimeoutOrNull(PLAYLIST_COUNT_HYDRATE_BUDGET_MS) {
                    spotifyPlaylistImporter.hydrateMissingTrackCounts(fetched)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (!hydrated.isNullOrEmpty()) publishLivePlaylists(hydrated)
        }
        return _livePlaylists.value
    }

    private fun publishLivePlaylists(playlists: List<SpotifyUserPlaylist>) {
        if (playlists.isEmpty() && _livePlaylists.value.isNotEmpty()) return
        val previousById = _livePlaylists.value.associateBy { it.id }
        for (pl in playlists) {
            val prev = previousById[pl.id] ?: continue
            val contentChanged = prev.snapshotId != pl.snapshotId || prev.name != pl.name
            if (contentChanged || prev.trackCount != pl.trackCount) {
                // Detail cache keyed by the playlist is stale; only a content change
                // (snapshot/name) invalidates the importer's own playlist caches so a
                // count-only hydration pass doesn't throw away the freshly cached list.
                if (contentChanged) spotifyPlaylistImporter.invalidateCache(pl.id)
                FeedPlaylistDetailViewModel.invalidateCache("sp_${pl.id}")
            }
        }
        _livePlaylists.value = playlists
    }

    /**
     * Optimistically increments a Spotify playlist's live track count right after
     * Onyx adds a track to it, invalidates its detail cache, and triggers a fresh sync.
     */
    fun onPlaylistTrackAdded(playlistId: String) {
        val cleanId = playlistId.removePrefix("sp_").removePrefix("sp:").removePrefix("spotify:playlist:")
        if (cleanId.isBlank()) return
        spotifyPlaylistImporter.invalidateCache(cleanId)
        FeedPlaylistDetailViewModel.invalidateCache("sp_$cleanId")
        _livePlaylists.value = _livePlaylists.value.map { pl ->
            if (pl.id == cleanId) pl.copy(trackCount = (pl.trackCount ?: 0) + 1) else pl
        }
        // Adding to several playlists used to schedule one forced Spotify sync
        // per playlist. Those syncs overlapped, consumed the same rate limit as
        // the writes, and later adds failed. Keep one trailing sync.
        playlistAddedSyncJob?.cancel()
        playlistAddedSyncJob = applicationScope.launch(Dispatchers.IO) {
            delay(1_800L)
            runCatching { syncNow(force = true) }
        }
    }

    /**
     * Called when the user hearts or unhearts a track in Onyx.
     * Runs strictly off the Main thread so tapping Like is 100% lag-free: updates
     * local Spotify liked state, resolves a Spotify ID if missing, and pushes the
     * two-way Pathfinder/Web API mutation in the background.
     */
    fun onLocalLikeChanged(track: PlayableTrack, liked: Boolean) {
        if (!isConnectedCached) return
        applicationScope.launch(Dispatchers.IO) {
            val normKeys = SpotifyTrackNormalizer.canonicalTrackKeys(track.title, track.artist)
            val primaryNorm = SpotifyTrackNormalizer.canonicalTrackKey(track.title, track.artist)
            val targetIsrc = track.isrc?.trim()?.uppercase()?.takeIf { it.length >= 10 }
            if (primaryNorm.isBlank() && normKeys.isEmpty() && targetIsrc == null && track.spotifyId.isNullOrBlank()) {
                return@launch
            }

            var knownSpotifyId: String? = track.spotifyId?.takeIf { it.isNotBlank() }
            synchronized(entriesLock) {
                if (knownSpotifyId == null) {
                    knownSpotifyId = normKeys.firstNotNullOfOrNull { spotifyIdByNormKey[it] }
                        ?: spotifyIdByNormKey[primaryNorm]
                }
                if (liked) {
                    val exists = cachedEntries.any { existing ->
                        val existingKeys = SpotifyTrackNormalizer.canonicalTrackKeys(existing.title, existing.artist)
                        (knownSpotifyId != null && existing.spotifyId == knownSpotifyId) ||
                            (targetIsrc != null && existing.isrc?.trim()?.uppercase() == targetIsrc) ||
                            existingKeys.any { it in normKeys }
                    }
                    if (!exists) {
                        cachedEntries.add(
                            0,
                            CachedSpotifyLike(
                                spotifyId = knownSpotifyId,
                                title = track.title,
                                artist = track.artist,
                                album = track.album,
                                artworkUrl = track.artworkUrl,
                                durationMs = track.durationMs,
                                isrc = track.isrc,
                                previewUrl = track.previewUrl,
                            ),
                        )
                    }
                } else {
                    cachedEntries.removeAll { existing ->
                        val existingKeys = SpotifyTrackNormalizer.canonicalTrackKeys(existing.title, existing.artist)
                        (knownSpotifyId != null && existing.spotifyId == knownSpotifyId) ||
                            (targetIsrc != null && existing.isrc?.trim()?.uppercase() == targetIsrc) ||
                            existingKeys.any { it in normKeys }
                    }
                }
            }
            rebuildMarkersAndPersist()
            FeedPlaylistDetailViewModel.invalidateCache("sp_liked")

            val idToPush = knownSpotifyId
                ?: spotifyPlaylistWriter.resolveSpotifyTrackUri(track)?.removePrefix("spotify:track:")
            if (!idToPush.isNullOrBlank()) {
                if (liked && knownSpotifyId == null) {
                    synchronized(entriesLock) {
                        val idx = cachedEntries.indexOfFirst {
                            SpotifyTrackNormalizer.canonicalTrackKey(it.title, it.artist) == primaryNorm
                        }
                        if (idx >= 0) {
                            cachedEntries[idx] = cachedEntries[idx].copy(spotifyId = idToPush)
                        }
                    }
                    rebuildMarkersAndPersist()
                }
                runCatching { spotifyPlaylistWriter.setTrackLiked(idToPush, liked) }
            }
        }
    }

    fun onLocalLikeChanged(title: String, artist: String, liked: Boolean) {
        onLocalLikeChanged(PlayableTrack(title = title, artist = artist), liked)
    }

    private fun loadPersistedCache() {
        runCatching {
            val raw = prefs.getString(KEY_ENTRIES, null).orEmpty()
            _lastSyncedAtMs.value = prefs.getLong(KEY_LAST_SYNC, 0L)
            cachedTotalCount = prefs.getInt(KEY_TOTAL_COUNT, 0)
            lastFullLikesFetchAtMs = prefs.getLong(KEY_LAST_FULL_FETCH, 0L)
            if (raw.isNotBlank()) {
                val decoded = json.decodeFromString<List<CachedSpotifyLike>>(raw)
                synchronized(entriesLock) {
                    cachedEntries = decoded.toMutableList()
                }
                rebuildMarkers()
            }
        }
    }

    private fun rebuildMarkersAndPersist() {
        rebuildMarkers()
        runCatching {
            val snapshot = synchronized(entriesLock) { cachedEntries.toList() }
            prefs.edit()
                .putString(KEY_ENTRIES, json.encodeToString(snapshot))
                .putInt(KEY_TOTAL_COUNT, cachedTotalCount)
                .putLong(KEY_LAST_FULL_FETCH, lastFullLikesFetchAtMs)
                .apply()
        }
    }

    private fun rebuildMarkers() {
        val snapshot = synchronized(entriesLock) { cachedEntries.toList() }
        val markers = HashSet<String>(snapshot.size * 3)
        val idMap = HashMap<String, String>(snapshot.size * 2)
        val tracks = ArrayList<GeneratedTrack>(snapshot.size)
        for (entry in snapshot) {
            val gen = GeneratedTrack(
                name = entry.title,
                artist = entry.artist,
                artworkUrl = entry.artworkUrl,
                url = "",
                album = entry.album,
                durationMs = entry.durationMs,
                isrc = entry.isrc,
                spotifyId = entry.spotifyId,
                previewUrl = entry.previewUrl,
            )
            tracks += gen
            val cached = entryMarkers(entry)
            markers.addAll(cached.markers)
            val sid = entry.spotifyId?.trim()?.takeIf { it.isNotBlank() }
            if (sid != null) {
                for (norm in cached.normKeys) idMap[norm] = sid
                for (markerKey in cached.baseIdMarkers) idMap.putIfAbsent(markerKey, sid)
            }
        }
        synchronized(entriesLock) {
            spotifyIdByNormKey = idMap
        }
        _likedTrackMarkers.value = markers
        _likedTracks.value = tracks
        _likedCount.value = snapshot.size
    }

    private fun clearAll() {
        synchronized(entriesLock) {
            cachedEntries.clear()
            spotifyIdByNormKey.clear()
        }
        _likedTrackMarkers.value = emptySet()
        _likedTracks.value = emptyList()
        _likedCount.value = 0
        _livePlaylists.value = emptyList()
        _lastSyncedAtMs.value = 0L
        cachedTotalCount = 0
        lastFullLikesFetchAtMs = 0L
        prefs.edit().clear().apply()
    }
}
