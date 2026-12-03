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
private const val FOREGROUND_POLL_MS = 180_000L
private const val RESUME_SYNC_COOLDOWN_MS = 15_000L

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
 * Spotify via [AppVisibility.visibilityFlow] plus a 20s foreground heartbeat.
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
    private var spotifyIdByNormKey: MutableMap<String, String> = mutableMapOf()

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

        // 2. Instant resume sync whenever user switches back to Onyx from Spotify (lightweight head check)
        applicationScope.launch(Dispatchers.IO) {
            AppVisibility.visibilityFlow.collect { visible ->
                if (!visible || !isConnectedCached) return@collect
                val elapsed = System.currentTimeMillis() - _lastSyncedAtMs.value
                if (elapsed >= RESUME_SYNC_COOLDOWN_MS) {
                    runCatching { syncNow(force = false) }
                }
            }
        }

        // 3. Polite foreground heartbeat (every 3 min while Onyx is on screen)
        applicationScope.launch(Dispatchers.IO) {
            while (true) {
                delay(FOREGROUND_POLL_MS)
                if (!AppVisibility.isVisible || !isConnectedCached) continue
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
     */
    suspend fun syncNow(force: Boolean = true) {
        if (!spotifyPreferences.isConnected.first()) return
        if (spotifyPlaylistImporter.isRateLimited()) return
        syncMutex.withLock {
            if (spotifyPlaylistImporter.isRateLimited()) return@withLock
            _isSyncing.value = true
            try {
                if (force) spotifyPlaylistImporter.invalidateCache()

                // 1. Sync Spotify Liked Songs -> heart markers & unified Liked Songs tracks
                val (cachedCount, cachedTopId) = synchronized(entriesLock) {
                    cachedEntries.size to cachedEntries.firstOrNull()?.spotifyId
                }
                val needsFullLikesFetch = if (force || cachedCount == 0) {
                    true
                } else {
                    val head = runCatching { spotifyPlaylistImporter.fetchLikedSongsHeadSnapshot() }.getOrNull()
                    if (head == null) {
                        false // Skip full pagination when rate-limited or offline
                    } else {
                        head.totalCount != cachedCount ||
                            (head.topTrackId != null && head.topTrackId != cachedTopId)
                    }
                }

                if (needsFullLikesFetch && !spotifyPlaylistImporter.isRateLimited()) {
                    runCatching { spotifyPlaylistImporter.fetchLikedSongsWithIds(forceRefresh = true) }
                        .onSuccess { entries ->
                            if (entries.isNotEmpty()) {
                                val prevSize = _likedCount.value
                                val persisted = entries.map {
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
                                    cachedEntries = persisted.toMutableList()
                                }
                                rebuildMarkersAndPersist()
                                if (entries.size != prevSize) {
                                    FeedPlaylistDetailViewModel.invalidateCache("sp_liked")
                                }
                                Log.i(TAG, "Live-synced ${entries.size} Spotify Liked Songs")
                            }
                        }
                        .onFailure { err ->
                            if (err is CancellationException) throw err
                            Log.w(TAG, "Spotify Liked Songs live sync skipped: ${err.message}")
                        }
                }

                // 2. Sync Spotify User Playlists -> live Library list & invalidate changed detail caches
                if (!spotifyPlaylistImporter.isRateLimited()) {
                    runCatching {
                        spotifyPlaylistImporter.fetchUserPlaylists(
                            forceRefresh = true,
                            resolveMissingCounts = force || _livePlaylists.value.isEmpty(),
                        )
                    }
                        .onSuccess { playlists ->
                            if (playlists.isNotEmpty() || _livePlaylists.value.isEmpty()) {
                                val previousById = _livePlaylists.value.associateBy { it.id }
                                for (pl in playlists) {
                                    val prev = previousById[pl.id]
                                    if (prev == null || prev.trackCount != pl.trackCount || prev.name != pl.name) {
                                        spotifyPlaylistImporter.invalidateCache(pl.id)
                                        FeedPlaylistDetailViewModel.invalidateCache("sp_${pl.id}")
                                    }
                                }
                                _livePlaylists.value = playlists
                            }
                        }
                        .onFailure { err ->
                            if (err is CancellationException) throw err
                            Log.w(TAG, "Spotify playlists live sync skipped: ${err.message}")
                        }
                }

                val now = System.currentTimeMillis()
                _lastSyncedAtMs.value = now
                prefs.edit().putLong(KEY_LAST_SYNC, now).apply()
            } finally {
                _isSyncing.value = false
            }
        }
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
        applicationScope.launch(Dispatchers.IO) {
            delay(800L)
            runCatching { syncNow(force = true) }
        }
    }

    /**
     * Called when the user hearts or unhearts a track in Onyx.
     * Updates local Spotify liked state immediately, resolves a Spotify ID via
     * [SpotifyPlaylistWriter] if missing, and pushes two-way Pathfinder/Web API mutation.
     */
    fun onLocalLikeChanged(track: PlayableTrack, liked: Boolean) {
        if (!isConnectedCached) return
        val normKeys = SpotifyTrackNormalizer.canonicalTrackKeys(track.title, track.artist)
        val primaryNorm = SpotifyTrackNormalizer.canonicalTrackKey(track.title, track.artist)
        if (primaryNorm.isBlank() && normKeys.isEmpty()) return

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
                        existingKeys.any { it in normKeys }
                }
            }
        }
        rebuildMarkersAndPersist()
        FeedPlaylistDetailViewModel.invalidateCache("sp_liked")

        applicationScope.launch(Dispatchers.IO) {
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
            prefs.edit().putString(KEY_ENTRIES, json.encodeToString(snapshot)).apply()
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
            if (gen.key.isNotBlank()) markers += gen.key
            if (!entry.spotifyId.isNullOrBlank()) {
                markers += "sp:${entry.spotifyId}"
            }
            val normKeys = SpotifyTrackNormalizer.canonicalTrackKeys(entry.title, entry.artist)
            for (norm in normKeys) {
                markers += "norm:$norm"
                if (!entry.spotifyId.isNullOrBlank()) {
                    idMap[norm] = entry.spotifyId
                }
            }
            val strippedTitle = com.lastwave.app.data.music.TextMatch.baseTitle(entry.title)
                .replace(Regex("(?i)\\s*-\\s*(?:single|ep|remaster(?:ed)?(?:\\s*\\d{2,4})?)\\s*$"), " ")
            if (com.lastwave.app.data.music.TextMatch.takes(entry.title) ==
                com.lastwave.app.data.music.TextMatch.takes(strippedTitle)
            ) {
                val baseNorm = com.lastwave.app.data.music.TextMatch.normalize(strippedTitle)
                val artists = SpotifyTrackNormalizer.splitArtists(entry.artist)
                    .map(com.lastwave.app.data.music.TextMatch::normalize)
                    .filter { it.isNotBlank() }
                if (baseNorm.isNotBlank()) {
                    for (a in artists) {
                        val markerKey = "$baseNorm|$a"
                        markers += "norm:$markerKey"
                        if (!entry.spotifyId.isNullOrBlank()) {
                            idMap.putIfAbsent(markerKey, entry.spotifyId)
                        }
                    }
                }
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
        prefs.edit().clear().apply()
    }
}
