package com.lastwave.app.data.spotify

import android.content.Context
import android.util.Log
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.data.playlist.PlaylistCrossServiceLink
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.playlist.PlaylistSyncLinkStore
import com.lastwave.app.data.playlist.SpotifyPlaylistImporter
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.util.AppVisibility
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "SpotifyMirror"
private const val AUTO_SYNC_MIN_GAP_MS = 45_000L

/**
 * Mirrors Onyx playlists into Spotify playlists ("Sync to Spotify").
 *
 * Spotify's Web API is 429-limited for many accounts, so creating a brand new Spotify
 * playlist is not available; instead the user picks one of their existing Spotify
 * playlists (the `SpotifyPlaylistCard` list) once. From then on the link
 * (localPlaylistId <-> spotifyPlaylistId) is remembered in [PlaylistSyncLinkStore]:
 * - "Sync now" (and the dialog open) pushes every Onyx song missing from the Spotify
 *   playlist, matched via Spotify's catalog/Pathfinder search and added with the web
 *   player's `addToPlaylist` mutation (which keeps working while REST is throttled);
 * - with auto-sync enabled (default), playlist edits push the new songs automatically.
 *
 * Songs are only ever added, never removed, so the Spotify copy is a safe union mirror.
 */
@Singleton
class SpotifyPlaylistMirror @Inject constructor(
    @ApplicationContext private val context: Context,
    private val applicationScope: CoroutineScope,
    private val playlistRepository: PlaylistRepository,
    private val linkStore: PlaylistSyncLinkStore,
    private val importer: SpotifyPlaylistImporter,
    private val writer: SpotifyPlaylistWriter,
    private val spotifyPreferences: SpotifyPreferences,
    private val settingsPreferences: SettingsPreferences,
) {
    data class MirrorResult(
        val ok: Boolean,
        val added: Int = 0,
        val alreadyThere: Int = 0,
        val unmatched: Int = 0,
        val message: String = "",
    )

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Human-readable sync progress lines, shown as toasts by the UI. */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val syncMutex = Mutex()
    private val autoSyncSignals = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var started = false
    @Volatile private var lastAutoSyncAtMs = 0L

    fun start() {
        if (started) return
        started = true
        applicationScope.launch(Dispatchers.IO) {
            playlistRepository.changes
                .debounce(2_500L)
                .collect { autoSyncSignals.trySend(Unit) }
        }
        applicationScope.launch(Dispatchers.IO) {
            for (signal in autoSyncSignals) {
                if (!AppVisibility.isForeground) continue
                if (!autoSyncActive()) continue
                val wait = AUTO_SYNC_MIN_GAP_MS - (System.currentTimeMillis() - lastAutoSyncAtMs)
                if (wait > 0L) delay(wait)
                lastAutoSyncAtMs = System.currentTimeMillis()
                runCatching { syncAllLinked(reason = "change") }
                    .onFailure { if (it is CancellationException) throw it else Log.w(TAG, "auto-sync failed", it) }
            }
        }
        applicationScope.launch(Dispatchers.IO) {
            delay(30_000L)
            if (AppVisibility.isForeground && autoSyncActive()) {
                runCatching { syncAllLinked(reason = "startup") }
            }
        }
    }

    private suspend fun autoSyncActive(): Boolean {
        val connected = runCatching { spotifyPreferences.isConnected.first() }.getOrDefault(false)
        if (!connected) return false
        return runCatching { settingsPreferences.settings.first().spotifyPlaylistAutoSync }.getOrDefault(true)
    }

    fun linkedSpotifyId(localPlaylistId: Long): String? =
        linkStore.findByLocalId(localPlaylistId)?.spotifyPlaylistId?.takeIf { it.isNotBlank() }

    fun linkedLocalPlaylistId(spotifyPlaylistId: String): Long? =
        linkStore.findBySpotifyId(spotifyPlaylistId)?.localPlaylistId

    /** Links [localPlaylistId] to [spotifyPlaylistId] and pushes the missing songs right away. */
    suspend fun linkAndSync(localPlaylistId: Long, spotifyPlaylistId: String): MirrorResult {
        val spId = PlaylistSyncLinkStore.cleanSpotifyId(spotifyPlaylistId)
        val playlist = playlistRepository.getById(localPlaylistId)
            ?: return MirrorResult(false, message = "Playlist not found")
        if (spId.isBlank()) return MirrorResult(false, message = "Pick a Spotify playlist first")
        linkStore.upsertLink(
            PlaylistCrossServiceLink(
                canonicalTitle = PlaylistSyncLinkStore.normalizePlaylistTitle(playlist.title).ifBlank { playlist.title },
                localPlaylistId = localPlaylistId,
                spotifyPlaylistId = spId,
                createdAtLocalMs = playlist.createdAtMillis.takeIf { it > 0L },
            ),
        )
        return syncMutex.withLock { syncLinkLocked(localPlaylistId, spId, announce = true) }
    }

    suspend fun syncNow(localPlaylistId: Long): MirrorResult {
        val spId = linkedSpotifyId(localPlaylistId)
            ?: return MirrorResult(false, message = "Not linked to a Spotify playlist yet")
        return syncMutex.withLock { syncLinkLocked(localPlaylistId, spId, announce = true) }
    }

    fun unlink(localPlaylistId: Long) {
        linkStore.removeLinkForLocal(localPlaylistId)
    }

    suspend fun syncAllLinked(reason: String = "manual") {
        if (!runCatching { spotifyPreferences.isConnected.first() }.getOrDefault(false)) return
        syncMutex.withLock {
            val links = linkStore.currentLinks().filter {
                it.localPlaylistId != null && !it.spotifyPlaylistId.isNullOrBlank()
            }
            for (link in links) {
                val localId = link.localPlaylistId ?: continue
                val spId = link.spotifyPlaylistId ?: continue
                if (playlistRepository.getById(localId) == null) continue
                runCatching { syncLinkLocked(localId, spId, announce = reason == "manual") }
                    .onFailure {
                        if (it is CancellationException) throw it
                        Log.w(TAG, "Mirror sync failed for playlist $localId", it)
                    }
            }
        }
    }

    private suspend fun syncLinkLocked(
        localId: Long,
        spotifyPlaylistId: String,
        announce: Boolean,
    ): MirrorResult = withContext(Dispatchers.IO) {
        val playlist = playlistRepository.getById(localId)
            ?: return@withContext MirrorResult(false, message = "Playlist not found")
        if (!spotifyPreferences.isConnected.first()) {
            if (announce) _messages.tryEmit("Connect Spotify to sync playlists")
            return@withContext MirrorResult(false, message = "Connect Spotify to sync playlists")
        }
        val spId = PlaylistSyncLinkStore.cleanSpotifyId(spotifyPlaylistId)
        if (spId.isBlank()) return@withContext MirrorResult(false, message = "Pick a Spotify playlist first")

        // 1. What is already in the Spotify playlist?
        val current = runCatching {
            importer.fetchPlaylist("https://open.spotify.com/playlist/$spId", forceRefresh = true)
        }.getOrNull()
        if (current == null) {
            if (announce) _messages.tryEmit("Couldn't read that Spotify playlist")
            return@withContext MirrorResult(false, message = "Couldn't read that Spotify playlist \u2014 check your connection")
        }
        val existingIds = current.rows.mapNotNull { it.spotifyId }.toHashSet()

        // 2. Match every Onyx song to a Spotify track URI (cached by the matcher; Pathfinder
        //    search covers songs without a Spotify id while the Web API is throttled).
        val uris = LinkedHashSet<String>()
        var unmatched = 0
        for (track in playlist.tracks) {
            val uri = resolveSpotifyUri(track)
            if (uri != null) uris += uri else unmatched++
            delay(140L)
        }
        val (missing, alreadyThere) = computeSpotifyMirrorPlan(uris.toList(), existingIds)

        // 3. Push the missing songs.
        var added = 0
        if (missing.isNotEmpty()) {
            added = writer.addTrackUrisViaPathfinder(spId, missing)
        }
        importer.invalidateCache(spId)
        val failed = missing.size - added

        val message = buildString {
            append("'${playlist.title}' \u2192 Spotify: ")
            if (added > 0) append("$added added") else append("up to date")
            if (alreadyThere > 0) append(" \u2022 $alreadyThere already there")
            if (unmatched > 0) append(" \u2022 $unmatched not found on Spotify")
            if (failed > 0) append(" \u2022 $failed couldn't be added")
        }
        Log.i(TAG, message)
        if (announce) _messages.tryEmit(message)
        MirrorResult(
            ok = failed == 0,
            added = added,
            alreadyThere = alreadyThere,
            unmatched = unmatched,
            message = message,
        )
    }

    private suspend fun resolveSpotifyUri(track: com.lastwave.app.data.generate.GeneratedTrack): String? {
        val direct = track.spotifyId?.trim()?.takeIf { it.isNotBlank() && !it.contains(':') }
        if (direct != null) return "spotify:track:$direct"
        val playable = PlayableTrack(
            title = track.name,
            artist = track.artist,
            album = track.album,
            artworkUrl = track.artworkUrl,
            durationMs = track.durationMs,
            isrc = track.isrc,
            spotifyId = track.spotifyId,
            previewUrl = track.previewUrl,
        )
        return runCatching {
            writer.resolveSpotifyTrackUri(playable, webPlayerFallback = false)
        }.getOrNull()
    }
}

/**
 * Splits the resolved Spotify URIs of an Onyx playlist into (missingFromSpotify, alreadyThereCount).
 * Duplicate URIs (the same song twice in the Onyx list) count once and are never added twice.
 */
internal fun computeSpotifyMirrorPlan(
    localUris: List<String>,
    existingSpotifyIds: Set<String>,
): Pair<List<String>, Int> {
    val unique = localUris.filter { it.isNotBlank() }.distinct()
    val missing = unique.filter { it.removePrefix("spotify:track:") !in existingSpotifyIds }
    return missing to (unique.size - missing.size)
}
